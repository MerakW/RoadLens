package dev.roadlens.dashcam.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.settings.AppSettings
import java.util.concurrent.TimeUnit

internal class CarModeSignals(
    private val context: Context,
    private val handler: Handler,
    private val onSignalChanged: (Boolean) -> Unit,
    private val onUnavailable: (Int) -> Unit,
) : AutoCloseable {
    private var receiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var bluetoothConnection: CarBluetoothConnection? = null
    private var wifiScanRequest: Runnable? = null
    private var closed = false

    @StringRes
    fun start(settings: AppSettings, trigger: AppSettings.CarTrigger): Int? = try {
        when (trigger) {
            AppSettings.CarTrigger.POWER -> null
            AppSettings.CarTrigger.BLUETOOTH_CONNECTION -> {
                val connection = CarBluetoothConnection(context, handler, onSignalChanged, onUnavailable)
                bluetoothConnection = connection
                connection.start(settings.carBluetoothDevice)
            }
            AppSettings.CarTrigger.WIFI_BROADCAST -> startWifiBroadcast(settings.carWifiBroadcastSsid)
            AppSettings.CarTrigger.WIFI -> startWifi(settings.carWifiSsid)
        }
    } catch (error: SecurityException) {
        Log.w(TAG, "Car trigger permission unavailable", error)
        when (trigger) {
            AppSettings.CarTrigger.BLUETOOTH_CONNECTION -> R.string.car_bluetooth_device_permission
            else -> R.string.car_wifi_permission
        }
    } catch (error: RuntimeException) {
        Log.w(TAG, "Unable to register car trigger", error)
        R.string.car_signal_unavailable
    }

    @Suppress("DEPRECATION")
    private fun startWifiBroadcast(ssid: String?): Int? {
        if (ssid.isNullOrBlank()) return R.string.car_wifi_broadcast_choose_first
        if (!hasWifiPermission(context)) return R.string.car_wifi_permission
        val location = context.getSystemService(LocationManager::class.java)
        if (!location.isLocationEnabled) return R.string.car_wifi_location_off
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            ?: return R.string.car_signal_unavailable

        var scanSinceMs = SystemClock.elapsedRealtime()
        var consecutiveMisses = 0
        val scan = object : Runnable {
            override fun run() {
                if (closed || !wifi.isWifiEnabled) return
                try {
                    wifi.startScan()
                    handler.postDelayed(this, WIFI_SCAN_INTERVAL_MS)
                } catch (error: SecurityException) {
                    onUnavailable(R.string.car_wifi_permission)
                }
            }
        }
        wifiScanRequest = scan

        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (closed) return
                when (intent.action) {
                    LocationManager.MODE_CHANGED_ACTION -> {
                        if (!location.isLocationEnabled) onUnavailable(R.string.car_wifi_location_off)
                    }
                    WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                        handler.removeCallbacks(scan)
                        if (wifi.isWifiEnabled) {
                            handler.post(scan)
                        } else {
                            scanSinceMs = SystemClock.elapsedRealtime()
                            consecutiveMisses = 0
                            onSignalChanged(false)
                        }
                    }
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                        if (!wifi.isWifiEnabled ||
                            !intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
                        ) return
                        val results = try {
                            wifi.scanResults
                        } catch (error: SecurityException) {
                            onUnavailable(R.string.car_wifi_permission)
                            return
                        }
                        val nowMs = SystemClock.elapsedRealtime()
                        val freshSinceMs = maxOf(scanSinceMs, nowMs - WIFI_RESULT_MAX_AGE_MS)
                        val seen = results.any { result ->
                            result.SSID == ssid &&
                                TimeUnit.MICROSECONDS.toMillis(result.timestamp) >= freshSinceMs
                        }
                        if (seen) {
                            consecutiveMisses = 0
                            onSignalChanged(true)
                        } else {
                            consecutiveMisses += 1
                            if (consecutiveMisses == WIFI_SCANS_TO_CONFIRM_LOSS) {
                                onSignalChanged(false)
                            }
                        }
                    }
                }
            }
        }, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION).apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        handler.post(scan)
        return null
    }

    private fun startWifi(ssid: String?): Int? {
        if (ssid == null) return R.string.car_wifi_choose_first
        if (!hasWifiPermission(context)) return R.string.car_wifi_permission
        val location = context.getSystemService(LocationManager::class.java)
        if (!location.isLocationEnabled) return R.string.car_wifi_location_off
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val matchingNetworks = mutableSetOf<Network>()
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (closed) return
                    val name = (capabilities.transportInfo as? WifiInfo)?.networkName()
                    // Redacted capabilities can arrive for the same connected network.
                    if (name == null) return
                    if (name == ssid) matchingNetworks.add(network) else matchingNetworks.remove(network)
                    onSignalChanged(matchingNetworks.isNotEmpty())
                }

                override fun onLost(network: Network) {
                    if (!closed && matchingNetworks.remove(network)) {
                        onSignalChanged(matchingNetworks.isNotEmpty())
                    }
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (closed) return
                    val name = currentWifiName(context) ?: return
                    if (name == ssid) matchingNetworks.add(network) else matchingNetworks.remove(network)
                    onSignalChanged(matchingNetworks.isNotEmpty())
                }

                override fun onLost(network: Network) {
                    if (!closed && matchingNetworks.remove(network)) {
                        onSignalChanged(matchingNetworks.isNotEmpty())
                    }
                }
            }
        }
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!closed && !location.isLocationEnabled) onUnavailable(R.string.car_wifi_location_off)
            }
        }, IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback,
            handler,
        )
        networkCallback = callback
        return null
    }

    private fun registerReceiver(listener: BroadcastReceiver, filter: IntentFilter, flags: Int) {
        ContextCompat.registerReceiver(context, listener, filter, null, handler, flags)
        receiver = listener
    }

    override fun close() {
        closed = true
        bluetoothConnection?.close()
        bluetoothConnection = null
        wifiScanRequest?.let(handler::removeCallbacks)
        wifiScanRequest = null
        receiver?.let(context::unregisterReceiver)
        networkCallback?.let {
            context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
        }
        receiver = null
        networkCallback = null
    }

    companion object {
        private const val TAG = "CarModeSignals"
        private const val UNKNOWN_WIFI_SSID = "<unknown ssid>"

        // Android allows up to four foreground scans per rolling two minutes.
        private const val WIFI_SCAN_INTERVAL_MS = 31_000L
        private const val WIFI_RESULT_MAX_AGE_MS = 20_000L
        private const val WIFI_SCANS_TO_CONFIRM_LOSS = 2

        fun hasWifiPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        @Suppress("DEPRECATION")
        fun currentWifiName(context: Context): String? {
            if (!hasWifiPermission(context)) return null
            val info = context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo
            return info?.takeIf { it.networkId >= 0 }?.networkName()
        }

        private fun WifiInfo.networkName(): String? = ssid
            ?.takeUnless { it == UNKNOWN_WIFI_SSID || it.isBlank() }
            ?.removeSurrounding("\"")
    }
}

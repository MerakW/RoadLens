package dev.roadlens.dashcam.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.settings.AppSettings

internal class CarBluetoothConnection(
    private val context: Context,
    private val handler: Handler,
    private val onSignalChanged: (Boolean) -> Unit,
    private val onUnavailable: (Int) -> Unit,
) : AutoCloseable {
    private var receiver: BroadcastReceiver? = null

    @StringRes
    @SuppressLint("MissingPermission")
    fun start(target: AppSettings.BluetoothTarget?): Int? {
        if (target == null) return R.string.car_bluetooth_device_choose_first
        if (!hasPermission(context)) return R.string.car_bluetooth_device_permission
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter ?: return R.string.car_bluetooth_device_unavailable
        if (adapter.isEnabled && adapter.bondedDevices.none { it.address == target.address }) {
            return R.string.car_bluetooth_device_choose_first
        }
        val device = adapter.getRemoteDevice(target.address)
        val transports = mutableMapOf<Int, Boolean>()
        var initialClassic = false
        var initialGatt = false

        fun reportConnection() {
            val connected = if (Build.VERSION.SDK_INT >= 37) {
                device.isConnected(BluetoothDevice.TRANSPORT_BREDR) ||
                    device.isConnected(BluetoothDevice.TRANSPORT_LE)
            } else {
                val classic = transports[BluetoothDevice.TRANSPORT_BREDR] ?: initialClassic
                val le = transports[BluetoothDevice.TRANSPORT_LE] ?: initialGatt
                transports[BluetoothDevice.TRANSPORT_AUTO] ?: (classic || le)
            }
            onSignalChanged(connected)
        }

        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (receiver !== this) return
                if (!hasPermission(context)) {
                    onUnavailable(R.string.car_bluetooth_device_permission)
                    return
                }
                if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                            transports.clear()
                            initialClassic = false
                            initialGatt = false
                            onSignalChanged(false)
                        }
                        BluetoothAdapter.STATE_ON -> {
                            if (adapter.bondedDevices.none { it.address == target.address }) {
                                onUnavailable(R.string.car_bluetooth_device_choose_first)
                            }
                        }
                    }
                    return
                }
                val changedDevice = IntentCompat.getParcelableExtra(
                    intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java,
                )
                if (changedDevice?.address != target.address) return
                when (intent.action) {
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        if (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) ==
                            BluetoothDevice.BOND_NONE
                        ) onUnavailable(R.string.car_bluetooth_device_choose_first)
                    }
                    BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val transport = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                        } else BluetoothDevice.TRANSPORT_AUTO
                        transports.remove(BluetoothDevice.TRANSPORT_AUTO)
                        transports[transport] = intent.action == BluetoothDevice.ACTION_ACL_CONNECTED
                        reportConnection()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(context, listener, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }, null, handler, ContextCompat.RECEIVER_EXPORTED)
        receiver = listener

        handler.post {
            if (receiver !== listener || !adapter.isEnabled || !hasPermission(context)) return@post
            if (Build.VERSION.SDK_INT < 37) {
                // On older versions, seed the state from profiles already connected when armed.
                initialGatt = manager.getConnectionState(device, BluetoothProfile.GATT) ==
                    BluetoothProfile.STATE_CONNECTED
                val profiles = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        try {
                            if (receiver === listener && adapter.isEnabled && hasPermission(context) &&
                                proxy.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
                            ) {
                                initialClassic = true
                                reportConnection()
                            }
                        } finally {
                            adapter.closeProfileProxy(profile, proxy)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) = Unit
                }
                adapter.getProfileProxy(context, profiles, BluetoothProfile.HEADSET)
                adapter.getProfileProxy(context, profiles, BluetoothProfile.A2DP)
            }
            reportConnection()
        }
        return null
    }

    override fun close() {
        receiver?.let(context::unregisterReceiver)
        receiver = null
    }

    companion object {
        fun hasPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

        @SuppressLint("MissingPermission")
        fun pairedDevices(context: Context): List<AppSettings.BluetoothTarget> {
            if (!hasPermission(context)) return emptyList()
            return context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                .orEmpty()
                .map { AppSettings.BluetoothTarget(it.address, it.name ?: it.address) }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.address }))
        }
    }
}

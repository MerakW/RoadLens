package dev.roadlens.dashcam.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/** Lightweight battery and thermal telemetry owned by the recording service. */
class DeviceHealthMonitor(
    context: Context,
    private val listener: Listener,
) : AutoCloseable {

    data class BatteryState(
        val levelPercent: Int?,
        val charging: Boolean,
        val externalPowerConnected: Boolean,
    )

    interface Listener {
        fun onBatteryStateChanged(state: BatteryState)
        fun onThermalStatusChanged(status: Int)
    }

    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private var receiverRegistered = false
    private var thermalListenerRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.toBatteryState()?.let(listener::onBatteryStateChanged)
        }
    }

    private var thermalListener: Any? = null

    fun start() {
        if (!receiverRegistered) {
            val sticky = ContextCompat.registerReceiver(
                appContext,
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
            sticky?.toBatteryState()?.let(listener::onBatteryStateChanged)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !thermalListenerRegistered) {
            startThermalMonitoring()
        }
    }

    override fun close() {
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(batteryReceiver) }
            receiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListenerRegistered) {
            stopThermalMonitoring()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startThermalMonitoring() {
        val callback = PowerManager.OnThermalStatusChangedListener { status ->
            listener.onThermalStatusChanged(status)
        }
        thermalListener = callback
        powerManager.addThermalStatusListener(
            ContextCompat.getMainExecutor(appContext),
            callback,
        )
        thermalListenerRegistered = true
        listener.onThermalStatusChanged(powerManager.currentThermalStatus)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun stopThermalMonitoring() {
        val callback = thermalListener as? PowerManager.OnThermalStatusChangedListener
        if (callback != null) powerManager.removeThermalStatusListener(callback)
        thermalListener = null
        thermalListenerRegistered = false
    }

    private fun Intent.toBatteryState(): BatteryState {
        val level = getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            null
        }
        val status = getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        return BatteryState(
            levelPercent = percent,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL,
            externalPowerConnected = getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
        )
    }

    companion object {
        // Values are stable platform protocol values. Keeping compatibility
        // constants here lets the API 28 build make policy decisions without
        // directly referencing API 29-only inlined fields.
        const val THERMAL_STATUS_NONE = 0
        const val THERMAL_STATUS_MODERATE = 2
        const val THERMAL_STATUS_SEVERE = 3
        const val THERMAL_STATUS_CRITICAL = 4
    }
}

package dev.roadlens.dashcam.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.roadlens.dashcam.R
import java.util.Locale

/** Collects foreground GPS telemetry for the recording overlay. */
class LocationTelemetry(context: Context) : LocationListener, AutoCloseable {

    data class Snapshot(
        val latitude: Double,
        val longitude: Double,
        val speedKph: Float?,
        val bearingDegrees: Float?,
    )

    private data class Fix(
        val latitude: Double,
        val longitude: Double,
        val speedKph: Float?,
        val bearingDegrees: Float?,
        val elapsedRealtimeNanos: Long,
    )

    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val placeNameResolver = PlaceNameResolver(appContext)

    @Volatile
    private var latestFix: Fix? = null

    @Volatile
    private var active = false

    @Volatile
    private var providerAvailable = true

    @Volatile
    private var latestPlaceName: String? = null

    @Volatile
    private var lastPlaceLookup: Pair<Double, Double>? = null

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

    fun canUseForegroundLocation(): Boolean =
        hasPermission() && locationManager.isLocationEnabled

    fun currentSnapshot(): Snapshot? {
        val fix = latestFix ?: return null
        val ageNanos = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (ageNanos > STALE_FIX_NANOS) return null
        return Snapshot(
            latitude = fix.latitude,
            longitude = fix.longitude,
            speedKph = fix.speedKph,
            bearingDegrees = fix.bearingDegrees,
        )
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (active) return
        if (!hasPermission()) {
            active = false
            return
        }

        val enabledProviders = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        ).filter { provider ->
            try {
                locationManager.isProviderEnabled(provider)
            } catch (_: Throwable) {
                false
            }
        }

        providerAvailable = enabledProviders.isNotEmpty()
        if (!providerAvailable) return

        active = true
        for (provider in enabledProviders) {
            try {
                locationManager.requestLocationUpdates(
                    provider,
                    UPDATE_INTERVAL_MS,
                    MIN_DISTANCE_METERS,
                    this,
                    Looper.getMainLooper(),
                )
            } catch (_: Throwable) {
                // Another enabled provider can still deliver fixes.
            }
        }
    }

    fun stop() {
        active = false
        try {
            locationManager.removeUpdates(this)
        } catch (_: Throwable) {
            // Already stopped or provider unavailable.
        }
    }

    fun overlayText(): String {
        if (!hasPermission()) return appContext.getString(R.string.gps_permission_required)
        if (!locationManager.isLocationEnabled || !providerAvailable) {
            return appContext.getString(R.string.gps_disabled)
        }
        if (!active) return appContext.getString(R.string.gps_standby)

        val fix = latestFix ?: return appContext.getString(R.string.gps_searching)
        val ageNanos = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (ageNanos > STALE_FIX_NANOS) return appContext.getString(R.string.gps_signal_lost)

        val speed = fix.speedKph?.let { String.format(Locale.US, "%.1f", it) } ?: "--.-"
        val bearing = fix.bearingDegrees?.let {
            String.format(Locale.US, "%03.0f", it)
        } ?: "---"

        val telemetry = String.format(
            Locale.US,
            "GPS %.5f, %.5f   %s km/h   %s°",
            fix.latitude,
            fix.longitude,
            speed,
            bearing,
        )
        return latestPlaceName?.let { "$telemetry\n$it" } ?: telemetry
    }

    override fun onLocationChanged(location: Location) {
        val previous = latestFix
        if (previous != null && location.elapsedRealtimeNanos < previous.elapsedRealtimeNanos) {
            return
        }

        latestFix = Fix(
            latitude = location.latitude,
            longitude = location.longitude,
            speedKph = if (location.hasSpeed()) {
                (location.speed * METERS_PER_SECOND_TO_KPH).coerceAtLeast(0f)
            } else {
                null
            },
            bearingDegrees = if (location.hasBearing()) location.bearing else null,
            elapsedRealtimeNanos = location.elapsedRealtimeNanos,
        )
        requestPlaceNameIfNeeded(location)
    }

    private fun requestPlaceNameIfNeeded(location: Location) {
        val previous = lastPlaceLookup
        if (previous != null) {
            val distance = FloatArray(1)
            Location.distanceBetween(
                previous.first,
                previous.second,
                location.latitude,
                location.longitude,
                distance,
            )
            if (distance[0] < PLACE_LOOKUP_DISTANCE_METERS) return
        }

        val requestedLatitude = location.latitude
        val requestedLongitude = location.longitude
        val lookup = requestedLatitude to requestedLongitude
        lastPlaceLookup = lookup
        placeNameResolver.resolve(requestedLatitude, requestedLongitude) { placeName ->
            if (lastPlaceLookup == lookup) {
                latestPlaceName = placeName
            }
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) {
        providerAvailable = true
    }

    override fun onProviderDisabled(provider: String) {
        providerAvailable = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        ).any {
            try {
                locationManager.isProviderEnabled(it)
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun close() {
        stop()
        placeNameResolver.close()
    }

    companion object {
        private const val UPDATE_INTERVAL_MS = 1_000L
        private const val MIN_DISTANCE_METERS = 0f
        private const val METERS_PER_SECOND_TO_KPH = 3.6f
        private const val STALE_FIX_NANOS = 15_000_000_000L
        private const val PLACE_LOOKUP_DISTANCE_METERS = 100f
    }
}

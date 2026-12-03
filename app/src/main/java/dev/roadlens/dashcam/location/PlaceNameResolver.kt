package dev.roadlens.dashcam.location

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors

/** Best-effort cached reverse geocoding, always performed off the calling thread. */
class PlaceNameResolver(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val resources = context.resources
    private val preferences = appContext.getSharedPreferences(CACHE_NAME, Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacks = mutableMapOf<String, MutableList<(String?) -> Unit>>()

    fun resolve(latitude: Double, longitude: Double, callback: (String?) -> Unit) {
        val locale = resources.configuration.locales[0]
        val key = cacheKey(latitude, longitude, locale)
        preferences.getString(key, null)?.let {
            callback(it.takeUnless { value -> value == EMPTY_VALUE })
            return
        }
        synchronized(callbacks) {
            val pending = callbacks[key]
            if (pending != null) {
                pending += callback
                return
            }
            callbacks[key] = mutableListOf(callback)
        }
        executor.execute {
            val result = reverseGeocode(latitude, longitude, locale)
            preferences.edit().putString(key, result ?: EMPTY_VALUE).apply()
            val finishedCallbacks = synchronized(callbacks) {
                callbacks.remove(key).orEmpty()
            }
            mainHandler.post { finishedCallbacks.forEach { it(result) } }
        }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(latitude: Double, longitude: Double, locale: Locale): String? {
        if (!Geocoder.isPresent()) return null
        val address = runCatching {
            Geocoder(appContext, locale)
                .getFromLocation(latitude, longitude, 1)
                ?.firstOrNull()
        }.getOrNull() ?: return null
        return address.shortPlaceName()
    }

    private fun Address.shortPlaceName(): String? {
        val parts = listOfNotNull(
            thoroughfare,
            subLocality,
            locality,
            adminArea,
        ).map(String::trim).filter(String::isNotEmpty).distinct()
        return parts.take(3).joinToString(" · ").takeIf(String::isNotEmpty)
    }

    private fun cacheKey(latitude: Double, longitude: Double, locale: Locale): String =
        String.format(Locale.US, "place_%s_%.3f_%.3f", locale.toLanguageTag(), latitude, longitude)

    override fun close() {
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val CACHE_NAME = "roadlens_place_names"
        private const val EMPTY_VALUE = "__none__"
    }
}

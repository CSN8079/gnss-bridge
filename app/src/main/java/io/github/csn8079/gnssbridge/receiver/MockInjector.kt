package io.github.csn8079.gnssbridge.receiver

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Bundle
import android.os.SystemClock
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Source

/**
 * Feeds received fixes into Android's location system through the official test-provider API.
 *
 * This is the whole trick that makes every app on the tablet see the phone's position: the
 * app must be selected as "mock location app" in developer options, after which it may
 * replace the GPS and network providers. The locations carry the system's mock flag, which
 * cannot be avoided without root.
 */
class MockInjector(private val context: Context) {
    data class ProviderState(val name: String, val registered: Boolean)

    /** True once at least one provider is being mocked. */
    val isReady: Boolean
        @Synchronized get() = registered.isNotEmpty()

    private val locationManager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val registered = LinkedHashSet<String>()
    private val lastElapsedNs = HashMap<String, Long>()
    private val lastUtcMs = HashMap<String, Long>()

    /** Reason the last registration attempt failed, for the UI. Cleared on success. */
    @Volatile
    var lastError: String? = null
        private set

    /** Set when the platform answered "not allowed", i.e. this app is not the mock location app. */
    @Volatile
    var refusedByPlatform: Boolean = false
        private set

    @Synchronized
    fun providers(): List<ProviderState> =
        PROVIDERS.map { ProviderState(it, it in registered) }

    /**
     * Registers mock providers for GPS and network. Idempotent; safe to call repeatedly (the
     * UI does so after the user changed developer options). Returns true when at least one
     * provider is in place.
     */
    fun ensureProviders(): Boolean {
        var ok = false
        for (provider in PROVIDERS) {
            if (register(provider)) ok = true
        }
        return ok
    }

    @Synchronized
    private fun register(provider: String): Boolean {
        if (provider in registered) return true
        try {
            addTestProvider(provider)
            registered += provider
            lastError = null
            refusedByPlatform = false
            return true
        } catch (e: SecurityException) {
            lastError = e.message ?: "not selected as mock location app"
            refusedByPlatform = registered.isEmpty()
            return false
        } catch (e: IllegalArgumentException) {
            // "Provider already exists": a stale test provider from before a crash or toggle.
            return try {
                locationManager.removeTestProvider(provider)
                addTestProvider(provider)
                registered += provider
                lastError = null
                true
            } catch (retry: Exception) {
                lastError = describe(retry)
                refusedByPlatform = registered.isEmpty() && retry is SecurityException
                false
            }
        } catch (e: Exception) {
            lastError = describe(e)
            return false
        }
    }

    private fun addTestProvider(provider: String) {
        val gps = provider == LocationManager.GPS_PROVIDER
        val properties = ProviderProperties.Builder()
            .setHasNetworkRequirement(!gps)
            .setHasSatelliteRequirement(gps)
            .setHasCellRequirement(false)
            .setHasMonetaryCost(false)
            .setHasAltitudeSupport(true)
            .setHasSpeedSupport(true)
            .setHasBearingSupport(true)
            .setPowerUsage(if (gps) ProviderProperties.POWER_USAGE_HIGH else ProviderProperties.POWER_USAGE_LOW)
            .setAccuracy(if (gps) ProviderProperties.ACCURACY_FINE else ProviderProperties.ACCURACY_COARSE)
            .build()
        locationManager.addTestProvider(provider, properties)
        locationManager.setTestProviderEnabled(provider, true)
    }

    /** Hands the real providers back to the system. */
    @Synchronized
    fun release() {
        for (provider in registered) {
            try {
                locationManager.removeTestProvider(provider)
            } catch (_: Exception) {
                // The provider may already be gone, e.g. after a location toggle.
            }
        }
        registered.clear()
        lastElapsedNs.clear()
        lastUtcMs.clear()
    }

    /**
     * Publishes one fix. Returns false when the provider is not registered, in which case the
     * caller should call [ensureProviders] and retry on the next fix.
     *
     * [latencyMs] is the measured round-trip time to the phone; half of it plus the age the
     * phone reported is how stale the fix already is.
     *
     * [extras] supplies what [LocationExtras] has gathered (see [LocationExtrasBuffer]). It is
     * only asked when the location is about to go out, so a refused injection consumes nothing.
     */
    fun inject(fix: Fix, latencyMs: Long, extras: () -> Bundle? = { null }): Boolean {
        val provider = providerNameFor(fix.source)
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val ageMs = (fix.ageMs + latencyMs / 2).coerceIn(0L, MAX_AGE_MS)
        return synchronized(this) {
            if (provider !in registered) return false
            // Timestamps must advance strictly per provider, and must not be in the future.
            val elapsedNs = (nowElapsedNs - ageMs * 1_000_000L).coerceAtLeast((lastElapsedNs[provider] ?: Long.MIN_VALUE) + 1_000_000L)
                .coerceAtMost(nowElapsedNs)
            val utcMs = (System.currentTimeMillis() - ageMs).coerceAtLeast((lastUtcMs[provider] ?: Long.MIN_VALUE) + 1)
            lastElapsedNs[provider] = elapsedNs
            lastUtcMs[provider] = utcMs
            val location = buildLocation(provider, fix, utcMs, elapsedNs, extras())
            try {
                locationManager.setTestProviderLocation(provider, location)
                true
            } catch (e: IllegalArgumentException) {
                // The provider vanished, typically because location was toggled. Re-register on the next attempt.
                registered -= provider
                lastError = describe(e)
                false
            }
        }
    }

    private fun buildLocation(provider: String, fix: Fix, utcMs: Long, elapsedNs: Long, more: Bundle?): Location {
        // No reset() here: it would also clear the provider name this Location was created with.
        val location = Location(provider)
        location.latitude = fix.latitude
        location.longitude = fix.longitude
        location.accuracy = fix.accuracyM.takeIf { it > 0f } ?: DEFAULT_ACCURACY_M
        fix.altitudeM?.let { location.altitude = it.toDouble() }
        fix.speedMps?.let { location.speed = it.coerceAtLeast(0f) }
        fix.bearingDeg?.let { location.bearing = ((it % 360f) + 360f) % 360f }
        fix.verticalAccM?.let { location.verticalAccuracyMeters = it }
        fix.speedAccMps?.let { location.speedAccuracyMetersPerSecond = it }
        fix.bearingAccDeg?.let { location.bearingAccuracyDegrees = it }
        location.time = utcMs
        location.elapsedRealtimeNanos = elapsedNs
        location.extras = extras(fix.satellites, more)
        return location
    }

    /** The customary "satellites" count, plus what [LocationExtras] gathered, in one Bundle. */
    private fun extras(satelliteCount: Int?, more: Bundle?): Bundle? {
        if (satelliteCount == null && more == null) return null
        return Bundle().apply {
            more?.let { putAll(it) }
            satelliteCount?.let { putInt("satellites", it.coerceIn(0, 255)) }
        }
    }

    private fun describe(error: Throwable): String = "${error.javaClass.simpleName}: ${error.message}"

    companion object {
        /**
         * The providers that are replaced, in registration order. The platform's own fused
         * provider is left alone: it blends whatever GPS and network report, so it picks the
         * mocked fixes up without any help.
         */
        val PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)

        /** Fixes older than this are treated as this old at most rather than being rejected. */
        const val MAX_AGE_MS = 60_000L
        private const val DEFAULT_ACCURACY_M = 30f

        /** Network fixes go to the network provider; everything more precise (GPS, fused, passive) poses as GPS. */
        fun providerNameFor(source: Int): String =
            if (source == Source.NETWORK) LocationManager.NETWORK_PROVIDER else LocationManager.GPS_PROVIDER
    }
}

package io.github.csn8079.gnssbridge.receiver

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.shadows.ShadowMockLocationManager
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.CopyOnWriteArrayList

/** Runs the injector against a LocationManager whose test-provider calls reach other apps' listeners. */
@Config(sdk = [34], shadows = [ShadowMockLocationManager::class])
class MockInjectorTest : RobolectricCase() {
    private val locationManager: LocationManager get() = app.getSystemService(LocationManager::class.java)
    private val shadow: ShadowMockLocationManager get() = Shadow.extract(locationManager)
    private lateinit var injector: MockInjector

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(locationManager).setLocationEnabled(true)
        injector = MockInjector(app)
    }

    @Test
    fun registersGpsAndNetworkProvidersOnce() {
        assertTrue(injector.ensureProviders())
        assertTrue(injector.ensureProviders())
        assertEquals(setOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER), shadow.registered)
        assertTrue(injector.isReady)
        assertNull(injector.lastError)
        assertEquals(listOf("gps" to true, "network" to true), injector.providers().map { it.name to it.registered })
    }

    @Test
    fun nothingIsInjectedBeforeRegistration() {
        assertFalse(injector.inject(gpsFix(), latencyMs = 0))
        assertTrue(shadow.injected.isEmpty())
    }

    @Test
    fun gpsFixesReachOtherAppsAsGpsLocations() {
        injector.ensureProviders()
        val seenByOtherApps = CopyOnWriteArrayList<Location>()
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, { location -> seenByOtherApps += location }, Looper.getMainLooper())

        inject(gpsFix(), latencyMs = 40)
        idleMain()

        val delivered = seenByOtherApps.single()
        assertEquals(LocationManager.GPS_PROVIDER, delivered.provider)
        assertEquals(39.908722, delivered.latitude, 1e-9)
        assertEquals(116.397499, delivered.longitude, 1e-9)
        assertEquals(4.5f, delivered.accuracy, 1e-6f)
        assertEquals(8.3f, delivered.speed, 1e-6f)
        assertEquals(271.5f, delivered.bearing, 1e-6f)
        assertEquals(43.2, delivered.altitude, 1e-6)
        assertEquals(6f, delivered.verticalAccuracyMeters, 1e-6f)
        assertEquals(0.3f, delivered.speedAccuracyMetersPerSecond, 1e-6f)
        assertEquals(10f, delivered.bearingAccuracyDegrees, 1e-6f)
        assertEquals(14, delivered.extras?.getInt("satellites"))
        // Timestamps are back-dated by the fix's age plus half the round trip, and never in the future.
        assertTrue(delivered.time <= System.currentTimeMillis())
        assertTrue(delivered.elapsedRealtimeNanos <= SystemClock.elapsedRealtimeNanos())
        assertEquals(shadow.injected.single(), delivered)
    }

    @Test
    fun networkFixesArriveOnTheNetworkProviderWithoutSatellites() {
        injector.ensureProviders()
        val networkSeen = CopyOnWriteArrayList<Location>()
        val gpsSeen = CopyOnWriteArrayList<Location>()
        locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0L, 0f, { networkSeen += it }, Looper.getMainLooper())
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, { gpsSeen += it }, Looper.getMainLooper())

        inject(gpsFix().copy(source = Source.NETWORK, speedMps = null, bearingDeg = null, satellites = null, accuracyM = 65f), latencyMs = 0)
        idleMain()

        assertEquals(1, networkSeen.size)
        assertEquals(LocationManager.NETWORK_PROVIDER, networkSeen.single().provider)
        assertEquals(65f, networkSeen.single().accuracy, 1e-6f)
        assertFalse(networkSeen.single().hasSpeed())
        assertFalse(networkSeen.single().hasBearing())
        assertNull(networkSeen.single().extras)
        assertTrue("network fixes must not leak into GPS", gpsSeen.isEmpty())
    }

    @Test
    fun timestampsNeverGoBackwards() {
        injector.ensureProviders()
        repeat(5) { index ->
            inject(gpsFix(sequence = index.toLong()), latencyMs = 10)
        }
        val times = shadow.injected.map { it.time }
        val elapsed = shadow.injected.map { it.elapsedRealtimeNanos }
        assertEquals(times.sorted(), times)
        assertEquals(elapsed.sorted(), elapsed)
    }

    @Test
    fun anAgeBeyondTheLimitIsClampedRatherThanReplayingAncientFixes() {
        injector.ensureProviders()
        injector.inject(gpsFix(ageMs = 600_000), latencyMs = 0)
        val delivered = shadow.injected.single()
        assertTrue(System.currentTimeMillis() - delivered.time <= MockInjector.MAX_AGE_MS + 5_000)
    }

    @Test
    fun reportsWhenTheAppIsNotTheMockLocationApp() {
        shadow.refusal = SecurityException("android.permission.ACCESS_MOCK_LOCATION not granted")

        assertFalse(injector.ensureProviders())
        assertFalse(injector.isReady)
        assertTrue(injector.refusedByPlatform)
        assertTrue(injector.lastError!!.contains("ACCESS_MOCK_LOCATION"))
        assertFalse(injector.inject(gpsFix(), latencyMs = 0))
        assertTrue(shadow.injected.isEmpty())

        // Selecting the app in developer options is enough; the next attempt succeeds.
        shadow.refusal = null
        assertTrue(injector.ensureProviders())
        assertFalse(injector.refusedByPlatform)
        assertNull(injector.lastError)
    }

    @Test
    fun replacesAProviderLeftBehindByAnEarlierRun() {
        shadow.registered += LocationManager.GPS_PROVIDER // stale registration from before a crash

        assertTrue(injector.ensureProviders())
        assertEquals(setOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER), shadow.registered)
    }

    @Test
    fun recoversWhenTheSystemDroppedAProvider() {
        injector.ensureProviders()
        shadow.registered -= LocationManager.GPS_PROVIDER // the user toggled location off and on

        assertFalse(injector.inject(gpsFix(), latencyMs = 0))
        assertNotNull(injector.lastError)
        assertTrue(injector.ensureProviders())
        inject(gpsFix(), latencyMs = 0)
        assertEquals(1, shadow.injected.size)
    }

    @Test
    fun releaseHandsTheProvidersBackToTheSystem() {
        injector.ensureProviders()
        injector.release()
        assertFalse(injector.isReady)
        assertTrue(shadow.registered.isEmpty())
    }

    /** Injects and reports the injector's state should it refuse. */
    private fun inject(fix: Fix, latencyMs: Long): Boolean {
        val ok = injector.inject(fix, latencyMs)
        assertTrue("inject refused: providers=${injector.providers()} shadow=${shadow.registered} error=${injector.lastError}", ok)
        return ok
    }

    private fun gpsFix(sequence: Long = 7, ageMs: Int = 80) = Fix(
        Source.GPS, 39_908_722_0L, 116_397_499_0L, 4.5f, 1_732_000_000_000L, SystemClock.elapsedRealtimeNanos(), ageMs, sequence,
        altitudeM = 43.2f, speedMps = 8.3f, bearingDeg = 271.5f, verticalAccM = 6f, speedAccMps = 0.3f, bearingAccDeg = 10f, satellites = 14,
    )
}

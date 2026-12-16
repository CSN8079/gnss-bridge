package io.github.csn8079.gnssbridge.receiver

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.SatInfo
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.Source
import io.github.csn8079.gnssbridge.proto.Status
import io.github.csn8079.gnssbridge.shadows.ShadowMockLocationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** The satellite list, NMEA and phone status that ride on an injected location for other apps. */
@Config(sdk = [34], shadows = [ShadowMockLocationManager::class])
class LocationExtrasTest : RobolectricCase() {
    private val locationManager: LocationManager get() = app.getSystemService(LocationManager::class.java)

    private val sats = Sats(
        listOf(
            SatInfo(svid = 3, constellation = 1, cn0DbHz = 41.25f, elevationDeg = 55.5f, azimuthDeg = 120f, usedInFix = true, hasEphemeris = true, hasAlmanac = false),
            SatInfo(svid = 19, constellation = 5, cn0DbHz = Float.NaN, elevationDeg = Float.NaN, azimuthDeg = Float.NaN, usedInFix = false, hasEphemeris = false, hasAlmanac = true),
        ),
    )

    private val status = Status(87, true, 21, 9, 12_500L, 360_000L, true, 100)

    @Test
    fun survivesTheTripThroughTheSystem() {
        val bundle = LocationExtras.encode(sats, listOf("\$GNGGA,123519", "\$GPGSV,2"), status, 42)!!

        val read = LocationExtras.decode(throughAParcel(bundle))!!

        assertEquals(sats.satellites, read.satellites)
        assertEquals(listOf("\$GNGGA,123519", "\$GPGSV,2"), read.nmea)
        assertEquals(status, read.status)
        assertEquals(42, read.rttMs)
    }

    @Test
    fun nothingToCarryMeansNoExtras() {
        assertNull(LocationExtras.encode(null, emptyList(), null, -1))
        assertNull(LocationExtras.decode(null))
        assertNull(LocationExtras.decode(Bundle()))
    }

    @Test
    fun aVersionThisBuildDoesNotKnowIsRefused() {
        val future = Bundle().apply { putInt(LocationExtras.KEY_VERSION, LocationExtras.VERSION + 1) }

        assertNull(LocationExtras.decode(future))
    }

    @Test
    fun eachLocationTakesTheSentencesCollectedSinceThePreviousOne() {
        val buffer = LocationExtrasBuffer()
        buffer.onNmea("\$GNGGA,1")

        assertEquals(listOf("\$GNGGA,1"), LocationExtras.decode(buffer.take(1_000L))!!.nmea)
        assertNull(buffer.take(1_100L))
        buffer.onNmea("\$GNGSA,2")
        buffer.onNmea("\$GPGSV,3")
        assertEquals(listOf("\$GNGSA,2", "\$GPGSV,3"), LocationExtras.decode(buffer.take(1_200L))!!.nmea)
    }

    @Test
    fun aSatelliteListIsNotPassedOffAsCurrentOnceThePhoneStopsSendingIt() {
        val buffer = LocationExtrasBuffer()
        buffer.onSats(sats, nowMs = 1_000L)

        assertEquals(2, LocationExtras.decode(buffer.take(11_000L))!!.satellites.size)
        // A list the phone no longer refreshes is dropped, while everything else keeps flowing.
        assertNull(buffer.take(11_001L))
        buffer.onStatus(status)
        val carried = LocationExtras.decode(buffer.take(11_050L))!!
        assertTrue(carried.satellites.isEmpty())
        assertEquals(status, carried.status)
    }

    @Test
    fun clearingDropsEverythingThePhoneSaid() {
        val buffer = LocationExtrasBuffer()
        buffer.onSats(sats, nowMs = 1_000L)
        buffer.onNmea("\$GNGGA,1")
        buffer.onStatus(status)
        buffer.rttMs = 30

        buffer.clear()

        assertNull(buffer.take(1_100L))
        assertEquals(-1, buffer.rttMs)
    }

    @Test
    fun waitingSentencesAreBounded() {
        val buffer = LocationExtrasBuffer()
        repeat(500) { buffer.onNmea("\$GNGGA,$it") }

        val carried = LocationExtras.decode(buffer.take(1_000L))!!.nmea

        assertTrue("got ${carried.size} sentences", carried.size in 1..120)
        assertEquals("\$GNGGA,499", carried.last())
    }

    @Test
    fun reachesOtherAppsTogetherWithTheLocation() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(locationManager).setLocationEnabled(true)
        val injector = MockInjector(app)
        assertTrue(injector.ensureProviders())
        val seenByOtherApps = CopyOnWriteArrayList<Location>()
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, { seenByOtherApps += it }, Looper.getMainLooper())
        val buffer = LocationExtrasBuffer()
        buffer.onSats(sats, nowMs = 1_000L)
        buffer.onNmea("\$GNGGA,123519")
        buffer.onStatus(status)
        buffer.rttMs = 42

        assertTrue(injector.inject(gpsFix(), latencyMs = 0) { buffer.take(1_000L) })
        idleMain()

        val delivered = seenByOtherApps.single()
        // The customary count is still where every app expects it.
        assertEquals(14, delivered.extras!!.getInt("satellites"))
        val carried = LocationExtras.decode(delivered.extras)!!
        assertEquals(sats.satellites, carried.satellites)
        assertEquals(listOf("\$GNGGA,123519"), carried.nmea)
        assertEquals(status, carried.status)
        assertEquals(42, carried.rttMs)
        // Those sentences left with that location; the next one carries only what arrives since.
        assertTrue(LocationExtras.decode(buffer.take(1_050L))!!.nmea.isEmpty())
    }

    @Test
    fun aRefusedInjectionConsumesNothing() {
        val injector = MockInjector(app)
        var asked = 0

        assertFalse(injector.inject(gpsFix(), latencyMs = 0) { asked++; null })

        assertEquals(0, asked)
    }

    /** What another process receives: the Bundle as parcelled and unparcelled across Binder. */
    private fun throughAParcel(bundle: Bundle): Bundle {
        val parcel = Parcel.obtain()
        try {
            bundle.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return checkNotNull(Bundle.CREATOR.createFromParcel(parcel))
        } finally {
            parcel.recycle()
        }
    }

    private fun gpsFix() = Fix(
        Source.GPS, 39_908_722_0L, 116_397_499_0L, 4.5f, 1_732_000_000_000L, 0L, 80, 7, satellites = 14,
    )
}

package io.github.csn8079.gnssbridge.receiver

import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class FixSmootherTest {
    private val anchor = Fix(
        Source.GPS, 31_2304_000_0L, 121_4737_000_0L, 5f, 1_000_000L, 500_000_000_000L, 100, 1,
        altitudeM = 10f, speedMps = 10f, bearingDeg = 90f, satellites = 12,
    )

    @Test
    fun passesMeasuredFixesThroughUnchanged() {
        val smoother = FixSmoother(700)
        assertSame(anchor, smoother.onFix(anchor, 1_000))
    }

    @Test
    fun predictsNothingWithoutAnAnchor() {
        assertNull(FixSmoother(700).predict(1_000))
    }

    @Test
    fun deadReckonsAlongTheCourse() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor, 0)

        val estimate = smoother.predict(500)!!

        assertTrue(estimate.extrapolated)
        assertEquals(5.0, distanceMeters(anchor, estimate), 0.05) // 10 m/s for half a second
        assertEquals(90.0, bearingDegrees(anchor, estimate), 1.0)
        assertEquals(5f + 5f * 0.3f, estimate.accuracyM, 0.01f)
        assertEquals(600, estimate.ageMs) // 100 ms old when measured, plus 500 ms of dead reckoning
        assertEquals(1_000_500L, estimate.timeUtcMs)
        assertEquals(500_500_000_000L, estimate.elapsedNs)
        assertEquals(12, estimate.satellites)
        assertEquals(10f, estimate.speedMps)
    }

    @Test
    fun refusesToExtrapolateBeyondTheHorizon() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor, 1_000)
        assertNull(smoother.predict(1_701))
        assertNull(smoother.predict(1_000))
        assertNull(smoother.predict(999))
    }

    @Test
    fun doesNotExtrapolateASlowOrUnorientedPhone() {
        FixSmoother(700).apply { onFix(anchor.copy(speedMps = 0.5f), 0) }.predict(100).let { assertNull(it) }
        FixSmoother(700).apply { onFix(anchor.copy(speedMps = null), 0) }.predict(100).let { assertNull(it) }
        FixSmoother(700).apply { onFix(anchor.copy(bearingDeg = null), 0) }.predict(100).let { assertNull(it) }
    }

    @Test
    fun onlyGpsFixesAreExtrapolated() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor.copy(source = Source.NETWORK), 0)
        assertNull(smoother.predict(100))
    }

    @Test
    fun neverReportsAFixNewerThanTheAnchorPlusTheElapsed() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor, 0)
        val estimate = smoother.predict(300)!!
        assertEquals(300L, estimate.timeUtcMs - anchor.timeUtcMs)
        assertTrue(estimate.extrapolated)
    }

    @Test
    fun keepsLongitudeInRangeAcrossTheAntimeridian() {
        val smoother = FixSmoother(700)
        val nearTheLine = anchor.copy(lonE7 = 179_9999_500_0L, bearingDeg = 90f)
        smoother.onFix(nearTheLine, 0)
        val estimate = smoother.predict(700)!!
        assertTrue("longitude ${estimate.longitude}", estimate.longitude in -180.0..180.0)
    }

    @Test
    fun theLatestFixBecomesTheAnchor() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor, 0)
        val moved = anchor.copy(latE7 = 31_2305_000_0L, speedMps = 20f, bearingDeg = 180f)
        smoother.onFix(moved, 300)

        val estimate = smoother.predict(800)!!
        assertEquals(10.0, distanceMeters(moved, estimate), 0.05) // 20 m/s for half a second
        assertEquals(180.0, bearingDegrees(moved, estimate), 1.0)
    }

    @Test
    fun resetDropsTheAnchor() {
        val smoother = FixSmoother(700)
        smoother.onFix(anchor, 0)
        smoother.reset()
        assertNull(smoother.predict(100))
    }

    /** Great-circle distance in metres. */
    private fun distanceMeters(a: Fix, b: Fix): Double {
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLat = lat2 - lat1
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * 6_371_008.8 * atan2(sqrt(h), sqrt(1 - h))
    }

    /** Initial bearing from a to b in degrees. */
    private fun bearingDegrees(a: Fix, b: Fix): Double {
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }
}

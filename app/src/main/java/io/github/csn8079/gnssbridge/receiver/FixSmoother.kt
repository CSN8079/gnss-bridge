package io.github.csn8079.gnssbridge.receiver

import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Source
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dead reckoning between GPS fixes, for apps that benefit from a smoother position than the
 * 1 Hz most phones produce.
 *
 * Every real fix is passed through untouched and becomes the anchor. Between fixes the anchor
 * is advanced along its course at its speed for at most [maxExtrapolateMs]; accuracy grows with
 * the distance covered so that consumers can tell estimates from measurements.
 */
class FixSmoother(
    private val maxExtrapolateMs: Long,
    /** How much the reported accuracy grows per metre travelled beyond the anchor. */
    private val accuracyGrowthPerMetre: Float = 0.3f,
) {
    private var anchor: Fix? = null
    private var anchorAtMs: Long = 0

    /** Feeds a measured fix; it becomes the new anchor and is returned unchanged. */
    fun onFix(fix: Fix, nowMs: Long): Fix {
        anchor = fix
        anchorAtMs = nowMs
        return fix
    }

    /**
     * Position at [nowMs], dead reckoned from the anchor. Null when the estimate would be
     * meaningless: no anchor yet, too old, or the phone is too slow for its course to matter.
     */
    fun predict(nowMs: Long): Fix? {
        val from = anchor ?: return null
        val dtMs = nowMs - anchorAtMs
        if (dtMs <= 0 || dtMs > maxExtrapolateMs) return null
        val speed = from.speedMps ?: return null
        val bearing = from.bearingDeg ?: return null
        if (from.source != Source.GPS || speed < MIN_SPEED_MPS) return null

        val distanceM = speed * dtMs / 1000.0
        val moved = move(from.latitude, from.longitude, bearing.toDouble(), distanceM)
        return from.copy(
            latE7 = Math.round(moved.first * 1e7),
            lonE7 = Math.round(moved.second * 1e7),
            accuracyM = from.accuracyM + (distanceM * accuracyGrowthPerMetre).toFloat(),
            timeUtcMs = from.timeUtcMs + dtMs,
            elapsedNs = from.elapsedNs + dtMs * 1_000_000L,
            ageMs = (from.ageMs + dtMs).toInt(),
            extrapolated = true,
        )
    }

    fun reset() {
        anchor = null
        anchorAtMs = 0
    }

    /** Destination point given a start, an initial bearing and a distance (sphere). */
    private fun move(latDeg: Double, lonDeg: Double, bearingDeg: Double, distanceM: Double): Pair<Double, Double> {
        val lat1 = Math.toRadians(latDeg)
        val lon1 = Math.toRadians(lonDeg)
        val theta = Math.toRadians(bearingDeg)
        val delta = distanceM / EARTH_RADIUS_M
        val sinLat2 = sin(lat1) * cos(delta) + cos(lat1) * sin(delta) * cos(theta)
        val lat2 = asin(sinLat2.coerceIn(-1.0, 1.0))
        val lon2 = lon1 + atan2(sin(theta) * sin(delta) * cos(lat1), cos(delta) - sin(lat1) * sinLat2)
        return Math.toDegrees(lat2) to normalizeLongitude(Math.toDegrees(lon2))
    }

    private fun normalizeLongitude(lonDeg: Double): Double {
        var lon = lonDeg
        while (lon > 180.0) lon -= 360.0
        while (lon < -180.0) lon += 360.0
        return lon
    }

    private companion object {
        const val EARTH_RADIUS_M = 6_371_008.8
        const val MIN_SPEED_MPS = 0.6f
    }
}

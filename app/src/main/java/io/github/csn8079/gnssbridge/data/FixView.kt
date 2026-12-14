package io.github.csn8079.gnssbridge.data

import io.github.csn8079.gnssbridge.proto.Fix

/** Snapshot of a location fix for the UI. */
data class FixView(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float,
    val altitudeM: Float?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val source: Int,
    val timeUtcMs: Long,
    val sequence: Long,
    val satellites: Int?,
    val extrapolated: Boolean,
) {
    /** Turns the snapshot back into a wire fix, to be replayed to a newly connected receiver. */
    fun toFix(ageMs: Int): Fix = Fix(
        source = source,
        latE7 = Math.round(latitude * 1e7),
        lonE7 = Math.round(longitude * 1e7),
        accuracyM = accuracyM,
        timeUtcMs = timeUtcMs,
        elapsedNs = 0L,
        ageMs = ageMs,
        sequence = sequence,
        altitudeM = altitudeM,
        speedMps = speedMps,
        bearingDeg = bearingDeg,
        satellites = satellites,
    )

    companion object {
        fun from(fix: Fix) = FixView(
            fix.latitude, fix.longitude, fix.accuracyM, fix.altitudeM, fix.speedMps, fix.bearingDeg,
            fix.source, fix.timeUtcMs, fix.sequence, fix.satellites, fix.extrapolated,
        )
    }
}

/** Rolling "events per second" meter for the live rate display. */
class RateMeter(private val windowMs: Long) {
    private val stamps = ArrayDeque<Long>()

    /** Records an event at [nowMs] and returns the rate over the window. */
    @Synchronized
    fun tick(nowMs: Long): Float {
        stamps.addLast(nowMs)
        while (stamps.isNotEmpty() && nowMs - stamps.first() > windowMs) stamps.removeFirst()
        return stamps.size * 1_000f / windowMs
    }

    @Synchronized
    fun rate(nowMs: Long): Float {
        while (stamps.isNotEmpty() && nowMs - stamps.first() > windowMs) stamps.removeFirst()
        return stamps.size * 1_000f / windowMs
    }

    @Synchronized
    fun reset() {
        stamps.clear()
    }
}

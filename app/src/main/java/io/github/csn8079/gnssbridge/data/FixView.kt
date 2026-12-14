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

/**
 * Rolling "events per second" meter for the live rate display.
 *
 * The rate comes from the gaps between the events still inside the window rather than from
 * their number, so a steady 1 Hz stream reads 1.0 whether five or six of its events happen to
 * fall inside the window. Once nothing has arrived for noticeably longer than a typical gap,
 * the stream counts as interrupted and the events are spread over the time since the oldest
 * one, so the reading decays instead of freezing.
 */
class RateMeter(private val windowMs: Long) {
    private val stamps = ArrayDeque<Long>()

    /** Records an event at [nowMs] and returns the rate over the window. */
    @Synchronized
    fun tick(nowMs: Long): Float {
        stamps.addLast(nowMs)
        return rateLocked(nowMs)
    }

    /** Events per second over the window ending at [nowMs]. */
    @Synchronized
    fun rate(nowMs: Long): Float = rateLocked(nowMs)

    private fun rateLocked(nowMs: Long): Float {
        while (stamps.isNotEmpty() && nowMs - stamps.first() > windowMs) stamps.removeFirst()
        val count = stamps.size
        if (count == 0) return 0f
        if (count == 1) return 1_000f / windowMs
        val spanMs = stamps.last() - stamps.first()
        if (spanMs <= 0) return count * 1_000f / windowMs
        val typicalGapMs = spanMs / (count - 1)
        val interrupted = nowMs - stamps.last() > typicalGapMs * INTERRUPTION_FACTOR
        return (count - 1) * 1_000f / (if (interrupted) nowMs - stamps.first() else spanMs)
    }

    @Synchronized
    fun reset() {
        stamps.clear()
    }

    private companion object {
        /** Silence longer than this many typical gaps means the stream has stopped. */
        const val INTERRUPTION_FACTOR = 1.5f
    }
}

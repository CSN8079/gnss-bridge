package io.github.csn8079.gnssbridge.session

/**
 * Slows down guessing of the pairing code across connections.
 *
 * One session allows five tries, but on its own that only slows a device on the same network
 * down: it could reconnect and continue. Wrong codes are therefore counted over a window, and
 * once there are too many of them new pairings are paused for a while. Every pause is twice as
 * long as the one before it, and a quiet stretch is forgiven. Paired receivers are never
 * affected, because they do not need the code.
 */
class PinThrottle(
    private val clock: () -> Long,
    private val failuresBeforePause: Int = FAILURES_BEFORE_PAUSE,
    private val windowMs: Long = WINDOW_MS,
    private val basePauseMs: Long = BASE_PAUSE_MS,
    private val maxPauseMs: Long = MAX_PAUSE_MS,
) {
    private var failuresInWindow = 0
    private var windowEndsAtMs = 0L
    private var pausedUntilMs = 0L
    private var strikes = 0

    /** Milliseconds until a new pairing is accepted again; 0 when one is accepted now. */
    @Synchronized
    fun pausedForMs(): Long = (pausedUntilMs - clock()).coerceAtLeast(0L)

    /** Records a wrong code; returns the pause it triggered in milliseconds, or 0 for none. */
    @Synchronized
    fun wrongCode(): Long {
        val now = clock()
        if (now >= windowEndsAtMs) {
            failuresInWindow = 0
            strikes = 0
        }
        windowEndsAtMs = now + windowMs
        if (++failuresInWindow < failuresBeforePause) return 0L
        failuresInWindow = 0
        strikes++
        val pauseMs = (basePauseMs shl (strikes - 1).coerceAtMost(MAX_STRIKE_SHIFT)).coerceAtMost(maxPauseMs)
        pausedUntilMs = now + pauseMs
        // Escalation is only forgotten after a quiet window, and that window starts when the pause ends.
        windowEndsAtMs = pausedUntilMs + windowMs
        return pauseMs
    }

    /** A code was accepted, or the user changed it: whatever went before is forgiven. */
    @Synchronized
    fun clear() {
        failuresInWindow = 0
        strikes = 0
        windowEndsAtMs = 0L
        pausedUntilMs = 0L
    }

    private companion object {
        /** Two sessions' worth of typos; the second one has to be mostly wrong as well. */
        const val FAILURES_BEFORE_PAUSE = 8
        const val WINDOW_MS = 10 * 60_000L
        const val BASE_PAUSE_MS = 60_000L
        const val MAX_PAUSE_MS = 30 * 60_000L

        /** The base pause doubled five times is already past [MAX_PAUSE_MS]. */
        const val MAX_STRIKE_SHIFT = 5
    }
}

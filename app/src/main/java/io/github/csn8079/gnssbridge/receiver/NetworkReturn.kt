package io.github.csn8079.gnssbridge.receiver

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells the connection loop that the network came back, so that a wait between two attempts
 * ends at once instead of running its full course. A tablet that could not reach the phone backs
 * off to ten seconds between attempts; without this it would sit out one more of those after the
 * Wi-Fi is already back, which in a car is a long time to drive without a position.
 */
class NetworkReturn {
    private val returned = Channel<Unit>(Channel.CONFLATED)

    /** Whether the device last had a usable network; null until the system said anything. */
    private var usable: Boolean? = null

    /**
     * Feeds the current state of the network and ends a running [wait] when a network came back
     * after the device had none. Returns true in exactly that case; the first report is not a
     * return.
     */
    fun onNetwork(usableNow: Boolean): Boolean {
        val isBack = synchronized(this) {
            val was = this.usable
            this.usable = usableNow
            usableNow && was == false
        }
        if (isBack) returned.trySend(Unit)
        return isBack
    }

    /** Waits up to [maxMs], or less if the network returns meanwhile; true when it did. */
    suspend fun wait(maxMs: Long): Boolean {
        // A return that nobody was waiting for is old news.
        returned.tryReceive()
        return withTimeoutOrNull(maxMs) { returned.receive() } != null
    }
}

package io.github.csn8079.gnssbridge.session

import org.junit.Assert.assertEquals
import org.junit.Test

class PinThrottleTest {
    private var now = 0L
    private val throttle = PinThrottle(clock = { now })

    @Test
    fun allowsTheOddMistake() {
        repeat(7) { assertEquals(0L, throttle.wrongCode()) }
        assertEquals(0L, throttle.pausedForMs())
    }

    @Test
    fun pausesNewPairingsAfterTooManyWrongCodes() {
        repeat(7) { throttle.wrongCode() }
        assertEquals(60_000L, throttle.wrongCode())
        assertEquals(60_000L, throttle.pausedForMs())
        now += 20_000
        assertEquals(40_000L, throttle.pausedForMs())
        now += 60_000
        assertEquals(0L, throttle.pausedForMs())
    }

    @Test
    fun eachPauseIsTwiceAsLongAsTheOneBefore() {
        var expected = 60_000L
        repeat(6) {
            var pause = 0L
            while (pause == 0L) pause = throttle.wrongCode()
            assertEquals(expected, pause)
            now += pause
            expected = (expected * 2).coerceAtMost(30 * 60_000L)
        }
    }

    @Test
    fun aQuietStretchIsForgiven() {
        repeat(8) { throttle.wrongCode() }
        now += 60_000L + 10 * 60_000L + 1 // the pause is over and nothing happened for a window

        repeat(7) { assertEquals(0L, throttle.wrongCode()) }
        assertEquals(60_000L, throttle.wrongCode()) // back to the shortest pause
    }

    @Test
    fun aCorrectCodeClearsTheRecord() {
        repeat(7) { throttle.wrongCode() }
        throttle.clear()
        repeat(7) { assertEquals(0L, throttle.wrongCode()) }
        assertEquals(60_000L, throttle.wrongCode())
    }

    @Test
    fun clearingEndsAnOngoingPause() {
        repeat(8) { throttle.wrongCode() }
        assertEquals(60_000L, throttle.pausedForMs())
        throttle.clear()
        assertEquals(0L, throttle.pausedForMs())
    }
}

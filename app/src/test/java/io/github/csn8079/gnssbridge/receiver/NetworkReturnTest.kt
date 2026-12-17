package io.github.csn8079.gnssbridge.receiver

import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NetworkReturnTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() = Unit

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun onlyTheReturnAfterAnOutageCounts() {
        val network = NetworkReturn()
        assertFalse("the first report only records the state", network.onNetwork(true))
        assertFalse("still up", network.onNetwork(true))
        assertFalse("gone", network.onNetwork(false))
        assertFalse("still gone", network.onNetwork(false))
        assertTrue("back", network.onNetwork(true))
        assertFalse("and still back", network.onNetwork(true))
    }

    @Test
    fun aReturnEndsTheWaitAtOnce() = runBlocking {
        val network = NetworkReturn()
        network.onNetwork(true)
        var released = false
        var wokeUp = false
        val waiting = scope.launch {
            wokeUp = network.wait(60_000)
            released = true
        }
        delay(300)
        assertFalse(released)
        // Reported a moment after the wait began, as the system would.
        network.onNetwork(false)
        network.onNetwork(true)
        waiting.join()
        assertTrue(released)
        assertTrue("the wait reports what ended it", wokeUp)
    }

    @Test
    fun withoutAReturnTheWaitRunsItsCourse() = runBlocking {
        val startedAt = System.nanoTime()
        val wokeUp = NetworkReturn().wait(250)
        val takenMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("took $takenMs ms", takenMs in 200..2_000)
        assertFalse(wokeUp)
    }

    @Test
    fun aReturnNobodyWaitedForIsNotKept() = runBlocking {
        val network = NetworkReturn()
        network.onNetwork(true)
        network.onNetwork(false)
        network.onNetwork(true)
        // That return is older than this wait, so the wait must time out rather than end at once.
        val result = async { network.wait(250) }
        delay(100)
        assertFalse("wait ended early", result.isCompleted)
        assertFalse(result.await())
        Unit
    }
}

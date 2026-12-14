package io.github.csn8079.gnssbridge

import android.app.Application
import android.os.Looper
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Shared setup for Robolectric tests: fresh singletons and helpers to drive the main looper. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
abstract class RobolectricCase {
    protected val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetRuntime() {
        AppSettings.reset()
        AppSettings.init(app)
        SenderRuntime.reset()
        ReceiverRuntime.reset()
        DiagLog.clear()
    }

    @After
    fun clearRuntime() {
        SenderRuntime.reset()
        ReceiverRuntime.reset()
    }

    protected fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** State worth seeing when a wait times out; printed after the generic runtime snapshots. */
    protected open fun diagnostics(): String = ""

    /** Polls [condition] while pumping the main looper; fails with the event log on timeout. */
    protected fun waitFor(message: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            idleMain()
            if (System.nanoTime() > deadline) {
                val sender = SenderRuntime.state.value
                val receiver = ReceiverRuntime.state.value
                throw AssertionError(
                    "timed out waiting for $message\n--- state ---\n" +
                        "sender: running=${sender.running} fixes=${sender.fixesTotal} peers=${sender.peers.size} error=${sender.error}\n" +
                        "receiver: phase=${receiver.phase} injected=${receiver.injectedFixes} skipped=${receiver.skippedFixes} " +
                        "mockReady=${receiver.mockReady} mockError=${receiver.mockError} error=${receiver.error}\n" +
                        diagnostics() + "\n--- log ---\n" + DiagLog.dump(),
                )
            }
            Thread.sleep(20)
        }
    }
}

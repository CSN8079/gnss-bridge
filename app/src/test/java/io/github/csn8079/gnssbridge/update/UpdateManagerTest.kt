package io.github.csn8079.gnssbridge.update

import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.RobolectricCase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** The box as a whole: check, then fetch a Release APK from a local server and hold it ready. */
class UpdateManagerTest : RobolectricCase() {
    private var release: Release? = null
    private var failing = false
    /** A checker that answers from the test instead of the network. */
    private fun aChecker(): UpdateChecker = object : UpdateChecker(HttpGet { throw IOException("unused") }) {
        override fun check() = aCheck()
    }

    private fun aCheck(): CheckResult {
        if (failing) throw IOException("HTTP 403")
        return CheckResult("b".repeat(40), 2, release)
    }

    private lateinit var server: TinyHttp
    private val payload = ByteArray(120_000) { (it * 7).toByte() }

    @Before
    fun serve() {
        UpdateManager.reset()
        server = TinyHttp().also { it.bytes = payload }
    }

    @After
    fun stop() {
        server.close()
        UpdateManager.reset()
    }

    private suspend fun awaitState(wanted: Class<*>, timeoutMs: Long = 20_000): UpdateUi {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val state = UpdateManager.state.value
            if (wanted.isInstance(state)) return state
            Thread.sleep(20)
        }
        fail("never reached ${wanted.simpleName}; last was ${UpdateManager.state.value}")
        throw AssertionError()
    }

    @Test
    fun theResultOfACheckIsPublished() = runBlocking {
        UpdateManager.checkNow(app, aChecker())
        val state = awaitState(UpdateUi.Checked::class.java) as UpdateUi.Checked
        assertEquals(2, state.result.aheadBy)
        assertEquals("b".repeat(40), state.result.headSha)
    }

    @Test
    fun aFailedCheckIsReportedAsSuch() = runBlocking {
        failing = true
        UpdateManager.checkNow(app, aChecker())
        val state = awaitState(UpdateUi.CheckFailed::class.java) as UpdateUi.CheckFailed
        assertEquals("HTTP 403", state.message)
    }

    @Test
    fun checksByItselfOnlyOncePerProcess() = runBlocking {
        UpdateManager.checkOnce(app, aChecker())
        awaitState(UpdateUi.Checked::class.java)
        failing = true
        UpdateManager.checkOnce(app, aChecker())
        Thread.sleep(300)
        assertTrue(UpdateUi.Checked::class.java.isInstance(UpdateManager.state.value))
    }

    @Test
    fun aNewerReleaseIsDownloadedVerifiedAndKeptReadyToInstall() = runBlocking {
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        release = Release(
            tag = "v9.9.9", name = "x", pageUrl = null, body = null,
            assetName = "gnss-bridge-9.9.9-release.apk",
            assetUrl = server.url,
            assetSize = payload.size.toLong(), sha256 = sha,
        )
        assertTrue(release!!.isNewerThan(BuildConfig.VERSION_NAME))
        UpdateManager.download(app, release!!)
        UpdateManager.awaitDownload()
        val state = awaitState(UpdateUi.Downloaded::class.java) as UpdateUi.Downloaded
        assertTrue(state.file.isFile)
        assertEquals(payload.size.toLong(), state.file.length())
        assertTrue(state.file.path.contains("updates"))

        // Asking again does not fetch what is already there and intact.
        server.close()
        UpdateManager.download(app, release!!)
        assertTrue(UpdateUi.Downloaded::class.java.isInstance(UpdateManager.state.value))
    }

    @Test
    fun aDownloadThatFailsTheHashCheckIsNotOfferedForInstallation() = runBlocking {
        release = Release(
            tag = "v9.9.9", name = "x", pageUrl = null, body = null,
            assetName = "gnss-bridge-9.9.9-release.apk",
            assetUrl = server.url,
            assetSize = payload.size.toLong(), sha256 = "0".repeat(64),
        )
        UpdateManager.download(app, release!!)
        UpdateManager.awaitDownload()
        val state = awaitState(UpdateUi.DownloadFailed::class.java) as UpdateUi.DownloadFailed
        assertEquals("SHA-256 mismatch", state.message)
    }
}

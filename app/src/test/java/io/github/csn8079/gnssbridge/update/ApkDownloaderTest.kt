package io.github.csn8079.gnssbridge.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest

/** Downloads over a real local HTTP server, so that progress, size and hash checks are exercised end to end. */
class ApkDownloaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: TinyHttp
    private val url: String get() = server.url
    private val payload = ByteArray(300_000) { (it * 31).toByte() }
    private var servedStatus: Int
        get() = server.status
        set(value) {
            server.status = value
        }
    private var servedBytes: ByteArray
        get() = server.bytes
        set(value) {
            server.bytes = value
        }

    @Before
    fun startServer() {
        server = TinyHttp().also { it.bytes = payload }
    }

    @After
    fun stopServer() = server.close()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun downloadsTheWholeFileAndReportsProgress() {
        val seen = ArrayList<Long>()
        val file = ApkDownloader(folder.root).download(url, "app-1.0.apk", payload.size.toLong(), sha256(payload)) { received, total ->
            assertEquals(payload.size.toLong(), total)
            seen += received
        }
        assertArrayEquals(payload, file.readBytes())
        assertEquals("the last report is the complete file", payload.size.toLong(), seen.last())
        assertTrue("progress grows", seen.zipWithNext().all { (a, b) -> a < b })
        assertFalse("the partial file is gone", folder.root.resolve("app-1.0.apk.part").exists())
    }

    @Test
    fun aTruncatedDownloadIsRejectedAndDeleted() {
        servedBytes = payload.copyOf(100_000)
        try {
            ApkDownloader(folder.root).download(url, "app.apk", payload.size.toLong(), null) { _, _ -> }
            fail("expected an IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("size mismatch"))
        }
        assertEquals("nothing is left behind", emptyList<String>(), folder.root.list()!!.filter { it.startsWith("app") })
    }

    @Test
    fun aFileWhoseHashDiffersIsRejected() {
        try {
            ApkDownloader(folder.root).download(url, "app.apk", payload.size.toLong(), "0".repeat(64)) { _, _ -> }
            fail("expected an IOException")
        } catch (e: IOException) {
            assertEquals("SHA-256 mismatch", e.message)
        }
        assertFalse(folder.root.resolve("app.apk").exists())
    }

    @Test
    fun anServerErrorIsReportedNotSaved() {
        servedStatus = 404
        try {
            ApkDownloader(folder.root).download(url, "app.apk", 0, null) { _, _ -> }
            fail("expected an IOException")
        } catch (e: IOException) {
            assertEquals("HTTP 404", e.message)
        }
    }

    @Test
    fun aRedownloadReplacesTheEarlierFile() {
        val downloader = ApkDownloader(folder.root)
        val first = downloader.download(url, "app.apk", payload.size.toLong(), null) { _, _ -> }
        assertEquals(payload.size.toLong(), first.length())
        servedBytes = payload.reversedArray()
        val second = downloader.download(url, "app.apk", servedBytes.size.toLong(), null) { _, _ -> }
        assertEquals(first.path, second.path)
        assertArrayEquals(servedBytes, second.readBytes())
    }

    @Test
    fun refusesFileNamesThatCouldEscapeTheCacheFolder() {
        try {
            ApkDownloader(folder.root).download(url, "../evil.apk", 0, null) { _, _ -> }
            fail("expected an IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not an APK file name"))
        }
    }
}

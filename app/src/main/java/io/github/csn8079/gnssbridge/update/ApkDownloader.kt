package io.github.csn8079.gnssbridge.update

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Fetches the Release APK into the app's cache and checks it on the way: the size GitHub
 * announced, and the SHA-256 printed in the Release notes when there is one. A file that
 * fails either check is deleted, never offered for installation.
 */
class ApkDownloader(private val directory: File, private val open: (String) -> InputStream = { url -> openStream(url) }) {
    /** Blocking. [onProgress] sees the bytes received so far and the total expected. */
    fun download(url: String, fileName: String, expectedSize: Long, expectedSha256: String?, onProgress: (Long, Long) -> Unit): File {
        require(fileName.matches(Regex("[A-Za-z0-9._-]+\\.apk"))) { "not an APK file name: $fileName" }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create ${directory.path}")
        val part = File(directory, "$fileName.part")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            open(url).use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        received += n
                        if (received > MAX_BYTES) throw IOException("download is larger than ${MAX_BYTES / 1_048_576} MB")
                        onProgress(received, expectedSize)
                    }
                    if (received == 0L) throw IOException("downloaded file is empty")
                }
            }
            if (expectedSize > 0 && part.length() != expectedSize) {
                throw IOException("size mismatch: got ${part.length()} of $expectedSize bytes")
            }
            if (expectedSha256 != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) throw IOException("SHA-256 mismatch")
            }
            val done = File(directory, fileName)
            if (done.exists() && !done.delete()) throw IOException("cannot replace ${done.path}")
            if (!part.renameTo(done)) throw IOException("cannot move ${part.path}")
            return done
        } catch (e: IOException) {
            part.delete()
            throw e
        }
    }

    private companion object {
        /** The APK is about 3 MB; anything far beyond that is not our file. */
        const val MAX_BYTES = 200L * 1_048_576
    }
}

private fun openStream(url: String): InputStream {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.setRequestProperty("User-Agent", "GNSSBridge-Android")
    val code = connection.responseCode
    if (code !in 200..299) {
        connection.disconnect()
        throw IOException("HTTP $code")
    }
    return connection.inputStream
}


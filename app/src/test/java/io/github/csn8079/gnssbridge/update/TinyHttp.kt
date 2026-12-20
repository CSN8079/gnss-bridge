package io.github.csn8079.gnssbridge.update

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** A one-file HTTP server for download tests: answers every GET with [bytes] and [status]. */
class TinyHttp : AutoCloseable {
    private val server = ServerSocket()
    @Volatile
    var status = 200
    @Volatile
    var bytes: ByteArray = ByteArray(0)

    init {
        server.bind(InetSocketAddress("127.0.0.1", 0))
        Thread({
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                Thread({ serve(socket) }).start()
            }
        }, "tiny-http").apply { isDaemon = true }.start()
    }

    val url: String get() = "http://127.0.0.1:${server.localPort}/app.apk"

    private fun serve(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5_000
            // Read the request head, then answer; the client sends nothing else.
            val head = StringBuffer()
            while (!head.endsWith("\r\n\r\n")) {
                val c = s.getInputStream().read()
                if (c < 0) break
                head.append(c.toChar())
            }
            val body = if (status in 200..299) bytes else ByteArray(0)
            val reason = if (status in 200..299) "OK" else "Not Found"
            s.getOutputStream().apply {
                write("HTTP/1.1 $status $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(body)
                flush()
            }
        }
    }

    override fun close() = server.close()
}

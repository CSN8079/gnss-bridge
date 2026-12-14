package io.github.csn8079.gnssbridge.net

import io.github.csn8079.gnssbridge.proto.Discovery
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.session.Link
import io.github.csn8079.gnssbridge.session.TcpLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The sender's listening side: a TCP server for the location stream and, on the same port
 * number, a UDP responder that answers discovery broadcasts from receivers.
 */
class SenderServer(
    private val port: Int,
    private val senderId: String,
    private val senderName: String,
    private val scope: CoroutineScope,
    private val onLink: (Link) -> Unit,
) {
    private var tcpSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private val jobs = CopyOnWriteArrayList<Job>()

    /** Binds the TCP port. False when it is taken (or the stack refuses), e.g. by another sender app. */
    fun startTcp(): Boolean {
        val server = ServerSocket()
        return try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(port), 16)
            tcpSocket = server
            jobs += scope.launch(Dispatchers.IO) { acceptLoop(server) }
            DiagLog.i(TAG, "TCP server listening on port $port")
            true
        } catch (e: IOException) {
            runCatching { server.close() }
            DiagLog.e(TAG, "cannot listen on TCP port $port", e)
            false
        }
    }

    private suspend fun acceptLoop(server: ServerSocket) {
        while (scope.isActive) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                break // stop() closed the listening socket
            }
            runCatching {
                socket.tcpNoDelay = true
                socket.keepAlive = true
            }
            val peer = "${socket.inetAddress?.hostAddress}:${socket.port}"
            onLink(TcpLink(socket, "TCP $peer"))
        }
    }

    /** Binds the UDP port used for discovery. Independent of TCP, so a failure is not fatal. */
    fun startUdpDiscovery(): Boolean {
        val socket = DatagramSocket(null)
        return try {
            socket.reuseAddress = true
            socket.broadcast = true
            socket.soTimeout = TIMEOUT_MS
            socket.bind(InetSocketAddress(port))
            udpSocket = socket
            jobs += scope.launch(Dispatchers.IO) { discoveryLoop(socket) }
            DiagLog.i(TAG, "UDP discovery listening on port $port")
            true
        } catch (e: Exception) {
            runCatching { socket.close() }
            DiagLog.w(TAG, "UDP discovery unavailable on port $port: $e")
            false
        }
    }

    private suspend fun discoveryLoop(socket: DatagramSocket) {
        val buffer = ByteArray(256)
        val packet = DatagramPacket(buffer, buffer.size)
        val announce = Discovery.encodeAnnounce(Discovery.Announce(senderId, senderName, port))
        while (scope.isActive) {
            try {
                socket.receive(packet)
                if (Discovery.decodeRequest(packet.data, packet.length) == null) continue
                socket.send(DatagramPacket(announce, announce.size, packet.socketAddress))
            } catch (_: SocketTimeoutException) {
                // Just the periodic chance to observe cancellation.
            } catch (e: IOException) {
                break // stop() closed the socket
            }
        }
    }

    fun stop() {
        tcpSocket?.let { runCatching { it.close() } }
        tcpSocket = null
        udpSocket?.let { runCatching { it.close() } }
        udpSocket = null
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private companion object {
        const val TAG = "server"
        const val TIMEOUT_MS = 1_000
    }
}

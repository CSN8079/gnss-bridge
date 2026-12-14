package io.github.csn8079.gnssbridge.session

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * A bidirectional byte pipe to a peer. The session layer does not care whether it rides on
 * TCP, Bluetooth RFCOMM or something else, which keeps the protocol testable on the JVM.
 */
interface Link : Closeable {
    /** Short transport label for logs and the UI. */
    val transport: String
    /** Human readable description of the peer, for logs and the UI. */
    val description: String
    val inputStream: InputStream
    val outputStream: OutputStream
    val isConnected: Boolean

    /** Bytes that have arrived and are waiting to be read; 0 when there are none. */
    fun bytesAvailable(): Int = try {
        inputStream.available()
    } catch (_: IOException) {
        0
    }
}

/** A connected TCP socket. */
class TcpLink(private val socket: Socket, override val description: String) : Link {
    override val transport: String get() = "TCP"

    override val inputStream: InputStream by lazy { socket.getInputStream() }

    override val outputStream: OutputStream by lazy { BufferedOutputStream(socket.getOutputStream(), 16 * 1024) }

    override val isConnected: Boolean get() = socket.isConnected && !socket.isClosed

    val remoteAddress: String? get() = socket.inetAddress?.hostAddress

    override fun close() {
        socket.close()
    }
}

/** Pairs of a local identity and the tokens issued to, or received from, other devices. */
interface TokenStore {
    /** Used by the sender: tokens it handed out to receivers. */
    interface SenderSide {
        fun receiverToken(deviceId: String): ByteArray?
        fun putReceiver(deviceId: String, token: ByteArray, name: String)
        fun receivers(): List<Peer>
        fun removeReceiver(deviceId: String)
    }

    /** Used by the receiver: tokens it received from senders. */
    interface ReceiverSide {
        fun senderToken(senderId: String): ByteArray?
        fun putSender(senderId: String, token: ByteArray, name: String)
        fun senders(): List<Peer>
        fun removeSender(senderId: String)
    }

    data class Peer(val id: String, val name: String, val lastSeenMs: Long)
}

/** Process-wide store for tests and tools; the app uses the SharedPreferences-backed one. */
class InMemoryTokenStore : TokenStore.SenderSide, TokenStore.ReceiverSide {
    private class Entry(val token: ByteArray, val name: String, var lastSeenMs: Long)

    private val receivers = LinkedHashMap<String, Entry>()
    private val senders = LinkedHashMap<String, Entry>()

    @Synchronized
    override fun receiverToken(deviceId: String): ByteArray? = receivers[deviceId]?.token

    @Synchronized
    override fun putReceiver(deviceId: String, token: ByteArray, name: String) {
        receivers[deviceId] = Entry(token, name, System.currentTimeMillis())
    }

    @Synchronized
    override fun receivers(): List<TokenStore.Peer> =
        receivers.map { (id, e) -> TokenStore.Peer(id, e.name, e.lastSeenMs) }

    @Synchronized
    override fun removeReceiver(deviceId: String) {
        receivers.remove(deviceId)
    }

    @Synchronized
    override fun senderToken(senderId: String): ByteArray? = senders[senderId]?.token

    @Synchronized
    override fun putSender(senderId: String, token: ByteArray, name: String) {
        senders[senderId] = Entry(token, name, System.currentTimeMillis())
    }

    @Synchronized
    override fun senders(): List<TokenStore.Peer> =
        senders.map { (id, e) -> TokenStore.Peer(id, e.name, e.lastSeenMs) }

    @Synchronized
    override fun removeSender(senderId: String) {
        senders.remove(senderId)
    }
}

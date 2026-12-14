package io.github.csn8079.gnssbridge.proto

/**
 * UDP discovery packets exchanged on the same port number as the TCP stream.
 *
 * They are deliberately unauthenticated: they only name a sender that is already listening on
 * a well-known port, and every resulting session still has to go through the handshake.
 */
object Discovery {
    private val REQUEST_MAGIC = "GNBD".toByteArray(Charsets.US_ASCII)
    private val ANNOUNCE_MAGIC = "GNBA".toByteArray(Charsets.US_ASCII)

    data class Announce(val senderId: String, val senderName: String, val tcpPort: Int)

    /** Broadcast by a receiver: "is there a sender on this network?" */
    fun encodeRequest(deviceId: String): ByteArray =
        ByteWriter(56).raw(REQUEST_MAGIC).u8(PROTOCOL_VERSION).str(deviceId).toByteArray()

    /** Returns the requester's device id, or null when the datagram is not a request. */
    fun decodeRequest(data: ByteArray, length: Int = data.size): String? =
        decode(data, length, REQUEST_MAGIC) { r -> r.str().also { r.expectEnd() } }

    /** Sender's unicast answer. */
    fun encodeAnnounce(announce: Announce): ByteArray = ByteWriter(120)
        .raw(ANNOUNCE_MAGIC)
        .u8(PROTOCOL_VERSION)
        .str(announce.senderId)
        .str(announce.senderName)
        .u16(announce.tcpPort)
        .toByteArray()

    /** Returns the announcement, or null when the datagram is not one. */
    fun decodeAnnounce(data: ByteArray, length: Int = data.size): Announce? =
        decode(data, length, ANNOUNCE_MAGIC) { r ->
            val id = r.str()
            val name = r.str()
            val port = r.u16()
            r.expectEnd()
            Announce(id, name, port)
        }

    private inline fun <T> decode(data: ByteArray, length: Int, magic: ByteArray, body: (ByteReader) -> T): T? {
        if (length < magic.size + 1) return null
        for (i in magic.indices) if (data[i] != magic[i]) return null
        val r = ByteReader(data, 0, length)
        repeat(magic.size) { r.u8() }
        if (r.u8() != PROTOCOL_VERSION) return null
        return try {
            body(r)
        } catch (e: ProtocolException) {
            null
        }
    }
}

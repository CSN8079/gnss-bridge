package io.github.csn8079.gnssbridge.proto

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32

/**
 * One protocol frame: a type byte plus an opaque payload.
 *
 * Wire layout (little-endian):
 * ```
 * +------+------+---------+------+----------+--------+------------+
 * | 0xA7 | 0x47 | version | type | len (u16)| payload| crc32 (u32)|
 * +------+------+---------+------+----------+--------+------------+
 * ```
 * The CRC covers everything from `version` to the end of the payload. Once a session has
 * negotiated keys every frame is encrypted (AES-256-GCM) and the ciphertext plus its 16-byte
 * tag form the payload; the high bit of the type byte flags this.
 */
class Frame(@JvmField val type: Int, @JvmField val payload: ByteArray) {
    val isEncrypted: Boolean get() = type and FrameCodec.FLAG_ENCRYPTED != 0
    val messageType: Int get() = type and FrameCodec.TYPE_MASK

    override fun toString(): String =
        "Frame(type=0x${messageType.toString(16)}, ${payload.size}B${if (isEncrypted) ", enc" else ""})"
}

object FrameCodec {
    const val VERSION = 1
    const val FLAG_ENCRYPTED = 0x80
    const val TYPE_MASK = 0x7F
    const val MAX_PAYLOAD = 32 * 1024
    const val OVERHEAD = 10

    private const val SYNC0 = 0xA7
    private const val SYNC1 = 0x47
    private const val HEADER_LEN = 6
    private const val TRAILER_LEN = 4

    fun encode(type: Int, payload: ByteArray): ByteArray {
        val length = payload.size
        require(length <= MAX_PAYLOAD) { "payload too large: $length" }
        val out = ByteArray(OVERHEAD + length)
        out[0] = SYNC0.toByte()
        out[1] = SYNC1.toByte()
        out[2] = VERSION.toByte()
        out[3] = type.toByte()
        out[4] = (length and 0xFF).toByte()
        out[5] = ((length ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, HEADER_LEN, length)
        val crc = CRC32().apply { update(out, 2, HEADER_LEN - 2 + length) }.value
        val off = out.size - TRAILER_LEN
        for (i in 0 until TRAILER_LEN) out[off + i] = ((crc ushr (8 * i)) and 0xFF).toByte()
        return out
    }

    fun write(output: OutputStream, type: Int, payload: ByteArray) {
        output.write(encode(type, payload))
        output.flush()
    }
}

/**
 * Reads [Frame]s from a byte stream. Blocks until a full frame is available.
 *
 * Leading garbage is skipped by hunting for the sync word, which keeps the reader usable
 * after a peer half-writes a frame. Any other malformation raises [ProtocolException].
 */
class FrameReader(private val input: InputStream) {
    private val scratch = ByteArray(8 * 1024)

    @Throws(IOException::class)
    fun read(): Frame {
        var previous = -1
        while (true) {
            val b = readByte()
            if (previous == SYNC0 && b == SYNC1) break
            previous = b
        }
        val version = readByte()
        val type = readByte()
        val length = readByte() or (readByte() shl 8)
        if (version != FrameCodec.VERSION) throw ProtocolException("unsupported protocol version $version")
        if (length > FrameCodec.MAX_PAYLOAD) throw ProtocolException("frame too large: $length")
        val payload = readFully(length)
        var expected = 0L
        for (i in 0 until 4) expected = expected or (readByte().toLong() shl (8 * i))

        val crc = CRC32()
        crc.update(version)
        crc.update(type)
        crc.update(length and 0xFF)
        crc.update((length shr 8) and 0xFF)
        crc.update(payload)
        if (crc.value != expected) throw ProtocolException("checksum mismatch")
        return Frame(type, payload)
    }

    @Throws(EOFException::class)
    private fun readByte(): Int {
        val n = input.read()
        if (n < 0) throw EOFException("stream closed")
        return n
    }

    @Throws(IOException::class)
    private fun readFully(length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val n = input.read(scratch, 0, minOf(scratch.size, length - done))
            if (n < 0) throw EOFException("stream closed mid-frame")
            System.arraycopy(scratch, 0, out, done, n)
            done += n
        }
        return out
    }

    private companion object {
        const val SYNC0 = 0xA7
        const val SYNC1 = 0x47
    }
}

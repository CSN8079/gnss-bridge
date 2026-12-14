package io.github.csn8079.gnssbridge.proto

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Thrown when bytes on the wire do not match the protocol. The session is dropped. */
class ProtocolException(message: String) : IOException(message)

/**
 * Minimal little-endian binary writer used by the wire protocol.
 *
 * All integers are unsigned unless noted; strings and byte blobs are length-prefixed with a 16-bit length.
 */
class ByteWriter(initialCapacity: Int = 96) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun u8(value: Int): ByteWriter = apply { out.write(value and 0xFF) }

    fun u16(value: Int): ByteWriter = apply {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    fun u32(value: Long): ByteWriter = apply {
        var v = value
        repeat(4) {
            out.write((v and 0xFF).toInt())
            v = v ushr 8
        }
    }

    fun u64(value: Long): ByteWriter = apply {
        var v = value
        repeat(8) {
            out.write((v and 0xFF).toInt())
            v = v ushr 8
        }
    }

    fun i32(value: Int): ByteWriter = u32(value.toLong() and 0xFFFFFFFFL)

    fun i64(value: Long): ByteWriter = u64(value)

    fun f32(value: Float): ByteWriter = u32(java.lang.Float.floatToRawIntBits(value).toLong() and 0xFFFFFFFFL)

    fun raw(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ByteWriter =
        apply { out.write(bytes, offset, length) }

    /** Writes a byte blob prefixed with its 16-bit length. */
    fun bytes16(bytes: ByteArray): ByteWriter = apply {
        u16(bytes.size)
        raw(bytes)
    }

    /** Writes a UTF-8 string prefixed with its 16-bit byte length. */
    fun str(value: String): ByteWriter = apply {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 0xFFFF) { "string too long: ${bytes.size} bytes" }
        bytes16(bytes)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Counterpart of [ByteWriter]. Throws [ProtocolException] when the buffer is truncated. */
class ByteReader(private val buf: ByteArray, start: Int = 0, private val end: Int = buf.size) {
    var position: Int = start
        private set

    val remaining: Int get() = end - position

    private fun need(count: Int) {
        if (count > remaining) throw ProtocolException("truncated message: need $count more byte(s)")
    }

    fun u8(): Int {
        need(1)
        return buf[position++].toInt() and 0xFF
    }

    fun u16(): Int = u8() or (u8() shl 8)

    fun u32(): Long {
        var v = 0L
        repeat(4) { v = v or (u8().toLong() shl (8 * it)) }
        return v
    }

    fun i32(): Int = u32().toInt()

    fun u64(): Long {
        var v = 0L
        repeat(8) { v = v or (u8().toLong() shl (8 * it)) }
        return v
    }

    fun i64(): Long = u64()

    fun f32(): Float = Float.fromBits(i32())

    fun raw(count: Int): ByteArray {
        require(count >= 0) { "negative length $count" }
        need(count)
        val bytes = buf.copyOfRange(position, position + count)
        position += count
        return bytes
    }

    fun bytes16(): ByteArray = raw(u16())

    fun str(): String = String(bytes16(), Charsets.UTF_8)

    fun expectEnd() {
        if (remaining != 0) throw ProtocolException("$remaining trailing byte(s)")
    }

    /** Copies a range of the underlying buffer (already consumed or not). */
    fun slice(from: Int, to: Int): ByteArray = buf.copyOfRange(from, to)
}

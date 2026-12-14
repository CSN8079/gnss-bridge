package io.github.csn8079.gnssbridge.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class FrameCodecTest {
    private val payload = ByteArray(5_000) { ((it * 7 + 3) and 0xFF).toByte() }

    @Test
    fun roundTripsOneFrame() {
        val bytes = FrameCodec.encode(MsgType.FIX, payload)
        assertEquals(FrameCodec.OVERHEAD + payload.size, bytes.size)

        val frame = FrameReader(ByteArrayInputStream(bytes)).read()
        assertEquals(MsgType.FIX, frame.messageType)
        assertFalse(frame.isEncrypted)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun writesFramesToAStreamBackToBack() {
        val out = ByteArrayOutputStream()
        FrameCodec.write(out, MsgType.PING, byteArrayOf(1))
        FrameCodec.write(out, MsgType.PING or FrameCodec.FLAG_ENCRYPTED, ByteArray(0))
        val reader = FrameReader(ByteArrayInputStream(out.toByteArray()))

        assertEquals(MsgType.PING, reader.read().messageType)
        val second = reader.read()
        assertTrue(second.isEncrypted)
        assertEquals(MsgType.PING, second.messageType)
        assertEquals(0, second.payload.size)
    }

    @Test
    fun skipsLeadingGarbageIncludingAStraySyncByte() {
        val garbage = byteArrayOf(0x00, 0x13, 0xA7.toByte(), 0x00, 0x01, 0xA7.toByte())
        val stream = ByteArrayInputStream(garbage + FrameCodec.encode(MsgType.BYE, byteArrayOf(9)))
        val frame = FrameReader(stream).read()
        assertEquals(MsgType.BYE, frame.messageType)
        assertArrayEquals(byteArrayOf(9), frame.payload)
    }

    @Test
    fun corruptedPayloadFailsTheChecksum() {
        val bytes = FrameCodec.encode(MsgType.FIX, payload)
        bytes[20] = (bytes[20] + 1).toByte()
        try {
            FrameReader(ByteArrayInputStream(bytes)).read()
            fail("corrupted frame accepted")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("checksum"))
        }
    }

    @Test
    fun corruptedHeaderFailsTheChecksum() {
        val bytes = FrameCodec.encode(MsgType.FIX, payload)
        bytes[3] = MsgType.STATUS.toByte()
        try {
            FrameReader(ByteArrayInputStream(bytes)).read()
            fail("frame with a flipped type accepted")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("checksum"))
        }
    }

    @Test
    fun unknownVersionIsRejected() {
        val bytes = FrameCodec.encode(MsgType.FIX, payload)
        bytes[2] = 2
        try {
            FrameReader(ByteArrayInputStream(bytes)).read()
            fail("unknown version accepted")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("version"))
        }
    }

    @Test
    fun oversizedLengthIsRejectedWithoutReadingTheBody() {
        val header = byteArrayOf(0xA7.toByte(), 0x47, 1, MsgType.FIX.toByte(), 0xFF.toByte(), 0xFF.toByte())
        try {
            FrameReader(ByteArrayInputStream(header)).read()
            fail("oversized frame accepted")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("too large"))
        }
    }

    @Test
    fun truncatedFrameRaisesEof() {
        val bytes = FrameCodec.encode(MsgType.FIX, payload)
        val cut = bytes.copyOf(bytes.size - 100)
        try {
            FrameReader(ByteArrayInputStream(cut)).read()
            fail("truncated frame accepted")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun cleanEndOfStreamRaisesEof() {
        try {
            FrameReader(ByteArrayInputStream(ByteArray(0))).read()
            fail("empty stream accepted")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun maxPayloadRoundTrips() {
        val big = ByteArray(FrameCodec.MAX_PAYLOAD)
        val frame = FrameReader(ByteArrayInputStream(FrameCodec.encode(0x01, big))).read()
        assertEquals(FrameCodec.MAX_PAYLOAD, frame.payload.size)
    }
}

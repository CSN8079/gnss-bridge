package io.github.csn8079.gnssbridge.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BytesTest {
    @Test
    fun roundTripsEveryType() {
        val bytes = ByteWriter()
            .u8(0xFF).u16(0xBEEF).u32(0xDEADBEEFL).u64(-1L).i64(Long.MIN_VALUE)
            .f32(1.5f).bytes16(byteArrayOf(1, 2, 3)).str("定位 ✓")
            .toByteArray()

        val r = ByteReader(bytes)
        assertEquals(0xFF, r.u8())
        assertEquals(0xBEEF, r.u16())
        assertEquals(0xDEADBEEFL, r.u32())
        assertEquals(-1L, r.u64())
        assertEquals(Long.MIN_VALUE, r.i64())
        assertEquals(1.5f, r.f32(), 0f)
        assertArrayEquals(byteArrayOf(1, 2, 3), r.bytes16())
        assertEquals("定位 ✓", r.str())
        assertEquals(0, r.remaining)
    }

    @Test
    fun integersAreLittleEndian() {
        assertEquals(listOf<Byte>(0xEF.toByte(), 0xBE.toByte()), ByteWriter().u16(0xBEEF).toByteArray().toList())
        assertEquals(
            listOf<Byte>(0x78.toByte(), 0x56.toByte(), 0x34.toByte(), 0x12.toByte()),
            ByteWriter().u32(0x12345678L).toByteArray().toList(),
        )
    }

    @Test(expected = ProtocolException::class)
    fun truncatedBufferThrows() {
        ByteReader(byteArrayOf(1, 2)).u32()
    }

    @Test(expected = ProtocolException::class)
    fun trailingBytesThrow() {
        ByteReader(byteArrayOf(1, 2)).also { it.u8() }.expectEnd()
    }

    @Test
    fun zeroLengthBlobAndEmptyStringRoundTrip() {
        val r = ByteReader(ByteWriter().bytes16(ByteArray(0)).str("").toByteArray())
        assertArrayEquals(ByteArray(0), r.bytes16())
        assertEquals("", r.str())
        r.expectEnd()
    }
}

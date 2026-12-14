package io.github.csn8079.gnssbridge.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiscoveryTest {
    @Test
    fun requestRoundTrips() {
        val packet = Discovery.encodeRequest("tablet-é-1")
        assertEquals("tablet-é-1", Discovery.decodeRequest(packet))
        // Only the first `length` bytes are considered, as with a received datagram.
        val padded = packet + ByteArray(10)
        assertEquals("tablet-é-1", Discovery.decodeRequest(padded, packet.size))
    }

    @Test
    fun announceRoundTrips() {
        val announce = Discovery.Announce("sender-1", "小米17 Max", 47890)
        val packet = Discovery.encodeAnnounce(announce)
        assertEquals(announce, Discovery.decodeAnnounce(packet))
        assertArrayEquals(packet, Discovery.encodeAnnounce(Discovery.decodeAnnounce(packet)!!))
    }

    @Test
    fun unrelatedDatagramsAreIgnored() {
        assertNull(Discovery.decodeRequest(ByteArray(0)))
        assertNull(Discovery.decodeRequest("GNBA".toByteArray() + byteArrayOf(1)))
        assertNull(Discovery.decodeRequest(Discovery.encodeRequest("x"), 2))
        assertNull(Discovery.decodeAnnounce(Discovery.encodeRequest("x")))
        assertNull(Discovery.decodeRequest(Discovery.encodeAnnounce(Discovery.Announce("a", "b", 1))))
    }

    @Test
    fun otherVersionsAreIgnored() {
        val request = Discovery.encodeRequest("x")
        request[4] = 2
        assertNull(Discovery.decodeRequest(request))
        val announce = Discovery.encodeAnnounce(Discovery.Announce("a", "b", 1))
        announce[4] = 0
        assertNull(Discovery.decodeAnnounce(announce))
    }
}

package io.github.csn8079.gnssbridge.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPortTest {
    @Test
    fun parsesHostAndPort() {
        assertEquals(HostPort("192.168.43.1", 47890), HostPort.parse("192.168.43.1:47890"))
        assertEquals(HostPort("phone.local", 1), HostPort.parse("phone.local:1"))
        assertEquals(HostPort("255.255.255.255", 65535), HostPort.parse("255.255.255.255:65535"))
    }

    @Test
    fun fallsBackToTheDefaultPort() {
        assertEquals(HostPort("192.168.43.1", 47890), HostPort.parse("192.168.43.1"))
        assertEquals(HostPort("10.0.0.2", 10110), HostPort.parse("10.0.0.2", 10110))
    }

    @Test
    fun acceptsBracketedIpv6() {
        assertEquals(HostPort("fe80::1", 47890), HostPort.parse("[fe80::1]:47890"))
        assertEquals(HostPort("::1", 47890), HostPort.parse("[::1]"))
    }

    @Test
    fun trimsSurroundingWhitespace() {
        assertEquals(HostPort("192.168.43.1", 47890), HostPort.parse("  192.168.43.1:47890 \n"))
    }

    @Test
    fun rejectsMalformedAddresses() {
        for (bad in listOf("", "   ", ":123", "host:", "host:0", "host:65536", "host:abc", "fe80::1", "a b:1", "http://1.2.3.4", "1.2.3.4:1:2")) {
            assertNull("should reject \"$bad\"", HostPort.parse(bad))
        }
    }

    @Test
    fun printsAsHostPort() {
        assertEquals("192.168.43.1:47890", HostPort("192.168.43.1", 47890).toString())
    }
}

class RateMeterTest {
    @Test
    fun rateIsEventsPerSecondOverTheWindow() {
        val meter = RateMeter(10_000)
        repeat(25) { meter.tick(it * 400L) }
        assertEquals(2.5f, meter.rate(10_000), 1e-4f)
    }

    @Test
    fun oldEventsFallOutOfTheWindow() {
        val meter = RateMeter(1_000)
        meter.tick(0)
        meter.tick(100)
        assertEquals(2f, meter.rate(500), 1e-4f)
        assertEquals(1f, meter.rate(1_000), 1e-4f)
        assertEquals(0f, meter.rate(5_000), 1e-4f)
    }

    @Test
    fun aSteadyStreamReadsItsTrueRateWhateverTheWindowPhase() {
        val meter = RateMeter(5_000)
        var now = 0L
        repeat(12) {
            meter.tick(now)
            now += 1_000
        }
        repeat(8) {
            meter.tick(now)
            for (offset in 0..750 step 250) assertEquals("at ${now + offset}", 1f, meter.rate(now + offset), 0.01f)
            now += 1_000
        }
    }

    @Test
    fun aStreamThatStopsDecaysInsteadOfFreezing() {
        val meter = RateMeter(5_000)
        repeat(5) { meter.tick(it * 1_000L) }
        assertEquals(1f, meter.rate(4_000), 0.01f)
        assertEquals(1f, meter.rate(5_500), 0.01f) // 1.5 s of silence is still a normal gap
        assertTrue("rate ${meter.rate(7_000)}", meter.rate(7_000) < 0.8f) // 3 s is not
        assertEquals(0f, meter.rate(10_000), 0f)
    }

    @Test
    fun aSingleEventCountsAsOnePerWindow() {
        val meter = RateMeter(2_000)
        meter.tick(10)
        assertEquals(0.5f, meter.rate(10), 1e-4f)
        meter.tick(10) // same millisecond: no gap to measure, fall back to counting
        assertEquals(1f, meter.rate(10), 1e-4f)
    }

    @Test
    fun resetClearsTheHistory() {
        val meter = RateMeter(1_000)
        repeat(10) { meter.tick(it.toLong()) }
        meter.reset()
        assertEquals(0f, meter.rate(10), 0f)
    }
}

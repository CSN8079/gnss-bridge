package io.github.csn8079.gnssbridge.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagesTest {
    private fun roundTripFix(fix: Fix): Fix = Fix.decode(ByteReader(fix.encode()))

    @Test
    fun fixWithEveryOptionalField() {
        val fix = Fix(
            source = Source.GPS, latE7 = 39_908_722_0L, lonE7 = 116_397_499_0L, accuracyM = 3.5f,
            timeUtcMs = 1_732_000_000_000L, elapsedNs = 987_654_321_000L, ageMs = 120, sequence = 4_294_967_295L,
            altitudeM = 55.5f, speedMps = 12.25f, bearingDeg = 271.5f, verticalAccM = 6.1f,
            speedAccMps = 0.4f, bearingAccDeg = 12f, satellites = 19,
        )
        val decoded = roundTripFix(fix)
        assertEquals(fix, decoded)
        assertEquals(39.908722, decoded.latitude, 1e-9)
        assertEquals(116.397499, decoded.longitude, 1e-9)
        assertEquals(127, decoded.flags)
    }

    @Test
    fun fixWithoutOptionalFields() {
        val fix = Fix(Source.NETWORK, -1_234_567L, 9_876_543L, 65f, 5L, 6L, 0, 1)
        assertEquals(fix, roundTripFix(fix))
        assertEquals(0, fix.flags)
        assertNull(fix.satellites)
    }

    @Test
    fun fixFieldsAreOptionalIndependently() {
        val fix = Fix(Source.GPS, 1, -1, 1f, 1, 1, 0, 0, altitudeM = 10f, speedMps = 0f, satellites = 0)
        val decoded = roundTripFix(fix)
        assertEquals(fix, decoded)
        assertEquals(FixFlag.HAS_ALTITUDE or FixFlag.HAS_SPEED or FixFlag.HAS_SATELLITES, decoded.flags)
        assertEquals(0f, decoded.speedMps!!)
        assertEquals(0, decoded.satellites!!)
    }

    @Test
    fun truncatedFixIsRejected() {
        val encoded = Fix(Source.GPS, 1, 1, 1f, 1, 1, 0, 0, altitudeM = 1f).encode()
        try {
            Fix.decode(ByteReader(encoded, 0, encoded.size - 2))
            throw AssertionError("truncated FIX accepted")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("truncated"))
        }
    }

    @Test
    fun helloCoreIsIdenticalWhenEncodedAndDecoded() {
        val pub = Crypto.newEphemeralKeyPair().public.encoded
        val hello = Hello("dev-1", "小米平板", pub, null)
        val decoded = Hello.decode(ByteReader(hello.encode()))
        assertEquals("dev-1", decoded.deviceId)
        assertEquals("小米平板", decoded.deviceName)
        assertArrayEquals(pub, decoded.ephPub)
        assertNull(decoded.tokenProof)
        assertArrayEquals(hello.core, decoded.core)
        assertArrayEquals(hello.encode(), decoded.encode())
    }

    @Test
    fun helloCarriesATokenProofWhenPresent() {
        val pub = Crypto.newEphemeralKeyPair().public.encoded
        val bare = Hello("dev-1", "d", pub, null)
        val withProof = Hello("dev-1", "d", pub, Handshake.tokenProof(Crypto.randomToken(), bare.core), bare.core)
        val decoded = Hello.decode(ByteReader(withProof.encode()))
        assertArrayEquals(withProof.tokenProof, decoded.tokenProof)
        assertArrayEquals(bare.core, decoded.core)
    }

    @Test(expected = ProtocolException::class)
    fun helloWithUnknownProtocolVersionIsRejected() {
        val bytes = Hello("d", "n", Crypto.newEphemeralKeyPair().public.encoded, null).encode()
        bytes[0] = 99
        Hello.decode(ByteReader(bytes))
    }

    @Test
    fun challengeRoundTrips() {
        val challenge = Challenge(Crypto.newEphemeralKeyPair().public.encoded, Crypto.randomNonce(), "s-1", "小米17 Max", paired = true)
        val decoded = Challenge.decode(ByteReader(challenge.encode()))
        assertArrayEquals(challenge.ephPub, decoded.ephPub)
        assertArrayEquals(challenge.nonce, decoded.nonce)
        assertEquals("s-1", decoded.senderId)
        assertEquals("小米17 Max", decoded.senderName)
        assertTrue(decoded.paired)
        val unpaired = Challenge(challenge.ephPub, challenge.nonce, challenge.senderId, challenge.senderName, paired = false)
        assertFalse(Challenge.decode(ByteReader(unpaired.encode())).paired)
    }

    @Test
    fun welcomeRoundTripsBothVariants() {
        val token = Crypto.randomToken()
        val fresh = Welcome("s-1", "phone", token, null)
        val again = Welcome("s-1", "phone", null, Handshake.senderProof(token, Crypto.sha256(token)))

        val a = Welcome.decode(ByteReader(fresh.encode()))
        assertArrayEquals(token, a.newToken)
        assertNull(a.senderProof)

        val b = Welcome.decode(ByteReader(again.encode()))
        assertNull(b.newToken)
        assertArrayEquals(again.senderProof, b.senderProof)
        assertEquals("phone", b.senderName)
    }

    @Test
    fun statusRoundTrips() {
        val status = Status(87, charging = true, satellitesVisible = 31, satellitesUsed = 12, timeToFirstFixMs = 4_100, uptimeMs = 123_456, locationEnabled = true, fixRateHundredths = 100)
        assertEquals(status, Status.decode(ByteReader(status.encode())))
        assertEquals(-1, Status.decode(ByteReader(status.copy(batteryPct = -1).encode())).batteryPct)
    }

    @Test
    fun satsRoundTrips() {
        val sats = Sats(
            listOf(
                SatInfo(3, 1, 38.5f, 60f, 120f, usedInFix = true, hasEphemeris = true, hasAlmanac = false),
                SatInfo(65535, 6, 0f, -10f, 359.9f, usedInFix = false, hasEphemeris = false, hasAlmanac = true),
                SatInfo(193, 3, 25f, 5f, 5f, usedInFix = true, hasEphemeris = false, hasAlmanac = false),
            ),
        )
        assertEquals(sats, Sats.decode(ByteReader(sats.encode())))
    }

    @Test
    fun smallMessagesRoundTrip() {
        assertEquals("GPGGA,123519", Nmea.decode(ByteReader(Nmea("GPGGA,123519").encode())).sentence)
        assertEquals(0x0123_4567_89AB_CDEFL, Ping.decode(ByteReader(Ping(0x0123_4567_89AB_CDEFL).encode())).nonce)
        assertEquals(-5L, Pong.decode(ByteReader(Pong(-5L).encode())).nonce)
        assertEquals("stop", Bye.decode(ByteReader(Bye("stop").encode())).reason)
        val reject = Reject.decode(ByteReader(Reject(RejectReason.BAD_PIN, "nope").encode()))
        assertEquals(RejectReason.BAD_PIN, reject.reason)
        assertEquals("nope", reject.message)
        val proof = Crypto.randomToken()
        assertArrayEquals(proof, Auth.decode(ByteReader(Auth(proof).encode())).pinProof)
    }
}

package io.github.csn8079.gnssbridge.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CryptoTest {
    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    // RFC 4231, test case 2.
    @Test
    fun hmacSha256MatchesRfc4231() {
        val mac = Crypto.hmacSha256("Jefe".toByteArray(), "what do ya want for nothing?".toByteArray())
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", mac.hex())
    }

    // RFC 5869, test case 1 (SHA-256).
    @Test
    fun hkdfMatchesRfc5869() {
        val okm = Crypto.hkdfSha256(
            ikm = hex("0b".repeat(22)),
            salt = hex("000102030405060708090a0b0c"),
            info = hex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.hex(),
        )
    }

    @Test
    fun hkdfOutputsAreDistinctPerInfoAndLongerThanOneBlock() {
        val ikm = Crypto.randomBytes(32)
        val a = Crypto.hkdfSha256(ikm, ByteArray(0), "a".toByteArray(), 64)
        val b = Crypto.hkdfSha256(ikm, ByteArray(0), "b".toByteArray(), 64)
        assertEquals(64, a.size)
        assertEquals(64, b.size)
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun ecdhAgreesOnBothSides() {
        val a = Crypto.newEphemeralKeyPair()
        val b = Crypto.newEphemeralKeyPair()
        val fromA = Crypto.ecdh(a.private, b.public.encoded)
        val fromB = Crypto.ecdh(b.private, a.public.encoded)
        assertEquals(32, fromA.size)
        assertArrayEquals(fromA, fromB)
    }

    @Test
    fun ecdhRejectsGarbageKeys() {
        val a = Crypto.newEphemeralKeyPair()
        try {
            Crypto.ecdh(a.private, Crypto.randomBytes(91))
            fail("random key accepted")
        } catch (_: java.security.GeneralSecurityException) {
            // expected
        }
    }

    @Test
    fun secureChannelRoundTripsInOrder() {
        val keyA = Crypto.randomBytes(32)
        val keyB = Crypto.randomBytes(32)
        val alice = SecureChannel(keyA, keyB)
        val bob = SecureChannel(keyB, keyA)

        val first = alice.seal(MsgType.FIX, byteArrayOf(1, 2, 3))
        val second = alice.seal(MsgType.STATUS, ByteArray(0))
        assertTrue(first.isEncrypted)
        assertEquals(MsgType.FIX, first.messageType)

        val openedFirst = bob.open(first)
        val openedSecond = bob.open(second)
        assertEquals(MsgType.FIX, openedFirst.messageType)
        assertFalse(openedFirst.isEncrypted)
        assertArrayEquals(byteArrayOf(1, 2, 3), openedFirst.payload)
        assertArrayEquals(ByteArray(0), openedSecond.payload)
    }

    @Test
    fun ciphertextDiffersForIdenticalPlaintexts() {
        val alice = SecureChannel(Crypto.randomBytes(32), Crypto.randomBytes(32))
        val a = alice.seal(MsgType.PING, byteArrayOf(7))
        val b = alice.seal(MsgType.PING, byteArrayOf(7))
        assertNotEquals(a.payload.toList(), b.payload.toList())
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val key = Crypto.randomBytes(32)
        val sender = SecureChannel(key, Crypto.randomBytes(32))
        val receiver = SecureChannel(Crypto.randomBytes(32), key)
        val sealed = sender.seal(MsgType.FIX, byteArrayOf(1, 2, 3, 4))
        sealed.payload[0] = (sealed.payload[0] + 1).toByte()
        try {
            receiver.open(sealed)
            fail("tampered frame accepted")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("authentication"))
        }
    }

    @Test
    fun swappingTheFrameTypeIsRejected() {
        val key = Crypto.randomBytes(32)
        val sealed = SecureChannel(key, key).seal(MsgType.FIX, byteArrayOf(1))
        try {
            SecureChannel(key, key).open(Frame(MsgType.STATUS or FrameCodec.FLAG_ENCRYPTED, sealed.payload))
            fail("retyped frame accepted")
        } catch (e: SecurityException) {
            // expected: the type byte is authenticated as AAD
        }
    }

    @Test
    fun replayingAFrameIsRejectedBecauseCountersAdvance() {
        val key = Crypto.randomBytes(32)
        val sender = SecureChannel(key, key)
        val receiver = SecureChannel(key, key)
        val sealed = sender.seal(MsgType.PING, byteArrayOf(1))
        receiver.open(sealed)
        try {
            receiver.open(sealed)
            fail("replayed frame accepted")
        } catch (e: SecurityException) {
            // expected
        }
    }

    @Test
    fun plaintextFrameIsRefusedByTheChannel() {
        val key = Crypto.randomBytes(32)
        try {
            SecureChannel(key, key).open(Frame(MsgType.FIX, byteArrayOf(1)))
            fail("plaintext frame accepted")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("encrypted"))
        }
    }

    @Test
    fun proofsBindToTheirInputs() {
        val token = Crypto.randomToken()
        val core = Hello("d", "n", Crypto.newEphemeralKeyPair().public.encoded, null).core
        val other = Hello("d", "other", Crypto.newEphemeralKeyPair().public.encoded, null).core
        val proof = Handshake.tokenProof(token, core)
        assertArrayEquals(proof, Handshake.tokenProof(token, core))
        assertFalse(proof.contentEquals(Handshake.tokenProof(token, other)))
        assertFalse(proof.contentEquals(Handshake.tokenProof(Crypto.randomToken(), core)))

        val shared = Crypto.randomBytes(32)
        assertArrayEquals(Handshake.pinProof(shared, "123456"), Handshake.pinProof(shared, "123456"))
        assertFalse(Handshake.pinProof(shared, "123456").contentEquals(Handshake.pinProof(shared, "654321")))
        assertFalse(Handshake.pinProof(shared, "123456").contentEquals(Handshake.pinProof(Crypto.randomBytes(32), "123456")))
    }

    @Test
    fun handshakeKeysAgreeAndDependOnTheTranscript() {
        val shared = Crypto.randomBytes(32)
        val proof = Crypto.randomBytes(32)
        val transcript = Crypto.randomBytes(32)
        val c2s = Handshake.clientToSender(shared, proof, transcript)
        assertArrayEquals(c2s, Handshake.clientToSender(shared, proof, transcript))
        assertArrayEquals(c2s, Handshake.clientToSender(shared, proof, transcript.copyOf()))
        assertFalse(c2s.contentEquals(Handshake.senderToClient(shared, proof, transcript)))
        assertFalse(c2s.contentEquals(Handshake.clientToSender(shared, null, transcript)))
        assertFalse(c2s.contentEquals(Handshake.clientToSender(shared, proof, Crypto.randomBytes(32))))
    }

    @Test
    fun pinsAreSixDigits() {
        repeat(50) {
            val pin = Crypto.randomPin()
            assertEquals(6, pin.length)
            assertTrue(pin.all { it in '0'..'9' })
        }
    }
}

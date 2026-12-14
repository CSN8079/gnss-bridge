package io.github.csn8079.gnssbridge.proto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** JCE primitives behind the pairing handshake and the encrypted channel. */
object Crypto {
    private const val CURVE = "secp256r1"
    private const val SHARED_SECRET_BYTES = 32
    private val rng = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

    fun randomToken(): ByteArray = randomBytes(TOKEN_BYTES)

    fun randomNonce(): ByteArray = randomBytes(Challenge.NONCE_BYTES)

    /** A fresh six-digit pairing code. */
    fun randomPin(): String = rng.nextInt(1_000_000).toString().padStart(6, '0')

    fun newEphemeralKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(CURVE)) }.generateKeyPair()

    /**
     * Raw ECDH shared secret for a P-256 key pair: the x coordinate of the product point,
     * left-padded to its fixed width. Throws [java.security.GeneralSecurityException] for a
     * malformed key or a key on another curve.
     */
    fun ecdh(privateKey: PrivateKey, peerPublic: ByteArray): ByteArray {
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublic))
        val agreement = KeyAgreement.getInstance("ECDH").apply {
            init(privateKey)
            doPhase(publicKey, true)
        }
        val secret = agreement.generateSecret()
        if (secret.size == SHARED_SECRET_BYTES) return secret
        require(secret.size < SHARED_SECRET_BYTES) { "unexpected ECDH secret length ${secret.size}" }
        return ByteArray(SHARED_SECRET_BYTES - secret.size) + secret
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** RFC 5869 HKDF with SHA-256. An empty [salt] means the all-zero salt of the RFC. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        require(length in 1..255 * 32) { "invalid HKDF output length $length" }
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            block = hmacSha256(prk, block + info + byteArrayOf(counter.toByte()))
            val n = minOf(block.size, length - offset)
            System.arraycopy(block, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }

    /** Constant-time comparison; a null [b] is simply not equal. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray?): Boolean = b != null && MessageDigest.isEqual(a, b)
}

/**
 * Key schedule of the session handshake.
 *
 * ```
 * shared     = ECDH(receiver ephemeral, sender ephemeral)           // forward secret
 * transcript = SHA-256(HELLO core ‖ sender ephemeral key ‖ nonce)
 * ikm        = shared ‖ tokenProof                                   // tokenProof only when offered
 * c2s / s2c  = HKDF-SHA256(ikm, salt = transcript, info = direction)
 * ```
 *
 * Binding the transcript into the salt makes both keys unique per session, and mixing in the
 * pairing token means a peer that merely relays frames can never derive the traffic keys.
 */
object Handshake {
    private val INFO_C2S = "gnssbridge/v1/c2s".toByteArray()
    private val INFO_S2C = "gnssbridge/v1/s2c".toByteArray()
    private val INFO_PIN = "gnssbridge/v1/pin".toByteArray()

    /** Receiver proves it holds [token]; bound to the HELLO so it cannot be replayed elsewhere. */
    fun tokenProof(token: ByteArray, helloCore: ByteArray): ByteArray =
        Crypto.hmacSha256(token, Crypto.sha256(helloCore))

    /** Sender proves it holds [token]; only sent to receivers that already proved theirs. */
    fun senderProof(token: ByteArray, transcript: ByteArray): ByteArray =
        Crypto.hmacSha256(token, transcript)

    fun transcriptHash(helloCore: ByteArray, senderEphPub: ByteArray, nonce: ByteArray): ByteArray =
        Crypto.sha256(
            ByteWriter(32).raw(helloCore).bytes16(senderEphPub).raw(nonce).toByteArray(),
        )

    fun clientToSender(shared: ByteArray, tokenProof: ByteArray?, transcript: ByteArray): ByteArray =
        Crypto.hkdfSha256(ikm(shared, tokenProof), transcript, INFO_C2S)

    fun senderToClient(shared: ByteArray, tokenProof: ByteArray?, transcript: ByteArray): ByteArray =
        Crypto.hkdfSha256(ikm(shared, tokenProof), transcript, INFO_S2C)

    /**
     * PIN proof: keyed with a derivative of the ECDH secret so that an eavesdropper who
     * merely captured the exchange cannot test the million PINs offline.
     */
    fun pinProof(shared: ByteArray, pin: String): ByteArray =
        Crypto.hmacSha256(Crypto.hkdfSha256(shared, ByteArray(0), INFO_PIN), pin.toByteArray(Charsets.UTF_8))

    private fun ikm(shared: ByteArray, tokenProof: ByteArray?): ByteArray =
        if (tokenProof == null) shared else shared + tokenProof
}

/**
 * AES-256-GCM channel with one key per direction. The 12-byte nonce is a per-direction frame
 * counter; keys are fresh for every session, so counters never repeat under one key.
 *
 * [seal] is not thread safe on its own: callers must hold a lock across sealing *and* queueing
 * the frame, otherwise two threads could seal 5 and 6 but transmit them in the other order.
 */
class SecureChannel(sendKey: ByteArray, recvKey: ByteArray) {
    private val sendKeySpec = SecretKeySpec(sendKey, "AES")
    private val recvKeySpec = SecretKeySpec(recvKey, "AES")
    private var sendCounter = 0L
    private var recvCounter = 0L

    fun seal(type: Int, plaintext: ByteArray): Frame {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, sendKeySpec, GCMParameterSpec(TAG_BITS, nonce(sendCounter++)))
        cipher.updateAAD(byteArrayOf(type.toByte()))
        return Frame(type or FrameCodec.FLAG_ENCRYPTED, cipher.doFinal(plaintext))
    }

    /** Decrypts the next frame in order. Throws [SecurityException] when authentication fails. */
    fun open(frame: Frame): Frame {
        if (!frame.isEncrypted) throw SecurityException("expected an encrypted frame but got $frame")
        val type = frame.messageType
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, recvKeySpec, GCMParameterSpec(TAG_BITS, nonce(recvCounter++)))
            cipher.updateAAD(byteArrayOf(type.toByte()))
            return Frame(type, cipher.doFinal(frame.payload))
        } catch (e: AEADBadTagException) {
            throw SecurityException("frame authentication failed", e)
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val NONCE_BYTES = 12

        fun nonce(counter: Long): ByteArray = ByteArray(NONCE_BYTES).also {
            for (i in 0 until 8) it[i] = (counter ushr (8 * i)).toByte()
        }
    }
}

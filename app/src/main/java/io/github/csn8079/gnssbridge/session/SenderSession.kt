package io.github.csn8079.gnssbridge.session

import io.github.csn8079.gnssbridge.proto.Auth
import io.github.csn8079.gnssbridge.proto.Bye
import io.github.csn8079.gnssbridge.proto.ByteReader
import io.github.csn8079.gnssbridge.proto.Challenge
import io.github.csn8079.gnssbridge.proto.Crypto
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Frame
import io.github.csn8079.gnssbridge.proto.FrameCodec
import io.github.csn8079.gnssbridge.proto.Handshake
import io.github.csn8079.gnssbridge.proto.Hello
import io.github.csn8079.gnssbridge.proto.MsgType
import io.github.csn8079.gnssbridge.proto.Nmea
import io.github.csn8079.gnssbridge.proto.Ping
import io.github.csn8079.gnssbridge.proto.Pong
import io.github.csn8079.gnssbridge.proto.ProtocolException
import io.github.csn8079.gnssbridge.proto.Reject
import io.github.csn8079.gnssbridge.proto.RejectReason
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.SecureChannel
import io.github.csn8079.gnssbridge.proto.Status
import io.github.csn8079.gnssbridge.proto.Welcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * The sender's (phone's) half of one session with a receiver.
 *
 * ```
 * receiver                                sender
 *    | -- HELLO (eph key, token proof?) -->   |
 *    | <-- CHALLENGE (eph key, nonce) ----   |   paired?
 *    | <-- WELCOME (sender proof) --------   |   yes: token still valid
 *    | -- CONFIRM ------------------------>  |
 *    | -- AUTH (PIN proof) --------------->  |   no: ask the user for the PIN
 *    | <-- WELCOME (new token) ------------  |
 *    | -- CONFIRM ------------------------>  |
 *    | <==== encrypted location stream ===== |
 * ```
 *
 * A newcomer is turned away with REJECT(BUSY) while [throttle] is pausing new pairings
 * because someone has been guessing codes; receivers that already hold a token are not.
 */
class SenderSession(
    scope: CoroutineScope,
    link: Link,
    private val senderId: String,
    private val senderName: String,
    private val pin: () -> String,
    private val tokens: TokenStore.SenderSide,
    private val onEvent: (Event) -> Unit,
    log: (String) -> Unit = {},
    idleTimeoutMs: Long = WireSession.IDLE_TIMEOUT_MS,
    private val throttle: PinThrottle? = null,
    streamIdleTimeoutMs: Long = WireSession.STREAM_IDLE_TIMEOUT_MS,
) : WireSession(scope, link, log, idleTimeoutMs, streamIdleTimeoutMs) {

    sealed interface Event {
        data class Established(val session: SenderSession) : Event
        data class Closed(val session: SenderSession, val reason: String?) : Event
    }

    @Volatile
    var peerId: String = ""
        private set

    @Volatile
    var peerName: String = ""
        private set

    @Volatile
    var paired: Boolean = false
        private set

    @Volatile
    var rttMs: Long = -1
        private set

    @Volatile
    var framesSent: Long = 0
        private set

    @Volatile
    var lastFixSentAtMs: Long = 0
        private set

    /** Set when the peer announced its shutdown; null when the link merely failed. */
    @Volatile
    var peerByeReason: String? = null
        private set


    val linkDescription: String get() = link.description

    /** Runs the handshake, then serves the peer until the link fails or [close] is called. */
    suspend fun run(): Unit = withContext(Dispatchers.IO) {
        var reason: String? = null
        val watchdog = launchWatchdog()
        try {
            reason = handshake()
            if (reason != null) return@withContext
            established = true
            onEvent(Event.Established(this@SenderSession))
            startWriter()
            serve()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // SocketException/EOFException for a dropped link, ProtocolException for a misbehaving one.
            reason = e.message ?: e.javaClass.simpleName
        } catch (e: GeneralSecurityException) {
            reason = "security: ${e.message}"
        } catch (e: Exception) {
            reason = "${e.javaClass.simpleName}: ${e.message}"
            log("${link.description}: unexpected error ($e)")
        } finally {
            watchdog.cancel()
            close()
            onEvent(Event.Closed(this@SenderSession, reason))
        }
    }

    /** Returns null once the session is established, otherwise the reason it was refused. */
    private suspend fun handshake(): String? {
        val helloFrame = reader.read()
        touch()
        if (helloFrame.isEncrypted || helloFrame.messageType != MsgType.HELLO) return "expected HELLO"
        val hello = try {
            Hello.decode(ByteReader(helloFrame.payload))
        } catch (e: ProtocolException) {
            return e.message
        }

        val eph = Crypto.newEphemeralKeyPair()
        val shared = try {
            Crypto.ecdh(eph.private, hello.ephPub)
        } catch (e: GeneralSecurityException) {
            return "invalid ephemeral key"
        }

        val token = tokens.receiverToken(hello.deviceId)
        val proof = hello.tokenProof
        val alreadyPaired = proof != null && token != null &&
            Crypto.constantTimeEquals(proof, Handshake.tokenProof(token, hello.core))

        val nonce = Crypto.randomNonce()
        val challenge = Challenge(eph.public.encoded, nonce, senderId, senderName, alreadyPaired)
        writeRaw(FrameCodec.encode(MsgType.CHALLENGE, challenge.encode()))

        val transcript = Handshake.transcriptHash(hello.core, challenge.ephPub, nonce)
        // The phone sends with s2c and receives with c2s.
        channel = SecureChannel(
            Handshake.senderToClient(shared, proof, transcript),
            Handshake.clientToSender(shared, proof, transcript),
        )
        peerId = hello.deviceId
        peerName = hello.deviceName

        if (alreadyPaired) {
            val welcome = Welcome(senderId, senderName, newToken = null, senderProof = Handshake.senderProof(token!!, transcript))
            writeRaw(sealNow(MsgType.WELCOME, welcome.encode()))
            paired = true
            return awaitConfirm()
        }

        val pauseMs = throttle?.pausedForMs() ?: 0L
        if (pauseMs > 0L) {
            log("${link.description}: pairing of ${hello.deviceName} refused, new pairings are paused for ${pauseMs / 1000} s")
            writeRaw(sealNow(MsgType.REJECT, Reject(RejectReason.BUSY, "").encode()))
            delay(REJECT_LINGER_MS)
            return "pairing paused"
        }

        var attempt = 0
        while (true) {
            val frame = readEncrypted()
            // While its user is typing, the receiver keeps the link alive with pings (see
            // ReceiverSession.askForPin), so the usual idle watchdog stays in force here and
            // an abandoned prompt does not tie up a slot for long.
            if (frame.messageType == MsgType.PING) {
                writeRaw(sealNow(MsgType.PONG, Pong(Ping.decode(ByteReader(frame.payload)).nonce).encode()))
                continue
            }
            if (frame.messageType != MsgType.AUTH) return "expected AUTH"
            val auth = try {
                Auth.decode(ByteReader(frame.payload))
            } catch (e: ProtocolException) {
                return e.message
            }
            if (Crypto.constantTimeEquals(auth.pinProof, Handshake.pinProof(shared, pin()))) {
                val newToken = Crypto.randomToken()
                throttle?.clear()
                tokens.putReceiver(hello.deviceId, newToken, hello.deviceName)
                writeRaw(sealNow(MsgType.WELCOME, Welcome(senderId, senderName, newToken, null).encode()))
                paired = true
                log("${link.description}: paired with ${hello.deviceName}")
                return awaitConfirm()
            }
            attempt++
            log("${link.description}: wrong PIN from ${hello.deviceName} (attempt $attempt)")
            val causedPauseMs = throttle?.wrongCode() ?: 0L
            if (causedPauseMs > 0L) {
                log("${link.description}: too many wrong codes, new pairings are paused for ${causedPauseMs / 1000} s")
            }
            if (attempt >= MAX_PIN_ATTEMPTS) {
                writeRaw(sealNow(MsgType.REJECT, Reject(RejectReason.TOO_MANY_ATTEMPTS, "").encode()))
                delay(REJECT_LINGER_MS)
                return "too many wrong PIN attempts"
            }
            writeRaw(sealNow(MsgType.REJECT, Reject(RejectReason.BAD_PIN, "").encode()))
        }
    }

    private fun awaitConfirm(): String? {
        val frame = readEncrypted()
        return if (frame.messageType == MsgType.CONFIRM) null else "expected CONFIRM"
    }

    private fun serve() {
        while (true) {
            val frame = readEncrypted()
            when (frame.messageType) {
                MsgType.PING -> sendEncrypted(MsgType.PONG, Pong(Ping.decode(ByteReader(frame.payload)).nonce).encode())
                MsgType.PONG -> {
                    val sentAtNs = Ping.decode(ByteReader(frame.payload)).nonce
                    rttMs = ((System.nanoTime() - sentAtNs) / 1_000_000L).coerceAtLeast(0)
                }
                MsgType.BYE -> {
                    peerByeReason = Bye.decode(ByteReader(frame.payload)).reason
                    log("${link.description}: peer signed off ($peerByeReason)")
                    // Acknowledge so that the peer ends cleanly as well instead of on a reset.
                    sendEncrypted(MsgType.BYE, Bye("").encode())
                    return
                }
                else -> throw ProtocolException("unexpected frame type 0x${frame.messageType.toString(16)}")
            }
        }
    }

    // ---- Data phase; safe to call from any thread. ----

    fun sendFix(fix: Fix): Boolean {
        val sent = sendEncrypted(MsgType.FIX, fix.encode())
        if (sent) {
            framesSent++
            lastFixSentAtMs = nowMs()
        }
        return sent
    }

    fun sendStatus(status: Status): Boolean = sendEncrypted(MsgType.STATUS, status.encode())

    fun sendNmea(sentence: String): Boolean = sendEncrypted(MsgType.NMEA, Nmea(sentence).encode())

    fun sendSats(sats: Sats): Boolean = sendEncrypted(MsgType.SATS, sats.encode())

    fun ping() {
        sendEncrypted(MsgType.PING, Ping(System.nanoTime()).encode())
    }

    fun bye(reason: String) {
        sendEncrypted(MsgType.BYE, Bye(reason).encode())
    }

    companion object {
        const val MAX_PIN_ATTEMPTS = 5
        private const val REJECT_LINGER_MS = 300L
    }
}

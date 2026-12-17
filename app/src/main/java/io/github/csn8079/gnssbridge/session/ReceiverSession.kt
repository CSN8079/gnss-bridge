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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.GeneralSecurityException

/** The receiver's (tablet's) half of one session with a sender. See [SenderSession] for the handshake. */
class ReceiverSession(
    scope: CoroutineScope,
    link: Link,
    private val deviceId: String,
    private val deviceName: String,
    private val tokens: TokenStore.ReceiverSide,
    /** Sender whose pairing token is offered, when the receiver already knows who it is calling. */
    private val expectedSenderId: String?,
    /** Sender named by the pairing code the user scanned, when there was one. */
    private val scannedSenderId: String? = null,
    /** Asks the user for the pairing code; `attempt` counts previous wrong entries. Null gives up. */
    private val requestPin: suspend (attempt: Int) -> String?,
    private val listener: Listener,
    log: (String) -> Unit = {},
    idleTimeoutMs: Long = WireSession.IDLE_TIMEOUT_MS,
    /** How often the pairing-code prompt checks that the phone is still there. */
    private val pinKeepaliveMs: Long = PIN_KEEPALIVE_MS,
    streamIdleTimeoutMs: Long = WireSession.STREAM_IDLE_TIMEOUT_MS,
) : WireSession(scope, link, log, idleTimeoutMs, streamIdleTimeoutMs) {

    interface Listener {
        fun onEstablished(session: ReceiverSession)

        fun onFix(fix: Fix)

        fun onStatus(status: Status)

        fun onNmea(sentence: String)

        fun onSats(sats: Sats)

        fun onClosed(session: ReceiverSession, reason: String?)
    }

    @Volatile
    var senderId: String = ""
        private set

    @Volatile
    var senderName: String = ""
        private set

    @Volatile
    var paired: Boolean = false
        private set

    @Volatile
    var rttMs: Long = -1
        private set

    @Volatile
    var framesReceived: Long = 0
        private set

    /** True when the sender refused the handshake with a REJECT frame, e.g. after wrong pairing codes. */
    @Volatile
    var refused: Boolean = false
        private set

    /** Set when the sender announced its shutdown (for example "user stopped"); null on link failure. */
    @Volatile
    var peerByeReason: String? = null
        private set

    val linkDescription: String get() = link.description

    /** Runs the handshake, then consumes the stream until the link fails or [close] is called. */
    suspend fun run(): Unit = withContext(Dispatchers.IO) {
        var reason: String? = null
        val watchdog = launchWatchdog()
        try {
            reason = handshake()
            if (reason != null) return@withContext
            established = true
            startWriter()
            listener.onEstablished(this@ReceiverSession)
            serve()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            reason = e.message ?: e.javaClass.simpleName
        } catch (e: GeneralSecurityException) {
            reason = "security: ${e.message}"
        } catch (e: SecurityException) {
            reason = "security: ${e.message}"
        } catch (e: Refusal) {
            reason = e.message
        } catch (e: Exception) {
            reason = "${e.javaClass.simpleName}: ${e.message}"
            log("${link.description}: unexpected error ($e)")
        } finally {
            watchdog.cancel()
            close()
            listener.onClosed(this@ReceiverSession, reason)
        }
    }

    /** Tells the sender this was deliberate rather than a crash. */
    fun signOff(reason: String) {
        sendEncrypted(MsgType.BYE, Bye(reason).encode())
    }

    /** Returns null once the session is established, otherwise the reason it failed. */
    private suspend fun handshake(): String? {
        val eph = Crypto.newEphemeralKeyPair()
        val token = expectedSenderId?.let { tokens.senderToken(it) }
        var hello = Hello(deviceId, deviceName, eph.public.encoded, null)
        if (token != null) hello = Hello(deviceId, deviceName, hello.ephPub, Handshake.tokenProof(token, hello.core), hello.core)
        writeRaw(FrameCodec.encode(MsgType.HELLO, hello.encode()))

        val frame = reader.read()
        touch()
        if (frame.isEncrypted || frame.messageType != MsgType.CHALLENGE) return "expected CHALLENGE"
        val challenge = try {
            Challenge.decode(ByteReader(frame.payload))
        } catch (e: ProtocolException) {
            return e.message
        }

        // A scanned code names the phone it came from. If somebody else answers, the code must
        // not be typed into that device, so this is checked before the user is asked.
        if (scannedSenderId != null && challenge.senderId != scannedSenderId) {
            log("${link.description}: expected sender $scannedSenderId but ${challenge.senderId} answered")
            return "not the phone the code was scanned from"
        }

        val shared = try {
            Crypto.ecdh(eph.private, challenge.ephPub)
        } catch (e: GeneralSecurityException) {
            return "invalid challenge key"
        }
        val transcript = Handshake.transcriptHash(hello.core, challenge.ephPub, challenge.nonce)
        // The tablet sends with c2s and receives with s2c.
        channel = SecureChannel(
            Handshake.clientToSender(shared, hello.tokenProof, transcript),
            Handshake.senderToClient(shared, hello.tokenProof, transcript),
        )

        if (challenge.paired) {
            val welcome = readEncrypted()
            if (welcome.messageType != MsgType.WELCOME) return "expected WELCOME"
            val parsed = Welcome.decode(ByteReader(welcome.payload))
            val proof = parsed.senderProof
            if (proof == null || !Crypto.constantTimeEquals(proof, Handshake.senderProof(token!!, transcript))) {
                log("${link.description}: sender did not prove its identity")
                return "sender identity not confirmed"
            }
            writeRaw(sealNow(MsgType.CONFIRM, ByteArray(0)))
            adopt(parsed.senderId, parsed.senderName)
            return null
        }

        // The phone may turn a newcomer away at once, for example while it pauses new pairings
        // after too many wrong codes; then there is no point in asking for a code.
        if (awaitInput(EARLY_REJECT_WAIT_MS)) {
            val early = readEncrypted()
            if (early.messageType != MsgType.REJECT) return "unexpected reply 0x${early.messageType.toString(16)}"
            refused = true
            return "pairing refused by the sender"
        }

        var attempt = 0
        while (attempt < MAX_PIN_ATTEMPTS) {
            val pin = askForPin(attempt)
            if (pin == null) return "pairing cancelled"
            touch()
            writeRaw(sealNow(MsgType.AUTH, Auth(Handshake.pinProof(shared, pin.trim())).encode()))

            val reply = readEncrypted()
            when (reply.messageType) {
                MsgType.WELCOME -> {
                    val parsed = Welcome.decode(ByteReader(reply.payload))
                    val newToken = parsed.newToken ?: return "WELCOME without a pairing token"
                    tokens.putSender(parsed.senderId, newToken, parsed.senderName)
                    writeRaw(sealNow(MsgType.CONFIRM, ByteArray(0)))
                    adopt(parsed.senderId, parsed.senderName)
                    log("${link.description}: paired with ${parsed.senderName}")
                    return null
                }

                MsgType.REJECT -> {
                    refused = true
                    val reject = Reject.decode(ByteReader(reply.payload))
                    if (reject.reason == RejectReason.TOO_MANY_ATTEMPTS) return "too many wrong PIN attempts"
                    // Anything other than "wrong code" (such as pairings being paused on the phone)
                    // is not going to change if the user simply types another code.
                    if (reject.reason != RejectReason.BAD_PIN) return "pairing refused by the sender"
                    attempt++
                }

                else -> return "unexpected reply 0x${reply.messageType.toString(16)}"
            }
        }
        return "pairing refused"
    }

    /** What the user typed; a class of its own because null is a valid answer ("give up"). */
    private class Answer(val value: String?)

    /** Ends a session the sender refused while the prompt was open; the message is the reason. */
    private class Refusal(message: String) : Exception(message)

    /**
     * Asks the user for the code while pinging the phone now and then. That keeps the session
     * alive on both sides for as long as the prompt is really open, and when the phone is
     * stopped or goes out of range the prompt is taken down instead of left hanging.
     */
    private suspend fun askForPin(attempt: Int): String? = coroutineScope {
        val answer = async { requestPin(attempt) }
        try {
            awaitAnswer(answer)
        } finally {
            // The session is over either way: make sure the prompt is taken down with it.
            answer.cancel()
        }
    }

    /** Waits for [answer], pinging the phone whenever it is not ready yet. */
    private suspend fun awaitAnswer(answer: Deferred<String?>): String? {
        while (true) {
            val typed = withTimeoutOrNull(pinKeepaliveMs) { Answer(answer.await()) }
            if (typed != null) return typed.value
            writeRaw(sealNow(MsgType.PING, Ping(System.nanoTime()).encode()))
            val reply = readEncrypted()
            if (reply.messageType == MsgType.REJECT) {
                // A refusal that was still on its way when the prompt went up.
                refused = true
                throw Refusal("pairing refused by the sender")
            }
            if (reply.messageType != MsgType.PONG) throw ProtocolException("unexpected reply 0x${reply.messageType.toString(16)}")
        }
    }

    private fun adopt(id: String, name: String) {
        senderId = id
        senderName = name
        paired = true
    }

    private fun serve() {
        while (true) {
            val frame = readEncrypted()
            framesReceived++
            val body = ByteReader(frame.payload)
            when (frame.messageType) {
                MsgType.FIX -> listener.onFix(Fix.decode(body))
                MsgType.STATUS -> listener.onStatus(Status.decode(body))
                MsgType.NMEA -> listener.onNmea(Nmea.decode(body).sentence)
                MsgType.SATS -> listener.onSats(Sats.decode(body))
                MsgType.PING -> sendEncrypted(MsgType.PONG, Pong(Ping.decode(body).nonce).encode())
                MsgType.PONG -> {
                    val sentAtNs = Ping.decode(body).nonce
                    rttMs = ((System.nanoTime() - sentAtNs) / 1_000_000L).coerceAtLeast(0)
                }

                MsgType.BYE -> {
                    peerByeReason = Bye.decode(body).reason
                    log("${link.description}: sender signed off ($peerByeReason)")
                    // Acknowledge so that the sender ends cleanly as well instead of on a reset.
                    sendEncrypted(MsgType.BYE, Bye("").encode())
                    return
                }

                else -> throw ProtocolException("unexpected frame type 0x${frame.messageType.toString(16)}")
            }
        }
    }

    /**
     * Measures the round-trip time from the tablet to the phone. False while the handshake is
     * still running: the phone would then count the ping as a protocol violation.
     */
    fun ping(): Boolean = sendEncrypted(MsgType.PING, Ping(System.nanoTime()).encode())

    companion object {
        const val MAX_PIN_ATTEMPTS = 5
        const val PIN_KEEPALIVE_MS = 5_000L

        /** The phone answers an outright refusal immediately; this only covers its travel time. */
        private const val EARLY_REJECT_WAIT_MS = 400L
    }
}

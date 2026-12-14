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
import kotlinx.coroutines.withContext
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
    /** Asks the user for the pairing code; `attempt` counts previous wrong entries. Null gives up. */
    private val requestPin: suspend (attempt: Int) -> String?,
    private val listener: Listener,
    log: (String) -> Unit = {},
    idleTimeoutMs: Long = WireSession.IDLE_TIMEOUT_MS,
) : WireSession(scope, link, log, idleTimeoutMs) {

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
    var established: Boolean = false
        private set

    @Volatile
    var rttMs: Long = -1
        private set

    @Volatile
    var framesReceived: Long = 0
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

        var attempt = 0
        while (attempt < MAX_PIN_ATTEMPTS) {
            watchdogPaused = true
            val pin = try {
                requestPin(attempt)
            } finally {
                watchdogPaused = false
            }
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
                    val reject = Reject.decode(ByteReader(reply.payload))
                    if (reject.reason == RejectReason.TOO_MANY_ATTEMPTS) return "too many wrong PIN attempts"
                    attempt++
                }

                else -> return "unexpected reply 0x${reply.messageType.toString(16)}"
            }
        }
        return "pairing refused"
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

    /** Measures the round-trip time from the tablet to the phone. */
    fun ping() {
        sendEncrypted(MsgType.PING, Ping(System.nanoTime()).encode())
    }

    companion object {
        const val MAX_PIN_ATTEMPTS = 5
    }
}

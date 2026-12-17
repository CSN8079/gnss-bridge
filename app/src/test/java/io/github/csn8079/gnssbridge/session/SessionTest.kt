package io.github.csn8079.gnssbridge.session

import io.github.csn8079.gnssbridge.proto.ByteReader
import io.github.csn8079.gnssbridge.proto.Challenge
import io.github.csn8079.gnssbridge.proto.Crypto
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.FrameCodec
import io.github.csn8079.gnssbridge.proto.FrameReader
import io.github.csn8079.gnssbridge.proto.Handshake
import io.github.csn8079.gnssbridge.proto.Hello
import io.github.csn8079.gnssbridge.proto.MsgType
import io.github.csn8079.gnssbridge.proto.SatInfo
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.SecureChannel
import io.github.csn8079.gnssbridge.proto.Source
import io.github.csn8079.gnssbridge.proto.Status
import io.github.csn8079.gnssbridge.proto.Welcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** End-to-end session tests over real loopback TCP sockets. Nothing Android-specific is involved. */
class SessionTest {
    private lateinit var scope: CoroutineScope
    private val loops = ArrayList<Loopback>()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        loops.forEach { it.close() }
        scope.cancel()
    }

    private class Loopback : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())

        /** Blocks until a receiver connects, then hands out the sender's end of the socket. */
        fun acceptLink(uplinkDelayMs: Long = 0L): Link {
            val socket = server.accept()
            socket.tcpNoDelay = true
            val link = TcpLink(socket, "sender end")
            return if (uplinkDelayMs > 0) SlowUplink(link, uplinkDelayMs) else link
        }

        fun connectLink(): TcpLink {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 5_000)
            return TcpLink(socket, "receiver end")
        }

        override fun close() {
            server.close()
        }
    }

    private class RecordingListener : ReceiverSession.Listener {
        val up = CompletableDeferred<Unit>()
        val down = CompletableDeferred<String?>()
        val fixes = CopyOnWriteArrayList<Fix>()
        val statuses = CopyOnWriteArrayList<Status>()
        val nmea = CopyOnWriteArrayList<String>()
        val satSnapshots = CopyOnWriteArrayList<Sats>()

        override fun onEstablished(session: ReceiverSession) {
            up.complete(Unit)
        }

        override fun onFix(fix: Fix) {
            fixes += fix
        }

        override fun onStatus(status: Status) {
            statuses += status
        }

        override fun onNmea(sentence: String) {
            nmea += sentence
        }

        override fun onSats(sats: Sats) {
            satSnapshots += sats
        }

        override fun onClosed(session: ReceiverSession, reason: String?) {
            down.complete(reason)
        }
    }

    private class ReceiverHandle(val session: ReceiverSession, val listener: RecordingListener, val job: Deferred<Unit>)

    /** One sender identity and one receiver identity talking over a single loopback listener. */
    private inner class Harness(val pin: String = PIN, val throttle: PinThrottle? = null, val senderId: String = SENDER_ID) {
        val senderTokens = InMemoryTokenStore()
        val receiverTokens = InMemoryTokenStore()
        val senderSessions = CopyOnWriteArrayList<SenderSession>()
        val senderClosures = ChannelBox<String?>()
        val senderLog = CopyOnWriteArrayList<String>()

        fun startSender(
            idleTimeoutMs: Long = WireSession.IDLE_TIMEOUT_MS,
            streamIdleTimeoutMs: Long = WireSession.STREAM_IDLE_TIMEOUT_MS,
        ): Deferred<Unit> = scope.async(Dispatchers.IO) {
            val link = loops.last().acceptLink()
            SenderSession(scope, link, senderId, SENDER_NAME, { pin }, senderTokens, { event ->
                when (event) {
                    is SenderSession.Event.Established -> senderSessions += event.session
                    is SenderSession.Event.Closed -> senderClosures.add(event.reason)
                }
            }, { senderLog += it }, idleTimeoutMs, throttle, streamIdleTimeoutMs).run()
        }

        fun startReceiver(
            requestPin: suspend (attempt: Int) -> String?,
            expectedSenderId: String? = null,
            idleTimeoutMs: Long = WireSession.IDLE_TIMEOUT_MS,
            pinKeepaliveMs: Long = ReceiverSession.PIN_KEEPALIVE_MS,
            scannedSenderId: String? = null,
            streamIdleTimeoutMs: Long = WireSession.STREAM_IDLE_TIMEOUT_MS,
        ): ReceiverHandle {
            val listener = RecordingListener()
            val session = ReceiverSession(
                scope, loops.last().connectLink(), RECEIVER_ID, RECEIVER_NAME, receiverTokens,
                expectedSenderId, scannedSenderId, requestPin, listener, {}, idleTimeoutMs, pinKeepaliveMs,
                streamIdleTimeoutMs,
            )
            val job = scope.async(Dispatchers.IO) { session.run() }
            return ReceiverHandle(session, listener, job)
        }
    }

    /** A link whose writes reach the peer only after [delayMs], like a slow radio link. */
    private class SlowUplink(private val inner: Link, private val delayMs: Long) : Link by inner {
        override val outputStream: OutputStream
            get() {
                val buffered = java.io.ByteArrayOutputStream()
                return object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        buffered.write(b, off, len)
                    }

                    override fun flush() {
                        if (buffered.size() == 0) return
                        Thread.sleep(delayMs)
                        inner.outputStream.write(buffered.toByteArray())
                        inner.outputStream.flush()
                        buffered.reset()
                    }
                }
            }
    }

    /** A thread-safe, multi-shot promise: every closure reason can be observed. */
    private class ChannelBox<T> {
        private val values = CopyOnWriteArrayList<T>()
        private val waiters = CopyOnWriteArrayList<CompletableDeferred<T>>()

        val size: Int get() = values.size

        fun add(value: T) {
            values += value
            waiters.forEach { it.complete(value) }
        }

        fun get(index: Int): T? = values.getOrNull(index)

        suspend fun awaitIndex(index: Int): T {
            while (true) {
                // A null value is a legitimate closure reason, so test the index, not the value.
                if (index < values.size) return values[index]
                val waiter = CompletableDeferred<T>()
                waiters += waiter
                try {
                    waiter.await()
                } finally {
                    waiters -= waiter
                }
            }
        }
    }

    private suspend fun <T : Any> awaitUntil(timeoutMs: Long = 10_000, condition: () -> T?): T = withTimeout(timeoutMs) {
        var value = condition()
        while (value == null) {
            delay(20)
            value = condition()
        }
        value
    }

    @Test
    fun pairsWithThePinThenStreamsFixes() {
        runBlocking {
            loops += Loopback()
            val h = Harness()
            val senderJob = h.startSender()
            val attempts = AtomicInteger()
            val receiver = h.startReceiver(requestPin = { attempt ->
                attempts.incrementAndGet()
                if (attempt == 0) "000000" else PIN // the first answer is deliberately wrong
            })

            withTimeout(TIMEOUT) { receiver.listener.up.await() }
            assertTrue(receiver.session.established)
            assertTrue(receiver.session.paired)
            assertEquals(SENDER_NAME, receiver.session.senderName)
            assertEquals(2, attempts.get())

            val sender = awaitUntil { h.senderSessions.firstOrNull() }
            assertTrue(sender.established)
            assertTrue(sender.paired)
            assertEquals(RECEIVER_ID, sender.peerId)
            assertEquals(RECEIVER_NAME, sender.peerName)
            assertNotNull(h.senderTokens.receiverToken(RECEIVER_ID))
            assertNotNull(h.receiverTokens.senderToken(SENDER_ID))
            assertTrue(h.senderLog.any { it.contains("wrong PIN") && it.contains("attempt 1") })

            val fix = sampleFix(7)
            assertTrue(sender.sendFix(fix))
            assertEquals(fix, awaitUntil { receiver.listener.fixes.firstOrNull() })

            val status = Status(50, charging = true, satellitesVisible = 20, satellitesUsed = 9, timeToFirstFixMs = 1_000, uptimeMs = 5, locationEnabled = true, fixRateHundredths = 100)
            assertTrue(sender.sendStatus(status))
            assertEquals(status, awaitUntil { receiver.listener.statuses.firstOrNull() })

            assertTrue(sender.sendNmea(NMEA))
            assertEquals(NMEA, awaitUntil { receiver.listener.nmea.firstOrNull() })

            val sats = Sats(listOf(SatInfo(3, 1, 38.5f, 60f, 120f, usedInFix = true, hasEphemeris = true, hasAlmanac = false)))
            assertTrue(sender.sendSats(sats))
            assertEquals(sats, awaitUntil { receiver.listener.satSnapshots.firstOrNull() })

            sender.ping()
            receiver.session.ping()
            awaitUntil { sender.rttMs.takeIf { it >= 0 } }
            awaitUntil { receiver.session.rttMs.takeIf { it >= 0 } }

            sender.bye("done")
            // The receiver sees the sign-off, acknowledges it, and both sides end without an error.
            assertNull(withTimeout(TIMEOUT) { receiver.listener.down.await() })
            assertEquals("done", receiver.session.peerByeReason)
            assertNull(withTimeout(TIMEOUT) { h.senderClosures.awaitIndex(0) })
            withTimeout(TIMEOUT) { senderJob.await(); receiver.job.await() }
            assertFalse(sender.isOpen)
            assertFalse(receiver.session.isOpen)
            assertTrue(receiver.listener.down.isCompleted)
        }
    }

    @Test
    fun reconnectsWithoutAPinOncePaired() {
        runBlocking {
            loops += Loopback()
            val h = Harness()

            val first = h.startReceiver(requestPin = { PIN })
            val firstSender = h.startSender()
            withTimeout(TIMEOUT) { first.listener.up.await() }
            first.session.signOff("again later")
            withTimeout(TIMEOUT) { first.listener.down.await(); firstSender.await() }

            // The token is offered and accepted; being asked for a PIN would fail the test.
            val second = h.startReceiver(requestPin = { error("paired receiver must not be asked for a PIN") }, expectedSenderId = SENDER_ID)
            val secondSender = h.startSender()
            withTimeout(TIMEOUT) { second.listener.up.await() }
            assertTrue(second.session.paired)
            assertEquals(1, h.receiverTokens.senders().size)
            second.session.signOff("bye")
            withTimeout(TIMEOUT) { second.listener.down.await(); secondSender.await() }

            // Forgetting the receiver on the phone forces a fresh PIN pairing, which re-issues a matching token.
            h.senderTokens.removeReceiver(RECEIVER_ID)
            val prompts = AtomicInteger()
            val third = h.startReceiver(requestPin = { prompts.incrementAndGet(); PIN }, expectedSenderId = SENDER_ID)
            val thirdSender = h.startSender()
            withTimeout(TIMEOUT) { third.listener.up.await() }
            assertEquals(1, prompts.get())
            assertArrayEquals(h.receiverTokens.senderToken(SENDER_ID), h.senderTokens.receiverToken(RECEIVER_ID))
            third.session.close()
            withTimeout(TIMEOUT) { third.listener.down.await(); thirdSender.await() }
        }
    }

    @Test
    fun wrongPinFiveTimesLocksTheSessionOut() {
        runBlocking {
            loops += Loopback()
            val h = Harness()
            val senderJob = h.startSender()
            val receiver = h.startReceiver(requestPin = { "999999" })

            val reason = withTimeout(TIMEOUT) { receiver.listener.down.await() }
            assertTrue(reason, reason == "too many wrong PIN attempts" || reason == "pairing refused")
            assertEquals("too many wrong PIN attempts", withTimeout(TIMEOUT) { h.senderClosures.awaitIndex(0) })
            withTimeout(TIMEOUT) { senderJob.await() }
            assertTrue(h.senderTokens.receivers().isEmpty())
            assertTrue(h.receiverTokens.senders().isEmpty())
        }
    }

    @Test
    fun wrongCodesAcrossConnectionsPauseNewPairingsButNotPairedReceivers() {
        runBlocking {
            loops += Loopback()
            val h = Harness(throttle = PinThrottle(clock = { 0L }, failuresBeforePause = 8))

            // A receiver pairs while the coast is clear.
            val paired = h.startReceiver(requestPin = { PIN })
            val pairedSender = h.startSender()
            withTimeout(TIMEOUT) { paired.listener.up.await() }
            paired.session.signOff("bye")
            withTimeout(TIMEOUT) { paired.listener.down.await(); pairedSender.await() }

            // Someone else burns five codes in one session and five more in the next.
            repeat(2) {
                val guesser = h.startReceiver(requestPin = { "999999" })
                val guesserSender = h.startSender()
                val reason = withTimeout(TIMEOUT) { guesser.listener.down.await() }
                assertTrue(reason, reason == "too many wrong PIN attempts" || reason == "pairing refused")
                withTimeout(TIMEOUT) { guesserSender.await() }
            }

            // From now on a newcomer is turned away without being asked for a code...
            val newcomer = h.startReceiver(requestPin = { error("pairing is paused, so the PIN must not be requested") })
            val newcomerSender = h.startSender()
            assertEquals("pairing refused by the sender", withTimeout(TIMEOUT) { newcomer.listener.down.await() })
            assertTrue(newcomer.session.refused)
            withTimeout(TIMEOUT) { newcomerSender.await() }
            assertEquals(listOf(RECEIVER_ID), h.senderTokens.receivers().map { it.id })

            // ...while the receiver that paired earlier is not affected.
            val again = h.startReceiver(requestPin = { error("paired receiver must not be asked for a PIN") }, expectedSenderId = SENDER_ID)
            val againSender = h.startSender()
            withTimeout(TIMEOUT) { again.listener.up.await() }
            again.session.close()
            withTimeout(TIMEOUT) { again.listener.down.await(); againSender.await() }
        }
    }

    @Test
    fun thePromptKeepsTheLinkAliveForAsLongAsTheUserNeeds() {
        runBlocking {
            loops += Loopback()
            val h = Harness()

            // Both watchdogs drop a silent peer after 1.2 s; the "user" needs much longer than that.
            val senderJob = h.startSender(idleTimeoutMs = SHORT_IDLE_MS)
            val receiver = h.startReceiver(requestPin = {
                delay(SHORT_IDLE_MS + 1_500)
                PIN
            }, idleTimeoutMs = SHORT_IDLE_MS, pinKeepaliveMs = 200)

            withTimeout(TIMEOUT) { receiver.listener.up.await() }
            assertTrue(receiver.session.paired)
            val sender = awaitUntil { h.senderSessions.firstOrNull() }
            assertTrue(sender.established)
            withTimeout(TIMEOUT) { h.senderClosures.awaitIndex(0); receiver.listener.down.await(); senderJob.await() }
        }
    }

    @Test
    fun aPhoneThatGoesAwayTakesThePromptDown() {
        runBlocking {
            loops += Loopback()
            val h = Harness()
            val senderBox = CompletableDeferred<SenderSession>()
            val senderJob = scope.async(Dispatchers.IO) {
                val session = SenderSession(scope, loops.last().acceptLink(), SENDER_ID, SENDER_NAME, { PIN }, h.senderTokens, {}, { h.senderLog += it })
                senderBox.complete(session)
                session.run()
            }
            var prompted = CompletableDeferred<Unit>()
            var promptTakenDown = false
            // A user who never answers, as if the tablet were left on the table.
            val receiver = h.startReceiver(requestPin = {
                prompted.complete(Unit)
                try {
                    delay(60_000)
                } finally {
                    promptTakenDown = true
                }
                PIN
            }, pinKeepaliveMs = 200)

            withTimeout(TIMEOUT) { prompted.await() }
            senderBox.await().close() // the phone is stopped, goes out of range or runs out of battery
            val reason = withTimeout(TIMEOUT) { receiver.listener.down.await() }
            assertNotNull(reason)
            assertTrue("the prompt was left hanging", promptTakenDown)
            withTimeout(TIMEOUT) { receiver.job.await(); senderJob.await() }
        }
    }

    /**
     * The receiver's ticker measures the round trip once a second, pairing or not. While the
     * prompt is up nothing may be queued: the frames would take numbers ahead of the pairing
     * reply, which the phone, accepting numbers strictly in order, would then refuse.
     */
    @Test
    fun nothingIsSentWhileThePairingPromptIsOpen() {
        runBlocking {
            loops += Loopback()
            val h = Harness()
            val senderJob = h.startSender()
            lateinit var session: ReceiverSession
            val receiver = h.startReceiver(requestPin = {
                repeat(3) {
                    delay(100)
                    assertFalse("a session still pairing must not queue frames", session.ping())
                }
                PIN
            })
            session = receiver.session

            withTimeout(TIMEOUT) { receiver.listener.up.await() }
            assertTrue(receiver.session.established)
            assertTrue(receiver.session.paired)
            val sender = awaitUntil { h.senderSessions.firstOrNull() }
            assertTrue(sender.established)
            assertNotNull(h.receiverTokens.senderToken(SENDER_ID))

            // Measuring the round trip is what the ping is for, once the session can carry it.
            assertTrue(receiver.session.ping())
            awaitUntil { receiver.session.rttMs.takeIf { it >= 0 } }
            receiver.session.signOff("done")
            withTimeout(TIMEOUT) { receiver.listener.down.await(); senderJob.await() }
        }
    }

    @Test
    fun anAbandonedPromptDoesNotTieUpTheSender() {
        runBlocking {
            loops += Loopback()
            val h = Harness()
            val senderJob = h.startSender(idleTimeoutMs = SHORT_IDLE_MS)
            // Opens a pairing but never answers and never pings either.
            val receiver = h.startReceiver(requestPin = {
                delay(60_000)
                PIN
            }, pinKeepaliveMs = 60_000)

            withTimeout(SHORT_IDLE_MS + 5_000) { senderJob.await() }
            assertTrue(h.senderLog.any { it.contains("peer silent for ${WireSession.describe(SHORT_IDLE_MS)}") })
            assertTrue(h.senderTokens.receivers().isEmpty())
            receiver.job.cancel()
        }
    }

    @Test
    fun aScannedCodeIsNotTypedIntoADifferentDevice() {
        runBlocking {
            loops += Loopback()
            // The code was scanned from one phone, but another sender (say a neighbour's) is what answers.
            val h = Harness(senderId = "someone-elses-phone")
            val senderJob = h.startSender()
            val receiver = h.startReceiver(
                requestPin = { error("the code must not be asked for when another device answers") },
                scannedSenderId = SENDER_ID,
            )

            assertEquals("not the phone the code was scanned from", withTimeout(TIMEOUT) { receiver.listener.down.await() })
            withTimeout(TIMEOUT) { senderJob.await() }
            assertTrue(h.senderTokens.receivers().isEmpty())
            assertTrue(h.receiverTokens.senders().isEmpty())
        }
    }

    @Test
    fun aRefusalThatArrivesLateStillTakesThePromptDown() {
        runBlocking {
            loops += Loopback()
            // Pairings are paused on the phone, and its refusal needs longer to arrive than the
            // receiver waits before asking for a code.
            val throttle = PinThrottle(clock = { 0L }, failuresBeforePause = 1).apply { wrongCode() }
            val senderJob = scope.async(Dispatchers.IO) {
                val link = loops.last().acceptLink(uplinkDelayMs = 800)
                SenderSession(scope, link, SENDER_ID, SENDER_NAME, { PIN }, InMemoryTokenStore(), {}, throttle = throttle).run()
            }
            var promptTakenDown = false
            val listener = RecordingListener()
            val receiver = ReceiverSession(
                scope, loops.last().connectLink(), RECEIVER_ID, RECEIVER_NAME, InMemoryTokenStore(), null, null,
                requestPin = {
                    try {
                        delay(60_000)
                    } finally {
                        promptTakenDown = true
                    }
                    PIN
                },
                listener = listener,
                pinKeepaliveMs = 200,
            )
            val receiverJob = scope.async(Dispatchers.IO) { receiver.run() }

            assertEquals("pairing refused by the sender", withTimeout(TIMEOUT) { listener.down.await() })
            assertTrue(receiver.refused)
            assertTrue("the prompt was left hanging", promptTakenDown)
            withTimeout(TIMEOUT) { receiverJob.await(); senderJob.await() }
        }
    }

    @Test
    fun refusesAnImpostorThatCannotProveTheSendersIdentity() {
        runBlocking {
            loops += Loopback()
            val receiverTokens = InMemoryTokenStore().apply { putSender(SENDER_ID, Crypto.randomToken(), SENDER_NAME) }
            val listener = RecordingListener()
            val session = ReceiverSession(
                scope, loops.last().connectLink(), RECEIVER_ID, RECEIVER_NAME, receiverTokens, SENDER_ID,
                requestPin = { error("an impostor must never be asked for the PIN") }, listener = listener,
            )
            val job = scope.async(Dispatchers.IO) { session.run() }

            // The impostor answers with its own challenge, claims to be paired and derives the
            // traffic keys from the token proof it has just read in clear text.
            val peer = loops.last().acceptLink()
            val hello = Hello.decode(ByteReader(FrameReader(peer.inputStream).read().payload))
            assertNotNull(hello.tokenProof)
            val eph = Crypto.newEphemeralKeyPair()
            val nonce = Crypto.randomNonce()
            val challenge = Challenge(eph.public.encoded, nonce, SENDER_ID, SENDER_NAME, paired = true)
            FrameCodec.write(peer.outputStream, MsgType.CHALLENGE, challenge.encode())
            val shared = Crypto.ecdh(eph.private, hello.ephPub)
            val transcript = Handshake.transcriptHash(hello.core, challenge.ephPub, nonce)
            val channel = SecureChannel(
                sendKey = Handshake.senderToClient(shared, hello.tokenProof, transcript),
                recvKey = Handshake.clientToSender(shared, hello.tokenProof, transcript),
            )
            // Traffic keys are no help without the token itself: the proof does not verify.
            val forged = Welcome(SENDER_ID, SENDER_NAME, newToken = null, senderProof = Handshake.senderProof(Crypto.randomToken(), transcript))
            val sealed = channel.seal(MsgType.WELCOME, forged.encode())
            peer.outputStream.write(FrameCodec.encode(sealed.type, sealed.payload))
            peer.outputStream.flush()

            assertEquals("sender identity not confirmed", withTimeout(TIMEOUT) { listener.down.await() })
            withTimeout(TIMEOUT) { job.await() }
            peer.close()
        }
    }

    /** Both sides already hold each other's token, as after one pairing. */
    private fun prePair(h: Harness) {
        val token = Crypto.randomToken()
        h.senderTokens.putReceiver(RECEIVER_ID, token, RECEIVER_NAME)
        h.receiverTokens.putSender(SENDER_ID, token, SENDER_NAME)
    }

    /**
     * A link can die without the socket noticing: a radio that dozed, a path that quietly went
     * away. On the phone this showed up as a stream that stopped and only came back 20 s later.
     * Once established, a silence is treated as dead after the short stream timeout, while the
     * handshake keeps the long one.
     */
    @Test
    fun anEstablishedStreamIsGivenUpSoonerThanAHalfOpenHandshake() = runBlocking {
        loops += Loopback()
        val h = Harness()
        prePair(h)
        val senderJob = h.startSender(idleTimeoutMs = 30_000, streamIdleTimeoutMs = 400)
        val receiver = h.startReceiver({ null }, expectedSenderId = SENDER_ID, idleTimeoutMs = 30_000, streamIdleTimeoutMs = 400)
        withTimeout(TIMEOUT) { receiver.listener.up.await() }

        // Nobody streams and nobody pings: an established session must not sit on the socket for long.
        val startedAt = System.nanoTime()
        assertNotNull(withTimeout(TIMEOUT) { receiver.listener.down.await() })
        assertNotNull(awaitUntil { h.senderClosures.get(0) })
        val takenMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("stream silence noticed after $takenMs ms", takenMs < 3_000)
        withTimeout(TIMEOUT) { senderJob.await() }
        assertTrue(h.senderLog.any { it.contains("peer silent for 400 ms") })

        // The handshake itself is still given the long grace period, so that a slow peer is not
        // cut off while it is working on the pairing.
        loops += Loopback()
        val quiet = Harness()
        val patient = quiet.startSender(idleTimeoutMs = 30_000, streamIdleTimeoutMs = 400)
        val halfOpen = loops.last().connectLink()
        delay(3_000)
        assertEquals("a handshake is not dropped after 3 s", 0, quiet.senderClosures.size)
        halfOpen.close()
        withTimeout(TIMEOUT) { patient.await() }
    }

    @Test
    fun aLiveStreamIsNotDisturbedByTheShorterTimeout() = runBlocking {
        loops += Loopback()
        val h = Harness()
        prePair(h)
        val senderJob = h.startSender(streamIdleTimeoutMs = 400)
        val receiver = h.startReceiver({ null }, expectedSenderId = SENDER_ID, streamIdleTimeoutMs = 400)
        withTimeout(TIMEOUT) { receiver.listener.up.await() }
        // Both sides speak every 200 ms, as the services do every one to two seconds.
        repeat(15) {
            h.senderSessions.last().sendFix(sampleFix(it.toLong()))
            receiver.session.ping()
            delay(200)
        }
        assertTrue(receiver.session.isOpen)
        assertTrue(h.senderSessions.last().isOpen)
        assertEquals(15, receiver.listener.fixes.size)
        receiver.session.close()
        withTimeout(TIMEOUT) { senderJob.await() }
    }

    @Test
    fun peersThatFallSilentAreDroppedByTheWatchdog() {
        runBlocking {
            loops += Loopback()

            // A receiver whose peer never answers the HELLO.
            val listener = RecordingListener()
            val receiverSession = ReceiverSession(
                scope, loops.last().connectLink(), RECEIVER_ID, RECEIVER_NAME, InMemoryTokenStore(), null, null,
                { null }, listener, {}, idleTimeoutMs = SHORT_IDLE_MS,
            )
            val receiverJob = scope.async(Dispatchers.IO) { receiverSession.run() }
            assertNotNull(withTimeout(TIMEOUT) { listener.down.await() })
            withTimeout(TIMEOUT) { receiverJob.await() }
            assertFalse(receiverSession.isOpen)

            // A sender whose client connects but never sends a HELLO.
            val h = Harness()
            val senderJob = h.startSender(idleTimeoutMs = SHORT_IDLE_MS)
            val silentClient = loops.last().connectLink()
            assertNotNull(awaitUntil { h.senderClosures.get(0) })
            withTimeout(TIMEOUT) { senderJob.await() }
            silentClient.close()
        }
    }

    private fun sampleFix(sequence: Long) = Fix(
        Source.GPS, 39_908_722_0L, 116_397_499_0L, 4.5f, 1_732_000_000_000L, 500_000_000_000L, 80, sequence,
        altitudeM = 43.2f, speedMps = 8.3f, bearingDeg = 90f, verticalAccM = 6f, speedAccMps = 0.3f,
        bearingAccDeg = 10f, satellites = 14,
    )

    private companion object {
        const val TIMEOUT = 10_000L
        const val SHORT_IDLE_MS = 1_200L
        const val PIN = "246810"
        const val NMEA = "\$GPGGA,123519.00,3954.0000,N,11623.0000,E,1,12,1.0,55.5,M,-5.0,M,,*6C"
        const val SENDER_ID = "9f1c2a3e-1111-4a2b-9c3d-000000000001"
        const val RECEIVER_ID = "7b0d9e4f-2222-4b3c-8d2e-000000000002"
        const val SENDER_NAME = "小米17 Max"
        const val RECEIVER_NAME = "小米平板 8 Pro"
    }
}

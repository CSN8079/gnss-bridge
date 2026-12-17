package io.github.csn8079.gnssbridge.session

import io.github.csn8079.gnssbridge.proto.Frame
import io.github.csn8079.gnssbridge.proto.FrameCodec
import io.github.csn8079.gnssbridge.proto.FrameReader
import io.github.csn8079.gnssbridge.proto.ProtocolException
import io.github.csn8079.gnssbridge.proto.SecureChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plumbing shared by the sender-side and receiver-side halves of a session over one [Link]:
 * a framed reader, a queue-backed writer and an idle watchdog.
 *
 * Writes go through a bounded queue so that a slow peer never blocks the location thread;
 * when the queue overflows the oldest frame is dropped, which for a live position stream is
 * exactly the right frame to lose. The queue only opens once the handshake is over, see
 * [sendEncrypted]; handshake frames are written at once instead.
 */
abstract class WireSession(
    protected val scope: CoroutineScope,
    protected val link: Link,
    protected val log: (String) -> Unit,
    /** Silence longer than this ends the session. */
    idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    /**
     * Silence that ends an *established* session. Shorter than [idleTimeoutMs], which mainly
     * covers the handshake and the pairing prompt: once the stream runs both sides speak at
     * least every couple of seconds, so a longer silence means the link is dead even though the
     * socket is not (a radio that dozed, a network path that quietly went away), and the sooner
     * the session is dropped the sooner the receiver reconnects.
     */
    private val streamIdleTimeoutMs: Long = STREAM_IDLE_TIMEOUT_MS,
) {
    /**
     * True once the handshake succeeded. Until then the peer is in the middle of a strict
     * exchange of frames and anything else sent to it would be taken for a violation.
     */
    @Volatile
    var established: Boolean = false
        protected set

    protected val reader: FrameReader = FrameReader(link.inputStream)
    protected var channel: SecureChannel? = null

    private val output = BufferedOutputStream(link.outputStream, 16 * 1024)
    private val outbox = Channel<ByteArray>(capacity = OUTBOX_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val writeLock = Any()
    private val sendLock = Any()
    private val pendingWrites = AtomicInteger()
    private var writerJob: Job? = null

    @Volatile
    private var closed = false

    @Volatile
    private var lastActivityMs = nowMs()

    /** How long the peer may stay silent before the watchdog drops the session. */
    @Volatile
    var idleTimeoutMs: Long = idleTimeoutMs

    val isOpen: Boolean get() = !closed

    /** Monotonic clock shared by the watchdog and RTT bookkeeping, in milliseconds. */
    protected fun nowMs(): Long = System.nanoTime() / 1_000_000

    protected fun touch() {
        lastActivityMs = nowMs()
    }

    protected fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
    }

    protected fun startWriter() {
        writerJob = scope.launch(Dispatchers.IO) {
            for (bytes in outbox) {
                try {
                    writeRaw(bytes)
                    pendingWrites.decrementAndGet()
                } catch (e: IOException) {
                    log("${link.description}: write failed ($e)")
                    close()
                    break
                }
            }
        }
    }

    /**
     * Seals and queues a frame under one lock so that GCM counters follow transmission order.
     *
     * Frames are numbered as they are sealed, and the peer accepts them in exactly that order.
     * A frame queued during the handshake would therefore be sent only after the handshake
     * frames written at once, which carry later numbers: the peer would fail to authenticate
     * those and drop the session. So nothing is queued before [established].
     */
    protected fun sendEncrypted(type: Int, payload: ByteArray): Boolean {
        val secure = channel ?: return false
        if (closed || !established) return false
        synchronized(sendLock) {
            val sealed = secure.seal(type, payload)
            val queued = outbox.trySend(FrameCodec.encode(sealed.type, sealed.payload)).isSuccess
            if (queued) pendingWrites.incrementAndGet()
            return queued
        }
    }

    /** Reads the next frame and authenticates it. Everything after the handshake is sealed. */
    protected fun readEncrypted(): Frame {
        val frame = reader.read()
        touch()
        val secure = channel ?: throw ProtocolException("frame received before keys were negotiated")
        return secure.open(frame)
    }

    /**
     * Waits up to [timeoutMs] for the peer to put something on the wire, without consuming it.
     * Returns false when nothing arrived in time.
     */
    protected fun awaitInput(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (link.bytesAvailable() == 0) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(10)
        }
        return true
    }

    /** Seals a handshake frame for immediate writing. */
    protected fun sealNow(type: Int, payload: ByteArray): ByteArray {
        val sealed = checkNotNull(channel) { "keys not negotiated yet" }.seal(type, payload)
        return FrameCodec.encode(sealed.type, sealed.payload)
    }

    /**
     * Tears the link down. Queued frames still get a brief chance to reach the peer, so that a
     * BYE acknowledgement is not lost to a race with the socket close.
     */
    fun close() {
        if (closed) return
        closed = true
        val deadline = System.nanoTime() + DRAIN_TIMEOUT_MS * 1_000_000
        while (pendingWrites.get() > 0 && writerJob?.isActive == true && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        writerJob?.cancel()
        runCatching { link.close() }.onFailure { log("${link.description}: close failed ($it)") }
    }

    /** The silence that ends the session right now; see [streamIdleTimeoutMs]. */
    private fun idleTimeout(): Long = if (established) minOf(idleTimeoutMs, streamIdleTimeoutMs) else idleTimeoutMs

    protected fun launchWatchdog(): Job = scope.launch {
        while (isActive) {
            delay(WATCHDOG_PERIOD_MS)
            if (closed) break
            if (nowMs() - lastActivityMs > idleTimeout()) {
                log("${link.description}: peer silent for ${describe(idleTimeout())}")
                close()
                break
            }
        }
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 20_000L

        /**
         * Silence that ends an established session. Both sides speak at least every 2 s while a
         * stream runs (the sender's status and ping, the receiver's ping), so this is four
         * missed turns; a radio waking from power save costs well under that.
         */
        const val STREAM_IDLE_TIMEOUT_MS = 8_000L
        const val OUTBOX_CAPACITY = 512
        private const val WATCHDOG_PERIOD_MS = 1_000L
        private const val DRAIN_TIMEOUT_MS = 300L

        fun describe(ms: Long): String = if (ms % 1_000 == 0L) "${ms / 1_000} s" else "$ms ms"
    }
}

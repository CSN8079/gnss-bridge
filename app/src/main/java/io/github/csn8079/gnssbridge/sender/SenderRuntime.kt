package io.github.csn8079.gnssbridge.sender

import android.content.Context
import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import io.github.csn8079.gnssbridge.data.FixView
import io.github.csn8079.gnssbridge.data.HostPort
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.session.TokenStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One connected receiver as shown on the sender screen. */
data class SenderPeer(
    val id: String,
    val name: String,
    val transport: String,
    val link: String,
    val paired: Boolean,
    val rttMs: Long,
    val framesSent: Long,
    val lastFixAgeMs: Long,
)

/** Immutable snapshot of the sender (phone) role. */
data class SenderState(
    val running: Boolean = false,
    /** Started from the background without access to location; streaming begins once the app is opened. */
    val paused: Boolean = false,
    /** Fatal problem that stopped the sender, or a non-fatal one such as a busy port. */
    val error: String? = null,
    val locationEnabled: Boolean = true,
    val tcpPort: Int = Prefs.DEFAULT_PORT,
    val tcpListening: Boolean = false,
    val udpDiscovery: Boolean = false,
    val bluetoothListening: Boolean = false,
    val bluetoothError: String? = null,
    /** "ip:port" entries other devices can use to reach this phone. */
    val addresses: List<String> = emptyList(),
    val pin: String = "",
    val senderId: String = "",
    val lastFix: FixView? = null,
    /** Elapsed-realtime clock time at which the last fix arrived. */
    val lastFixAtMs: Long = 0,
    val satellitesVisible: Int = 0,
    val satellitesUsed: Int = 0,
    val ttffMs: Long = 0,
    val gnssActive: Boolean = false,
    val fixRateHz: Float = 0f,
    val fixesTotal: Long = 0,
    val peers: List<SenderPeer> = emptyList(),
    /** Elapsed-realtime clock time at which the sender was started. */
    val startedAtMs: Long = 0,
    val pairedDevices: List<TokenStore.Peer> = emptyList(),
    val nmeaTail: List<String> = emptyList(),
    /** Time until new receivers may pair again after too many wrong pairing codes; 0 when they may now. */
    val pairingPausedForMs: Long = 0,
) {
    /** Age of the last fix in milliseconds, or -1 when none has arrived yet. */
    fun fixAgeMs(nowMs: Long): Long = if (lastFixAtMs == 0L) -1L else (nowMs - lastFixAtMs).coerceAtLeast(0)

    /** Address the QR code points at: the first one, which prefers the hotspot interface. */
    val primaryTarget: HostPort?
        get() = addresses.firstOrNull()?.let { HostPort.parse(it) }
}

/** Bridge between [SenderService] and the UI. The service is the only writer. */
object SenderRuntime {
    private val _state = MutableStateFlow(SenderState())
    val state: StateFlow<SenderState> = _state.asStateFlow()

    @Volatile
    private var service: SenderService? = null

    fun attach(senderService: SenderService) {
        service = senderService
    }

    fun detach(senderService: SenderService) {
        if (service === senderService) service = null
    }

    fun update(transform: (SenderState) -> SenderState) = _state.update(transform)

    @VisibleForTesting
    internal fun reset() {
        _state.value = SenderState()
        service = null
    }

    fun start(context: Context) {
        ContextCompat.startForegroundService(context, Intent(context, SenderService::class.java).setAction(Actions.START))
    }

    /** Safe to call whether or not the service is alive: an idle service just stops itself again. */
    fun stop(context: Context) {
        context.startService(Intent(context, SenderService::class.java).setAction(Actions.STOP))
    }

    /**
     * Lets a sender that was started in the background begin streaming, which Android only allows
     * once the app is visible. Called whenever the app comes to the foreground.
     */
    fun resumeIfNeeded(context: Context) {
        if (service != null && _state.value.paused) start(context)
    }

    /** Re-applies settings after they were edited or the app came back to the foreground. No-op while stopped. */
    fun refresh(context: Context) {
        if (service != null) context.startService(Intent(context, SenderService::class.java).setAction(Actions.REFRESH))
    }

    /** Changes the pairing code; devices paired already keep working. Works whether or not the sender runs. */
    fun rotatePin(context: Context) {
        val running = service
        if (running != null) {
            running.rotatePin()
        } else {
            update { it.copy(pin = PrefsPairingStore(context.applicationContext).rotatePin()) }
        }
    }

    /** Removes a tablet's token so that it has to enter the pairing code again; works whether or not the sender runs. */
    fun forgetReceiver(context: Context, peerId: String) {
        val running = service
        if (running != null) {
            running.forgetReceiver(peerId)
            return
        }
        val store = PrefsPairingStore(context.applicationContext)
        store.removeReceiver(peerId)
        update { it.copy(pairedDevices = store.receivers()) }
    }

    /** Shows the tablets paired earlier; the list would stay empty until the sender runs. */
    fun reloadPairing(context: Context) {
        val store = PrefsPairingStore(context.applicationContext)
        update { it.copy(pairedDevices = store.receivers(), pin = store.pin) }
    }

    fun disconnectPeer(peerId: String) {
        service?.disconnectPeer(peerId)
    }

    /** QR code payload for the current address and pairing code, or null when no address is known yet. */
    fun pairingUri(): String? {
        val target = _state.value.primaryTarget ?: return null
        return PairingUri.encode(_state.value.senderId, target, _state.value.pin)
    }
}

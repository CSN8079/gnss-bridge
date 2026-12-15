package io.github.csn8079.gnssbridge.receiver

import android.content.Context
import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.FixView
import io.github.csn8079.gnssbridge.data.HostPort
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.proto.SatInfo
import io.github.csn8079.gnssbridge.session.TokenStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ReceiverPhase {
    IDLE,
    /** Looking for the phone: probing candidate addresses. */
    CONNECTING,
    /** The phone asks for the pairing code and the user has not typed it yet. */
    NEED_PIN,
    /** The code was sent; waiting for the phone's verdict. */
    PAIRING,
    /** Streaming. */
    CONNECTED,
}

/** Immutable snapshot of the receiver (tablet) role. */
data class ReceiverState(
    val running: Boolean = false,
    val phase: ReceiverPhase = ReceiverPhase.IDLE,
    /** Short progress line while connecting, e.g. which address is being tried. */
    val progress: String? = null,
    val error: String? = null,
    val senderName: String = "",
    val senderId: String = "",
    val transport: String = "",
    val link: String = "",
    val target: String = "",
    val rttMs: Long = -1,
    /** Number of pairing codes the phone has already rejected in the current prompt. */
    val pinAttempt: Int = 0,
    val pinError: Boolean = false,
    /** Fix shown as "current"; the freshest GPS one, or the network one when GPS is silent. */
    val lastFix: FixView? = null,
    /** Elapsed-realtime clock time at which the last fix arrived. */
    val lastFixAtMs: Long = 0,
    /** True when no fix has arrived for longer than the configured threshold. */
    val stale: Boolean = false,
    val injectedFixes: Long = 0,
    val skippedFixes: Long = 0,
    val fixRateHz: Float = 0f,
    val mockReady: Boolean = false,
    val mockProviders: List<MockInjector.ProviderState> = emptyList(),
    val mockError: String? = null,
    /** System-level hint: whether this app is selected as the mock location app. */
    val selectedMockApp: Boolean? = null,
    val systemLocationEnabled: Boolean = true,
    val satellitesVisible: Int = 0,
    val satellitesUsed: Int = 0,
    val senderBatteryPct: Int = -1,
    val senderCharging: Boolean = false,
    val senderLocationEnabled: Boolean = true,
    val sats: List<SatInfo> = emptyList(),
    val nmeaTail: List<String> = emptyList(),
    val reconnects: Long = 0,
    /** Elapsed-realtime clock time at which the current (or last) session was established. */
    val connectedAtMs: Long = 0,
    /** Elapsed-realtime clock time at which the receiver was started. */
    val startedAtMs: Long = 0,
    val pairedSenders: List<TokenStore.Peer> = emptyList(),
) {
    fun fixAgeMs(nowMs: Long): Long = if (lastFixAtMs == 0L) -1L else (nowMs - lastFixAtMs).coerceAtLeast(0)

    fun connectedForMs(nowMs: Long): Long = if (connectedAtMs == 0L) 0L else (nowMs - connectedAtMs).coerceAtLeast(0)
}

/** Bridge between [ReceiverService] and the UI. The service is the only writer. */
object ReceiverRuntime {
    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    @Volatile
    private var service: ReceiverService? = null

    /** A scanned pairing code waiting to be handed to the service once it has started. */
    @Volatile
    internal var pendingPin: PairingUri.Payload? = null

    fun attach(receiverService: ReceiverService) {
        service = receiverService
    }

    fun detach(receiverService: ReceiverService) {
        if (service === receiverService) service = null
    }

    fun update(transform: (ReceiverState) -> ReceiverState) = _state.update(transform)

    @VisibleForTesting
    internal fun reset() {
        _state.value = ReceiverState()
        service = null
        pendingPin = null
    }

    fun start(context: Context) {
        ContextCompat.startForegroundService(context, Intent(context, ReceiverService::class.java).setAction(Actions.START))
    }

    fun stop(context: Context) {
        context.startService(Intent(context, ReceiverService::class.java).setAction(Actions.STOP))
    }

    /** Re-registers the mock providers and re-reads settings; call when the app returns to the foreground. */
    fun refresh(context: Context) {
        if (service != null) context.startService(Intent(context, ReceiverService::class.java).setAction(Actions.REFRESH))
    }

    /** Answers a pending pairing prompt. Null cancels it. */
    fun submitPin(pin: String?) {
        service?.submitPin(pin)
    }

    /**
     * Applies a QR code scanned from the phone: remembers its address and uses the embedded
     * pairing code for the next connection, starting the receiver if necessary.
     */
    fun pairWith(context: Context, payload: PairingUri.Payload) {
        AppSettings.update {
            it.copy(manualTarget = payload.target.toString())
        }
        service?.presupplyPin(payload.senderId, payload.pin)
        if (service == null) {
            pendingPin = payload
            start(context)
        }
    }

    /** Validates and stores a typed address; null when it cannot be parsed. */
    fun setManualTarget(text: String): HostPort? = HostPort.parse(text)?.also {
        AppSettings.update { prefs -> prefs.copy(manualTarget = it.toString()) }
    }

    /** Removes a phone's token so that it asks for the pairing code again next time; works whether or not the receiver runs. */
    fun forgetSender(context: Context, senderId: String) {
        val running = service
        if (running != null) {
            running.forgetSender(senderId)
            return
        }
        val store = PrefsPairingStore(context.applicationContext)
        forget(store, senderId)
        update { it.copy(pairedSenders = store.senders()) }
    }

    /** Shows the phones paired earlier; the list would stay empty until the receiver runs. */
    fun reloadPairing(context: Context) {
        update { it.copy(pairedSenders = PrefsPairingStore(context.applicationContext).senders()) }
    }

    /** Drops the token and, for the phone connected last, the memory of that too. */
    internal fun forget(store: PrefsPairingStore, senderId: String) {
        store.removeSender(senderId)
        if (store.lastSenderId == senderId) store.lastSenderId = ""
    }
}

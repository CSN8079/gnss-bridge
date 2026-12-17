package io.github.csn8079.gnssbridge.receiver

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import androidx.annotation.VisibleForTesting
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.data.FixView
import io.github.csn8079.gnssbridge.data.HostPort
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.data.RateMeter
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.platform.KeepAwake
import io.github.csn8079.gnssbridge.platform.Notifications
import io.github.csn8079.gnssbridge.platform.Perms
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.Source
import io.github.csn8079.gnssbridge.proto.Status
import io.github.csn8079.gnssbridge.session.ReceiverSession
import io.github.csn8079.gnssbridge.session.WireSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Foreground service for the tablet role: finds the phone, runs the session and publishes
 * every received fix through [MockInjector] so that all other apps see the phone's position.
 *
 * It keeps retrying with backoff while enabled, so the stream resumes by itself after the
 * phone leaves and re-enters range or after either device reboots.
 */
class ReceiverService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rate = RateMeter(RATE_WINDOW_MS)
    private val smoother = FixSmoother(MAX_EXTRAPOLATE_MS)

    private lateinit var store: PrefsPairingStore
    private lateinit var injector: MockInjector
    private lateinit var deviceId: String

    private val mainHandler = Handler(Looper.getMainLooper())
    private var loop: Job? = null
    private var ticker: Job? = null
    private var smoothing: Job? = null
    private var nmeaSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** The wake lock and the Wi-Fi lock, leased; see [KeepAwake]. */
    private val keepAwake = KeepAwake(this, "receiver")

    /** Reports the device changing networks, the usual reason a stream from the phone stops. */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var currentNetwork: String? = null
    private val networkReturn = NetworkReturn()
    private var lastTickAtMs = 0L
    private var lastNotification: String? = null
    private var startedAtMs = 0L
    private var reconnects = 0L
    private var lastRegisterAttemptMs = 0L
    private val nmeaTail = ArrayDeque<String>()

    @Volatile
    private var current: ReceiverSession? = null

    @Volatile
    private var currentKey: String = ""

    @Volatile
    private var lastClosedSession: ReceiverSession? = null

    @Volatile
    private var lastCloseReason: String? = null

    @Volatile
    private var pinRequest: CompletableDeferred<String?>? = null

    /** Set when the user dismissed the pairing prompt; stops the receiver instead of re-prompting. */
    @Volatile
    private var pinDismissed: Boolean = false

    /** Pairing code scanned from the phone's QR code, used once. */
    @Volatile
    private var presuppliedPin: String? = null

    @Volatile
    private var presuppliedSender: String? = null

    @Volatile
    private var lastGpsFix: Fix? = null

    @Volatile
    private var lastNetworkFix: Fix? = null

    @Volatile
    private var lastGpsAtMs: Long = 0

    @Volatile
    private var lastNetworkAtMs: Long = 0

    private val locationManager: LocationManager by lazy { getSystemService(LocationManager::class.java) }

    /** What the phone reports besides fixes; it rides on every injected location for other apps to read. */
    private val extras = LocationExtrasBuffer()

    private val sessionListener = object : ReceiverSession.Listener {
        override fun onEstablished(session: ReceiverSession) {
            // Candidates are given a short leash until they prove to be our sender.
            session.idleTimeoutMs = WireSession.IDLE_TIMEOUT_MS
            extras.clear()
            store.lastTarget = currentKey
            store.lastSenderId = session.senderId
            smoother.reset()
            lastGpsFix = null
            lastNetworkFix = null
            DiagLog.i(TAG, "connected to ${session.senderName} via ${session.linkDescription}")
            ReceiverRuntime.update {
                it.copy(
                    phase = ReceiverPhase.CONNECTED,
                    senderName = session.senderName,
                    senderId = session.senderId,
                    transport = session.linkDescription.substringBefore(' '),
                    link = session.linkDescription,
                    target = currentKey,
                    connectedAtMs = SystemClock.elapsedRealtime(),
                    error = null,
                    progress = null,
                    pinError = false,
                    pinAttempt = 0,
                    pairedSenders = store.senders(),
                )
            }
            syncKeepAwake()
            ensureMockProviders()
        }

        override fun onFix(fix: Fix) = handleFix(fix)

        override fun onStatus(status: Status) {
            extras.onStatus(status)
            ReceiverRuntime.update {
                it.copy(
                    satellitesVisible = status.satellitesVisible,
                    satellitesUsed = status.satellitesUsed,
                    senderBatteryPct = status.batteryPct,
                    senderCharging = status.charging,
                    senderLocationEnabled = status.locationEnabled,
                )
            }
        }

        override fun onNmea(sentence: String) {
            extras.onNmea(sentence)
            synchronized(nmeaTail) {
                nmeaTail.addLast(sentence)
                while (nmeaTail.size > NMEA_TAIL) nmeaTail.removeFirst()
            }
            ReceiverRuntime.update { it.copy(nmeaTail = synchronized(nmeaTail) { nmeaTail.toList() }) }
            forwardNmea(sentence)
        }

        override fun onSats(sats: Sats) {
            extras.onSats(sats, SystemClock.elapsedRealtime())
            ReceiverRuntime.update { it.copy(sats = sats.satellites) }
        }

        override fun onClosed(session: ReceiverSession, reason: String?) {
            lastClosedSession = session
            lastCloseReason = reason
            extras.clear()
            if (session.established) {
                val why = session.peerByeReason?.takeIf { it.isNotBlank() } ?: reason ?: "link closed"
                // Where the stream stopped says why: with the screen off the radios doze, and a
                // tablet that left the phone's hotspot cannot reach it again until it is back.
                DiagLog.i(TAG, "disconnected from ${session.senderName} ($why); ${DeviceInfo.surroundings(this@ReceiverService)}")
            } else {
                DiagLog.w(TAG, "session with $currentKey did not establish: ${reason ?: "closed"}")
            }
            ReceiverRuntime.update {
                if (it.phase == ReceiverPhase.CONNECTED || it.phase == ReceiverPhase.NEED_PIN || it.phase == ReceiverPhase.PAIRING) {
                    it.copy(phase = ReceiverPhase.CONNECTING)
                } else {
                    it
                }
            }
            syncKeepAwake()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        store = PrefsPairingStore(this)
        injector = MockInjector(this)
        deviceId = DeviceInfo.receiverInstallId(this)
        ReceiverRuntime.attach(this)
        DiagLog.i(TAG, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Actions.STOP -> {
                stopWork(getString(R.string.log_stopped_by_user))
                stopSelf()
                return START_NOT_STICKY
            }

            Actions.REFRESH -> if (loop != null) applySettings()

            // START, or a sticky restart after process death (null intent).
            else -> {
                ReceiverRuntime.pendingPin?.let { payload ->
                    presuppliedPin = payload.pin
                    presuppliedSender = payload.senderId
                    ReceiverRuntime.pendingPin = null
                }
                if (!goForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (loop == null) startWork()
            }
        }
        return START_STICKY
    }

    /**
     * The user closed the app from the recent-apps screen. That is how people stop something on
     * most tablets, so it stops the receiver for good instead of leaving it running unseen.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.i(TAG, "app swiped away; stopping")
        stopWork(getString(R.string.log_stopped_by_user))
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopWork("service destroyed")
        ReceiverRuntime.detach(this)
        scope.cancel()
        DiagLog.i(TAG, "service destroyed")
        super.onDestroy()
    }

    /** Returns false when the system refuses a foreground service right now (e.g. right after boot). */
    private fun goForeground(): Boolean {
        val notification = Notifications.receiver(this, getString(R.string.notif_receiver_starting))
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        // The receiver does not read location itself; the "location" type is only claimed when
        // the permission happens to be granted, because Android 14 refuses it otherwise. And when
        // the service starts in the background (after boot), "while using the app" does not cover
        // it yet, so the location type is left out rather than failing the whole start.
        if (Perms.hasFineLocation(this) && enterForeground(notification, types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)) return true
        if (enterForeground(notification, types)) return true
        // Android 13 and older take the types from the manifest; this is only for them.
        return enterForeground(notification, 0)
    }

    /** Type 0 means every type the manifest declares. */
    private fun enterForeground(notification: Notification, type: Int): Boolean = try {
        if (type == 0) {
            startForeground(Notifications.ID_RECEIVER, notification)
        } else {
            startForeground(Notifications.ID_RECEIVER, notification, type)
        }
        true
    } catch (e: Exception) {
        DiagLog.w(TAG, "startForeground with type $type refused: ${e.message}")
        false
    }

    private fun startWork() {
        AppSettings.update { it.copy(receiverEnabled = true) }
        startedAtMs = SystemClock.elapsedRealtime()
        reconnects = 0
        rate.reset()
        pinDismissed = false
        acquireMulticastLock()
        syncKeepAwake()
        watchNetwork()
        ReceiverRuntime.update {
            it.copy(
                running = true,
                startedAtMs = startedAtMs,
                reconnects = 0,
                error = null,
                selectedMockApp = Perms.isSelectedMockLocationApp(this),
                systemLocationEnabled = systemLocationEnabled(),
                pairedSenders = store.senders(),
            )
        }
        ensureMockProviders()
        loop = scope.launch { connectionLoop() }
        ticker = scope.launch { tickerLoop() }
        smoothing = smoothingTicker()
        DiagLog.i(TAG, "receiver started")
    }

    private suspend fun connectionLoop() {
        var backoffMs = INITIAL_BACKOFF_MS
        val rejected = LinkedHashSet<String>()
        while (scope.isActive) {
            DiagLog.i(TAG, "looking for the phone")
            val prefs = AppSettings.state.value
            // A failure from the last cycle stays on screen until something answers: clearing it
            // here would make the advice blink with every retry.
            ReceiverRuntime.update { it.copy(phase = ReceiverPhase.CONNECTING, progress = null) }
            updateNotification()
            val request = ReceiverConnector.Request(
                prefs = prefs,
                preferredTarget = HostPort.parse(prefs.manualTarget, prefs.tcpPort),
                lastTarget = HostPort.parse(store.lastTarget, prefs.tcpPort),
                expectedSenderId = presuppliedSender ?: store.lastSenderId.takeIf { it.isNotBlank() },
                scannedSenderId = presuppliedSender,
                rejected = rejected,
                report = { line -> ReceiverRuntime.update { it.copy(progress = line) } },
            )
            val candidate = try {
                ReceiverConnector(this, scope, deviceId, DeviceInfo.name(this), store, ::requestPin, sessionListener)
                    .connect(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagLog.e(TAG, "connection attempt failed", e)
                null
            }

            if (candidate == null) {
                // Every candidate is either gone or refused the handshake in this cycle: wait a
                // little, then start the cycle afresh.
                if (rejected.isEmpty()) {
                    DiagLog.i(TAG, "no sender found, retrying in ${backoffMs / 1000} s")
                    // The advice that follows from this differs by transport, so the text does too.
                    ReceiverRuntime.update {
                        it.copy(error = getString(if (prefs.connectMode == ConnectMode.BLUETOOTH) R.string.receiver_error_bluetooth else R.string.receiver_error_not_found))
                    }
                }
                rejected.clear()
                if (waitForRetry(backoffMs)) {
                    // The situation changed, so start the backoff over rather than resume it.
                    backoffMs = INITIAL_BACKOFF_MS
                    continue
                }
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }

            val session = candidate.session
            current = session
            currentKey = candidate.key
            presuppliedSender = null
            ReceiverRuntime.update { it.copy(error = null) }
            try {
                session.run()
            } finally {
                current = null
            }

            if (session.established) {
                backoffMs = INITIAL_BACKOFF_MS
                rejected.clear()
                if (session.paired) store.touchPeer(onSenderSide = false, peerId = session.senderId)
                ReceiverRuntime.update { it.copy(reconnects = it.reconnects + 1, pairedSenders = store.senders()) }
            } else if (pinDismissed) {
                DiagLog.i(TAG, "pairing prompt dismissed by the user")
                stopWork("pairing cancelled")
                mainHandler.post { stopSelf() }
                return
            } else if (session.refused) {
                // The sender itself said no, typically after too many wrong codes. Give it a rest
                // instead of ringing it twice a second.
                DiagLog.w(TAG, "the sender refused the session (${lastCloseReason ?: "no reason given"})")
                ReceiverRuntime.update { it.copy(error = getString(R.string.receiver_error_refused)) }
                // A refusal is the sender's doing, so even a returning network does not hurry this.
                waitForRetry(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            } else {
                rejected += candidate.key
            }
        }
    }

    private fun handleFix(fix: Fix) {
        val now = SystemClock.elapsedRealtime()
        when (fix.source) {
            Source.GPS -> {
                lastGpsFix = fix
                lastGpsAtMs = now
                smoother.onFix(fix, now)
            }

            Source.NETWORK -> {
                lastNetworkFix = fix
                lastNetworkAtMs = now
            }
        }
        val latency = current?.rttMs?.takeIf { it >= 0 } ?: 0L
        extras.rttMs = latency.toInt()
        var injected = injector.inject(fix, latency) { extras.take(now) }
        if (!injected && now - lastRegisterAttemptMs > RETRY_REGISTER_MS) {
            ensureMockProviders()
            injected = injector.inject(fix, latency) { extras.take(now) }
        }
        val injectedNow = injected
        // A network fix only becomes the "current" position when GPS has been silent for a while.
        val gps = lastGpsFix
        val shown: Fix = if (fix.source != Source.NETWORK || gps == null || now - lastGpsAtMs > NETWORK_FALLBACK_MS) fix else gps
        ReceiverRuntime.update {
            it.copy(
                lastFix = FixView.from(shown),
                lastFixAtMs = now,
                stale = false,
                injectedFixes = it.injectedFixes + if (injectedNow) 1 else 0,
                skippedFixes = it.skippedFixes + if (injectedNow) 0 else 1,
                fixRateHz = rate.tick(now),
            )
        }
    }

    private suspend fun tickerLoop() {
        while (scope.isActive) {
            // Connected, the tick keeps the round trip and the "signal lost" check current; while
            // looking for the phone nothing here is urgent, so the tablet gets longer between ticks.
            val interval = if (ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED) TICK_MS else IDLE_TICK_MS
            delay(interval)
            val now = SystemClock.elapsedRealtime()
            // A tick this late means the process was not running in between: frozen by the system,
            // or the device asleep. During that time no ping went out, which is worth knowing when
            // the phone then reports silence.
            if (lastTickAtMs != 0L && now - lastTickAtMs > interval * STALL_TICKS) {
                DiagLog.w(TAG, "process stood still for ${(now - lastTickAtMs) / 1000} s; ${DeviceInfo.surroundings(this)}")
            }
            lastTickAtMs = now
            keepAwake.renew(KEEP_AWAKE_LEASE_MS)
            val prefs = AppSettings.state.value
            val before = ReceiverRuntime.state.value
            val stale = before.phase == ReceiverPhase.CONNECTED && before.lastFixAtMs != 0L && now - before.lastFixAtMs > prefs.staleAfterMs
            ReceiverRuntime.update {
                it.copy(
                    stale = stale,
                    systemLocationEnabled = systemLocationEnabled(),
                    selectedMockApp = Perms.isSelectedMockLocationApp(this),
                    rttMs = current?.rttMs ?: -1,
                    fixRateHz = rate.rate(now),
                )
            }
            if (!injector.isReady && now - lastRegisterAttemptMs > RETRY_REGISTER_MS) ensureMockProviders()
            // The sender measures its own round trip; this keeps the receiver's figure on the tablet current.
            current?.ping()
            updateNotification()
        }
    }

    /** Emits estimates between two measured fixes; the rate is read each round so that a change applies at once. */
    private fun smoothingTicker(): Job = scope.launch {
        while (scope.isActive) {
            val prefs = AppSettings.state.value
            val rate = prefs.smoothingRateHz.takeIf { prefs.smoothing && it > 0 }
            // While smoothing is off the loop only polls for the switch being turned on.
            delay(if (rate == null) SMOOTH_POLL_MS else 1_000L / rate)
            if (rate == null) continue
            val now = SystemClock.elapsedRealtime()
            val estimate = smoother.predict(now) ?: continue
            injector.inject(estimate, 0L) { extras.take(now) }
        }
    }

    private fun ensureMockProviders() {
        lastRegisterAttemptMs = SystemClock.elapsedRealtime()
        val wasReady = injector.isReady
        val ok = injector.ensureProviders()
        // Registering is idempotent, so returning to the app changes nothing; say it once, while
        // a refusal is worth every line, as the ticker keeps retrying it.
        if (!ok || !wasReady) {
            if (ok) DiagLog.i(TAG, "mock providers active: ${injector.providers().filter { it.registered }.joinToString { it.name }}")
            else DiagLog.w(TAG, "mock providers unavailable: ${injector.lastError}")
        }
        publishMockStatus()
    }

    private fun publishMockStatus() {
        ReceiverRuntime.update {
            it.copy(mockProviders = injector.providers(), mockError = injector.lastError, mockReady = injector.isReady)
        }
    }

    /** Re-reads the preferences; called when the user edits settings or returns to the app. */
    private fun applySettings() {
        ensureMockProviders()
        syncKeepAwake()
        ReceiverRuntime.update { it.copy(pairedSenders = store.senders()) }
    }

    /**
     * The wake lock and the Wi-Fi lock cost battery for as long as they are held, so they are
     * held only while a phone is actually streaming. A receiver that is merely looking for one
     * lets the tablet sleep.
     */
    private fun syncKeepAwake() {
        val streaming = ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED
        if (AppSettings.state.value.receiverKeepAwake && streaming) keepAwake.acquire(KEEP_AWAKE_LEASE_MS) else keepAwake.release()
    }

    /** For tests: whether the wake lock and the Wi-Fi lock are held right now. */
    @VisibleForTesting
    internal fun holdingLocks(): Pair<Boolean, Boolean> = keepAwake.isHeld to keepAwake.isHoldingWifi

    /** Suspends until the user answers the pairing prompt; null means "give up". */
    private suspend fun requestPin(attempt: Int): String? {
        presuppliedPin?.let { pin ->
            if (attempt == 0) {
                presuppliedPin = null
                DiagLog.i(TAG, "using the pairing code from the scanned QR code")
                return pin
            }
        }
        pinRequest?.complete(null) // a previous prompt, if any, is superseded
        val request = CompletableDeferred<String?>()
        pinRequest = request
        DiagLog.i(TAG, "sender asks for the pairing code (attempt ${attempt + 1})")
        ReceiverRuntime.update { it.copy(phase = ReceiverPhase.NEED_PIN, pinAttempt = attempt, pinError = attempt > 0) }
        updateNotification()
        val answer = try {
            withTimeoutOrNull(PIN_TIMEOUT_MS) { request.await() }
        } finally {
            if (pinRequest === request) pinRequest = null
            ReceiverRuntime.update { if (it.phase == ReceiverPhase.NEED_PIN) it.copy(phase = ReceiverPhase.PAIRING) else it }
        }
        if (answer == null) pinDismissed = true
        return answer
    }

    fun submitPin(pin: String?) {
        pinRequest?.complete(pin?.takeIf { PairingUri.isPin(it) })
    }

    /** Hands over a pairing code scanned from the phone so that the next prompt answers itself. */
    fun presupplyPin(senderId: String, pin: String) {
        presuppliedPin = pin
        presuppliedSender = senderId
    }

    /** Removes a phone's token so that it has to show the pairing code again. */
    fun forgetSender(senderId: String) {
        ReceiverRuntime.forget(store, senderId)
        ReceiverRuntime.update { it.copy(pairedSenders = store.senders()) }
    }

    private fun forwardNmea(sentence: String) {
        val target = HostPort.parse(AppSettings.state.value.nmeaTarget, DEFAULT_NMEA_PORT) ?: return
        if (!AppSettings.state.value.forwardNmea) return
        try {
            val socket = nmeaSocket ?: DatagramSocket().also {
                it.broadcast = true
                nmeaSocket = it
            }
            val bytes = (sentence.trimEnd() + "\r\n").toByteArray(Charsets.US_ASCII)
            socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(target.host), target.port))
        } catch (e: Exception) {
            DiagLog.w(TAG, "NMEA forwarding failed: $e")
        }
    }

    private fun systemLocationEnabled(): Boolean = try {
        locationManager.isLocationEnabled
    } catch (_: Exception) {
        true
    }

    private fun stopWork(reason: String) {
        val running = loop ?: return
        running.cancel()
        loop = null
        ticker?.cancel()
        ticker = null
        smoothing?.cancel()
        smoothing = null
        current?.let { session ->
            session.signOff(reason)
            session.close()
        }
        current = null
        releaseMulticastLock()
        keepAwake.release()
        unwatchNetwork()
        lastTickAtMs = 0L
        nmeaSocket?.let { runCatching { it.close() } }
        nmeaSocket = null
        injector.release()
        AppSettings.update { it.copy(receiverEnabled = false) }
        ReceiverRuntime.update {
            ReceiverState(
                selectedMockApp = Perms.isSelectedMockLocationApp(this),
                systemLocationEnabled = systemLocationEnabled(),
                pairedSenders = store.senders(),
            )
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        lastNotification = null
        DiagLog.i(TAG, "receiver stopped ($reason)")
    }

    /**
     * Refreshes the status text, and puts the notification back when it was cleared: the status
     * is the only sign outside the app that the receiver is running, so it stays up.
     */
    private fun updateNotification() {
        val state = ReceiverRuntime.state.value
        val text = when (state.phase) {
            ReceiverPhase.IDLE -> getString(R.string.notif_receiver_starting)
            ReceiverPhase.CONNECTING -> getString(R.string.notif_receiver_searching)
            ReceiverPhase.NEED_PIN, ReceiverPhase.PAIRING -> getString(R.string.notif_receiver_pairing)
            ReceiverPhase.CONNECTED -> if (!state.mockReady) {
                getString(R.string.notif_receiver_no_mock)
            } else if (state.stale) {
                getString(R.string.notif_receiver_stale, state.senderName)
            } else {
                getString(R.string.notif_receiver_active, state.senderName)
            }
        }
        // Null means the user switched notifications off; bringing it back would be futile.
        val cleared = Notifications.isShown(this, Notifications.ID_RECEIVER) == false
        if (text == lastNotification && !cleared) return
        if (cleared) DiagLog.i(TAG, "status notification was cleared; showing it again")
        lastNotification = text
        getSystemService(NotificationManager::class.java)
            ?.notify(Notifications.ID_RECEIVER, Notifications.receiver(this, text))
    }

    /**
     * Waits before the next attempt, but no longer than it takes for the network to come back:
     * a tablet whose Wi-Fi dozed or that left the hotspot would otherwise sit out a backoff
     * that has grown to ten seconds while the phone was unreachable all along. True when the
     * network ended the wait.
     */
    private suspend fun waitForRetry(ms: Long): Boolean = networkReturn.wait(ms)

    /** Logs when this device changes networks, which is the usual reason the phone stops answering. */
    private fun watchNetwork() {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val name = DeviceInfo.describeNetwork(capabilities)
                if (name != currentNetwork) {
                    DiagLog.i("network", "this device is now on $name")
                    currentNetwork = name
                }
                // Not "validated": a tablet on the phone's hotspot often has no internet to
                // validate against, and the phone does not need any to be reachable.
                val usable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                // Wakes a pending wait itself; there is no separate step to forget.
                if (networkReturn.onNetwork(usable)) DiagLog.i("network", "the network is back; trying the phone again")
            }

            override fun onLost(network: Network) {
                DiagLog.w("network", "this device lost its network (${currentNetwork ?: "?"})")
                networkReturn.onNetwork(false)
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            DiagLog.w(TAG, "cannot watch the network: $e")
        }
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        currentNetwork = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        multicastLock = try {
            getSystemService(WifiManager::class.java)
                ?.createMulticastLock("GnssBridge:receiver")
                ?.also {
                    it.setReferenceCounted(false)
                    it.acquire()
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    private companion object {
        const val TAG = "receiver"
        const val TICK_MS = 1_000L

        /** Ticks while no phone is connected. */
        const val IDLE_TICK_MS = 3_000L
        const val SMOOTH_POLL_MS = 500L

        /**
         * How far past a fix its course is extended. Just under the one second most phones put
         * between fixes, so that the stream has no gap; beyond that a late fix is left to speak
         * for itself instead of the estimate running ahead of the road.
         */
        const val MAX_EXTRAPOLATE_MS = 900L
        const val RATE_WINDOW_MS = 5_000L
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 10_000L
        const val RETRY_REGISTER_MS = 5_000L
        const val PIN_TIMEOUT_MS = 10 * 60_000L

        /** Wake and Wi-Fi locks are leased so that a vanished service cannot hold them for ever. */
        const val KEEP_AWAKE_LEASE_MS = 10 * 60_000L

        /** Ticks the loop may be late by before that is taken as a sign the process was frozen. */
        const val STALL_TICKS = 4
        const val NETWORK_FALLBACK_MS = 4_000L
        const val NMEA_TAIL = 12
        const val DEFAULT_NMEA_PORT = 10110
    }
}

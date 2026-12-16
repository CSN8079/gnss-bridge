package io.github.csn8079.gnssbridge.sender

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import android.content.pm.ServiceInfo
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.FixView
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.data.RateMeter
import io.github.csn8079.gnssbridge.net.BtAcceptor
import io.github.csn8079.gnssbridge.net.BtProfile
import io.github.csn8079.gnssbridge.net.NetUtil
import io.github.csn8079.gnssbridge.net.SenderServer
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.platform.KeepAwake
import io.github.csn8079.gnssbridge.platform.Notifications
import io.github.csn8079.gnssbridge.platform.Perms
import io.github.csn8079.gnssbridge.proto.SatInfo
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.Status
import io.github.csn8079.gnssbridge.session.Link
import io.github.csn8079.gnssbridge.session.PinThrottle
import io.github.csn8079.gnssbridge.session.SenderSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service for the phone role: reads the phone's real location and streams it to
 * every paired receiver.
 *
 * Runs as a foreground service of type location + connectedDevice so that GNSS keeps flowing
 * with the screen off. Restarted by the system after process death as long as the user left
 * it running ([Prefs.senderEnabled]).
 *
 * Started from the background, after boot or an update, it may not be given the "location" type
 * (see [goForeground]); it then waits for the app to be opened instead of giving up.
 */
class SenderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: PrefsPairingStore
    private val peers = CopyOnWriteArrayList<SenderSession>()
    private val sequences = ConcurrentHashMap<Int, AtomicLong>()
    private val rate = RateMeter(RATE_WINDOW_MS)
    /** Shared by every session so that wrong pairing codes add up across connections. */
    private val pinThrottle = PinThrottle(clock = { SystemClock.elapsedRealtime() })
    private val nmeaTail = ArrayDeque<String>()

    private var server: SenderServer? = null
    private var btAcceptor: BtAcceptor? = null

    /** Why the Bluetooth channel is down, as last reported; the ticker retries and only logs changes. */
    private var bluetoothProblem: String? = null

    private var locationSource: PhoneLocationSource? = null
    private var locationSettings: PhoneLocationSource.Settings? = null

    /** Whether GPS is registered right now; see [syncLocation]. */
    private var locationRunning = false
    private var screenOn = true
    private var screenReceiver: BroadcastReceiver? = null
    private var ticker: Job? = null
    private var tickIntervalMs = TICK_MS
    private var lastBluetoothAttemptMs = 0L
    private var lastAddressesAtMs = 0L

    /** The wake lock and the Wi-Fi lock, leased; see [KeepAwake]. */
    private val keepAwake = KeepAwake(this, "sender")
    private var startedAtMs = 0L
    private var lastLocationEnabled = true
    private var lastNotification: String? = null
    private var lastTickAtMs = 0L

    /** Alive as a foreground service, but without the location type, so not streaming yet. */
    private var paused = false

    private val locationManager: LocationManager by lazy { getSystemService(LocationManager::class.java) }
    private val batteryManager: BatteryManager? by lazy { getSystemService(BatteryManager::class.java) }
    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }

    /** What [goForeground] managed to get. */
    private enum class Foreground { Granted, WithoutLocation, Refused }

    private val locationCallback = object : PhoneLocationSource.Callback {
        override fun onLocation(location: Location, source: Int) {
            // Never re-broadcast a mock fix: with both roles on one device it would feed back on itself.
            if (location.isMock) return
            val fix = FixMapper.toFix(location, sequences.getOrPut(source) { AtomicLong() }.incrementAndGet())
            val now = SystemClock.elapsedRealtime()
            val hz = rate.tick(now)
            SenderRuntime.update {
                it.copy(lastFix = FixView.from(fix), lastFixAtMs = now, fixRateHz = hz, fixesTotal = it.fixesTotal + 1)
            }
            peers.forEach { peer -> if (peer.established) peer.sendFix(fix) }
        }

        override fun onGnssStatus(visible: Int, used: Int, ttffMs: Long, active: Boolean) {
            SenderRuntime.update {
                it.copy(satellitesVisible = visible, satellitesUsed = used, ttffMs = ttffMs, gnssActive = active)
            }
        }

        override fun onNmea(sentence: String) {
            synchronized(nmeaTail) {
                nmeaTail.addLast(sentence)
                while (nmeaTail.size > NMEA_TAIL) nmeaTail.removeFirst()
            }
            SenderRuntime.update { it.copy(nmeaTail = synchronized(nmeaTail) { nmeaTail.toList() }) }
            peers.forEach { peer -> if (peer.established) peer.sendNmea(sentence) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        store = PrefsPairingStore(this)
        if (store.senderName.isBlank()) store.senderName = DeviceInfo.name(this)
        SenderRuntime.attach(this)
        DiagLog.i(TAG, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Actions.STOP -> {
                stopWork(getString(R.string.log_stopped_by_user))
                stopSelf()
                return START_NOT_STICKY
            }

            Actions.REFRESH -> if (server != null) applySettings()

            // START, or a sticky restart after process death (null intent).
            else -> {
                when (goForeground()) {
                    Foreground.Refused -> {
                        stopSelf()
                        return START_NOT_STICKY
                    }

                    Foreground.WithoutLocation -> pauseForLocation()

                    Foreground.Granted -> if (server == null) startWork()
                }
            }
        }
        return START_STICKY
    }

    /**
     * The user closed the app from the recent-apps screen. That is how people stop something on
     * most phones, so it stops the sender for good instead of leaving it streaming unseen.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.i(TAG, "app swiped away; stopping")
        stopWork(getString(R.string.log_stopped_by_user))
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopWork("service destroyed")
        SenderRuntime.detach(this)
        scope.cancel()
        DiagLog.i(TAG, "service destroyed")
        super.onDestroy()
    }

    /**
     * Becomes a foreground service, with the location type if the user's permissions allow it.
     *
     * Android 14+ only grants the "location" type while the app is visible or holds the location
     * permission "all the time", because "while using the app" is a foreground-only permission.
     * A service started from a boot broadcast or after an update is in the background, so it
     * falls back to the connectedDevice type and waits (see [pauseForLocation]).
     */
    private fun goForeground(): Foreground {
        val wantsLocation = Perms.hasFineLocation(this)
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (wantsLocation && enterForeground(types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)) return Foreground.Granted
        if (enterForeground(types)) return if (wantsLocation) Foreground.WithoutLocation else Foreground.Granted
        // Android 13 and older take the types from the manifest; this is only for them.
        return if (enterForeground(0)) Foreground.WithoutLocation else Foreground.Refused
    }

    /** Type 0 means every type the manifest declares. */
    private fun enterForeground(type: Int): Boolean {
        val notification = Notifications.sender(this, getString(R.string.notif_sender_starting))
        return try {
            if (type == 0) startForeground(Notifications.ID_SENDER, notification) else startForeground(Notifications.ID_SENDER, notification, type)
            true
        } catch (e: Exception) {
            DiagLog.w(TAG, "startForeground with type $type refused: ${e.message}")
            false
        }
    }

    /** Keeps the service alive until the app is opened, which is the earliest streaming can begin. */
    private fun pauseForLocation() {
        paused = true
        DiagLog.w(TAG, "started in the background without access to location; streaming begins once the app is opened")
        SenderRuntime.update {
            SenderState(
                paused = true,
                tcpPort = AppSettings.state.value.tcpPort,
                pin = store.pin,
                senderId = store.senderId,
                pairedDevices = store.receivers(),
            )
        }
        // The prompt to continue is all there is to show, so it stays up like the running status.
        showPausedNotification()
        ticker?.cancel()
        ticker = scope.launch {
            while (scope.isActive) {
                delay(TICK_MS * 3)
                if (Notifications.isShown(this@SenderService, Notifications.ID_SENDER) == false) showPausedNotification()
            }
        }
    }

    private fun showPausedNotification() {
        val text = getString(R.string.notif_sender_paused)
        lastNotification = text
        getSystemService(NotificationManager::class.java)
            ?.notify(Notifications.ID_SENDER, Notifications.sender(this, text))
    }

    private fun startWork() {
        if (!Perms.hasFineLocation(this)) {
            DiagLog.e(TAG, "precise location permission missing (${Perms.describeLocationAccess(this)}); not starting")
            SenderRuntime.update { SenderState(error = getString(R.string.sender_error_no_precise_location)) }
            AppSettings.update { it.copy(senderEnabled = false) }
            stopSelf()
            return
        }
        // Whatever ran while waiting (the loop that kept the paused notice up) is done now.
        ticker?.cancel()
        lastTickAtMs = 0L
        val prefs = AppSettings.state.value
        AppSettings.update { it.copy(senderEnabled = true) }
        paused = false
        startedAtMs = SystemClock.elapsedRealtime()
        rate.reset()
        lastLocationEnabled = locationManager.isLocationEnabled
        SenderRuntime.update {
            it.copy(
                running = true,
                paused = false,
                error = null,
                startedAtMs = startedAtMs,
                tcpPort = prefs.tcpPort,
                pin = store.pin,
                senderId = store.senderId,
                pairedDevices = store.receivers(),
                locationEnabled = lastLocationEnabled,
            )
        }
        DiagLog.i(TAG, "sender started on port ${prefs.tcpPort}, id ${store.senderId}")
        DiagLog.i(TAG, "location access: ${Perms.describeLocationAccess(this)}")
        publishAddresses()

        syncKeepAwake()
        screenOn = powerManager?.isInteractive != false
        watchScreen()

        val newServer = SenderServer(prefs.tcpPort, store.senderId, store.senderName, scope, ::handleLink)
        server = newServer
        scope.launch {
            val tcp = newServer.startTcp()
            val udp = if (tcp) newServer.startUdpDiscovery() else false
            SenderRuntime.update {
                it.copy(
                    tcpListening = tcp,
                    udpDiscovery = udp,
                    error = if (tcp) null else getString(R.string.sender_error_port_in_use, prefs.tcpPort),
                )
            }
        }

        if (prefs.senderBluetooth) startBluetooth()
        syncLocation()
        ticker = scope.launch { tickerLoop() }
    }

    /**
     * Registers for GPS only when a fix can be of use: a receiver is listening, or the user is
     * looking at the app. A sender left running with the screen off and nobody connected would
     * otherwise keep the chipset searching the sky all day, which is the most expensive thing
     * this app does. The first fix after a receiver connects then takes a few seconds longer.
     */
    private fun syncLocation() {
        val wanted = peers.isNotEmpty() || screenOn
        if (wanted == locationRunning) return
        if (wanted) {
            startLocation(AppSettings.state.value)
            locationRunning = true
        } else {
            DiagLog.i(TAG, "no receiver and screen off; GPS on standby")
            locationSource?.stop()
            locationRunning = false
        }
    }

    /**
     * The wake lock and the Wi-Fi lock cost battery for as long as they are held, so they are
     * held only while a receiver is actually streaming. A sender that is merely waiting for a
     * tablet lets the phone sleep.
     */
    private fun syncKeepAwake() {
        if (AppSettings.state.value.senderKeepAwake && peers.isNotEmpty()) keepAwake.acquire(WAKE_LOCK_LEASE_MS) else keepAwake.release()
    }

    private fun watchScreen() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val on = powerManager?.isInteractive != false
                if (on != screenOn) {
                    DiagLog.i(TAG, "screen switched ${if (on) "on" else "off"}")
                    screenOn = on
                    syncLocation()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        screenReceiver = receiver
    }

    private fun startLocation(prefs: Prefs) {
        val settings = PhoneLocationSource.Settings(prefs.senderIntervalMs, prefs.senderIncludeNetwork, prefs.senderForwardNmea)
        locationSettings = settings
        val source = locationSource ?: PhoneLocationSource(this).also { locationSource = it }
        if (!source.start(settings.intervalMs, settings.includeNetwork, settings.forwardNmea, locationCallback)) {
            DiagLog.e(TAG, "could not register for GPS updates")
        }
    }

    /**
     * Opens the Bluetooth listener. What went wrong is told apart here, because the three causes
     * call for different things from the user: grant "nearby devices", turn Bluetooth on, or
     * nothing at all, since the ticker keeps trying and the channel comes up by itself once
     * Bluetooth is on or the permission has been widened.
     */
    private fun startBluetooth() {
        if (btAcceptor != null) return
        lastBluetoothAttemptMs = SystemClock.elapsedRealtime()
        try {
            if (!Perms.hasBluetooth(this)) throw SecurityException("BLUETOOTH_CONNECT not granted")
            val adapter = BtProfile.adapter(this) ?: return unavailable(getString(R.string.sender_error_bluetooth_unsupported))
            if (!adapter.isEnabled) return unavailable(getString(R.string.sender_error_bluetooth_off))
            val acceptor = BtAcceptor(this, scope, adapter, ::handleLink)
            acceptor.start()
            btAcceptor = acceptor
            bluetoothProblem = null
            SenderRuntime.update { it.copy(bluetoothListening = true, bluetoothError = null) }
        } catch (e: SecurityException) {
            unavailable(getString(R.string.sender_error_bluetooth_permission))
        } catch (e: Exception) {
            unavailable(getString(R.string.sender_error_bluetooth_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun unavailable(message: String) {
        // The ticker retries every few seconds; the log only needs to hear about a new cause.
        if (message != bluetoothProblem) {
            DiagLog.w(TAG, "Bluetooth channel not started: $message")
            bluetoothProblem = message
        }
        SenderRuntime.update { it.copy(bluetoothListening = false, bluetoothError = message) }
    }

    private fun handleLink(link: Link) {
        if (peers.size >= MAX_PEERS) {
            DiagLog.w(TAG, "refused ${link.description}: too many receivers")
            link.close()
            return
        }
        scope.launch {
            SenderSession(
                scope, link, store.senderId, store.senderName, { store.pin }, store, ::onSessionEvent,
                log = { message -> DiagLog.i("session", message) },
                throttle = pinThrottle,
            ).run()
        }
    }

    private fun onSessionEvent(event: SenderSession.Event) {
        when (event) {
            is SenderSession.Event.Established -> {
                val session = event.session
                peers += session
                syncKeepAwake()
                syncLocation()
                store.touchPeer(onSenderSide = true, peerId = session.peerId)
                DiagLog.i(TAG, "receiver connected: ${session.peerName} via ${session.linkDescription}")
                // Give the tablet an immediate position instead of waiting for the next fix.
                val state = SenderRuntime.state.value
                val age = state.fixAgeMs(SystemClock.elapsedRealtime())
                if (age in 0..RECENT_FIX_MS) state.lastFix?.let { session.sendFix(it.toFix(age.toInt())) }
                SenderRuntime.update { it.copy(peers = peerViews()) }
            }

            is SenderSession.Event.Closed -> {
                val session = event.session
                peers -= session
                syncKeepAwake()
                syncLocation()
                // Where the stream stopped says why: with the screen off the Wi-Fi chip may doze
                // and stop passing traffic for the tablets on the hotspot.
                DiagLog.i(TAG, "receiver disconnected: ${session.peerName} (${event.reason ?: "closed"}); ${DeviceInfo.surroundings(this)}")
                SenderRuntime.update { it.copy(peers = peerViews(), pairedDevices = store.receivers()) }
            }
        }
    }

    private fun peerViews(): List<SenderPeer> {
        val now = SystemClock.elapsedRealtime()
        return peers.map { peer ->
            SenderPeer(
                id = peer.peerId,
                name = peer.peerName,
                transport = peer.linkDescription.substringBefore(' '),
                link = peer.linkDescription,
                paired = peer.paired,
                rttMs = peer.rttMs,
                framesSent = peer.framesSent,
                lastFixAgeMs = if (peer.lastFixSentAtMs == 0L) -1L else (now - peer.lastFixSentAtMs).coerceAtLeast(0),
            )
        }
    }

    private suspend fun tickerLoop() {
        var tick = 0
        while (scope.isActive) {
            // With nobody listening nothing here is urgent, so the phone gets longer between ticks.
            tickIntervalMs = if (peers.isEmpty()) IDLE_TICK_MS else TICK_MS
            delay(tickIntervalMs)
            tick++
            val tickedAt = SystemClock.elapsedRealtime()
            // A tick this late means the process was not running in between: frozen by the system,
            // or the device asleep. No fix left the phone during that time.
            if (lastTickAtMs != 0L && tickedAt - lastTickAtMs > tickIntervalMs * STALL_TICKS) {
                DiagLog.w(TAG, "process stood still for ${(tickedAt - lastTickAtMs) / 1000} s; ${DeviceInfo.surroundings(this)}")
            }
            lastTickAtMs = tickedAt
            keepAwake.renew(WAKE_LOCK_LEASE_MS)
            val enabled = try {
                locationManager.isLocationEnabled
            } catch (_: Exception) {
                true
            }
            if (enabled != lastLocationEnabled) {
                DiagLog.i(TAG, "system location switched to ${if (enabled) "on" else "off"}")
                // Android drops GPS registrations when the master location switch is turned off.
                if (enabled && locationRunning) locationSettings?.let { restartLocation(it) }
                lastLocationEnabled = enabled
            }
            // The channel comes up by itself once Bluetooth is on or the permission covers the background.
            if (btAcceptor == null && tickedAt - lastBluetoothAttemptMs >= BLUETOOTH_RETRY_MS && AppSettings.state.value.senderBluetooth) startBluetooth()
            val now = SystemClock.elapsedRealtime()
            val status = Status(
                batteryPct = batteryPercent(),
                charging = isCharging(),
                satellitesVisible = SenderRuntime.state.value.satellitesVisible,
                satellitesUsed = SenderRuntime.state.value.satellitesUsed,
                timeToFirstFixMs = SenderRuntime.state.value.ttffMs,
                uptimeMs = now - startedAtMs,
                locationEnabled = enabled,
                fixRateHundredths = (rate.rate(now) * 100).toInt(),
            )
            val satellites = locationSource?.satelliteStatus()?.let(::satelliteSnapshot)
            peers.forEach { peer ->
                peer.sendStatus(status)
                peer.ping()
                if (satellites != null && tick % 2 == 0) peer.sendSats(satellites)
            }
            SenderRuntime.update {
                it.copy(
                    locationEnabled = enabled,
                    peers = peerViews(),
                    fixRateHz = rate.rate(now),
                    pairingPausedForMs = pinThrottle.pausedForMs(),
                )
            }
            if (peers.isNotEmpty() && tickedAt - lastAddressesAtMs >= ADDRESS_REFRESH_MS) publishAddresses()
            updateNotification()
        }
    }

    private fun restartLocation(settings: PhoneLocationSource.Settings) {
        locationSource?.start(settings.intervalMs, settings.includeNetwork, settings.forwardNmea, locationCallback)
    }

    /** For tests: whether the wake lock and the Wi-Fi lock are held right now. */
    @VisibleForTesting
    internal fun holdingLocks(): Pair<Boolean, Boolean> = keepAwake.isHeld to keepAwake.isHoldingWifi

    /** The addresses a tablet can reach this phone on; they change when a hotspot or Wi-Fi comes and goes. */
    private fun publishAddresses() {
        val port = AppSettings.state.value.tcpPort
        SenderRuntime.update { it.copy(addresses = NetUtil.serviceAddresses().map { address -> NetUtil.describe(address.address, port) }) }
        lastAddressesAtMs = SystemClock.elapsedRealtime()
    }

    /** Re-reads the preferences; called when the user edits settings or returns to the app. */
    private fun applySettings() {
        val prefs = AppSettings.state.value
        val active = locationSettings
        if (active == null ||
            active.intervalMs != prefs.senderIntervalMs ||
            active.includeNetwork != prefs.senderIncludeNetwork ||
            active.forwardNmea != prefs.senderForwardNmea
        ) {
            if (locationRunning) startLocation(prefs) else locationSettings = PhoneLocationSource.Settings(prefs.senderIntervalMs, prefs.senderIncludeNetwork, prefs.senderForwardNmea)
        }
        if (prefs.senderBluetooth) startBluetooth() else stopBluetooth()
        syncKeepAwake()
        syncLocation()
        publishAddresses()
        SenderRuntime.update { it.copy(pairedDevices = store.receivers(), pin = store.pin) }
    }

    private fun stopBluetooth() {
        btAcceptor?.stop()
        btAcceptor = null
        bluetoothProblem = null
        SenderRuntime.update { it.copy(bluetoothListening = false, bluetoothError = null) }
    }

    /** Stops for good, as opposed to waiting; a paused sender is stopped here as well. */
    private fun stopWork(reason: String) {
        val runningServer = server
        ticker?.cancel()
        ticker = null
        lastTickAtMs = 0L
        if (runningServer != null) {
            peers.forEach { peer ->
                peer.bye(reason)
                peer.close()
            }
            peers.clear()
            locationSource?.stop()
            locationSource = null
            locationSettings = null
            locationRunning = false
            runningServer.stop()
            server = null
            stopBluetooth()
            keepAwake.release()
        } else if (!paused) {
            return
        }
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        paused = false
        AppSettings.update { it.copy(senderEnabled = false) }
        SenderRuntime.update {
            SenderState(
                tcpPort = it.tcpPort,
                addresses = it.addresses,
                pin = store.pin,
                senderId = store.senderId,
                pairedDevices = store.receivers(),
            )
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        lastNotification = null
        DiagLog.i(TAG, "sender stopped ($reason)")
    }

    fun rotatePin() {
        val pin = store.rotatePin()
        pinThrottle.clear()
        SenderRuntime.update { it.copy(pin = pin) }
        DiagLog.i(TAG, "pairing code changed")
    }

    /** Removes a tablet's token so that it has to enter the pairing code again. */
    fun forgetReceiver(peerId: String) {
        store.removeReceiver(peerId)
        peers.filter { it.peerId == peerId }.forEach { it.close() }
        SenderRuntime.update { it.copy(pairedDevices = store.receivers(), peers = peerViews()) }
    }

    fun disconnectPeer(peerId: String) {
        peers.filter { it.peerId == peerId }.forEach { it.close() }
    }

    /**
     * Refreshes the status text, and puts the notification back when it was cleared: the status
     * is the only sign outside the app that the sender is running, so it stays up.
     */
    private fun updateNotification() {
        val state = SenderRuntime.state.value
        val text = when {
            !state.locationEnabled -> getString(R.string.notif_sender_location_off)
            state.peers.isEmpty() -> getString(R.string.notif_sender_waiting)
            state.lastFix == null -> resources.getQuantityString(R.plurals.notif_sender_no_fix, state.peers.size, state.peers.size)
            else -> resources.getQuantityString(
                R.plurals.notif_sender_streaming, state.peers.size, state.peers.size, state.lastFix.accuracyM.toInt(),
            )
        }
        // Null means the user switched notifications off; bringing it back would be futile.
        val cleared = Notifications.isShown(this, Notifications.ID_SENDER) == false
        if (text == lastNotification && !cleared) return
        if (cleared) DiagLog.i(TAG, "status notification was cleared; showing it again")
        lastNotification = text
        getSystemService(NotificationManager::class.java)?.notify(Notifications.ID_SENDER, Notifications.sender(this, text))
    }

    private fun satelliteSnapshot(status: GnssStatus): Sats {
        val list = ArrayList<SatInfo>(status.satelliteCount)
        for (i in 0 until status.satelliteCount) {
            if (list.size >= 255) break
            list += SatInfo(
                svid = status.getSvid(i),
                constellation = status.getConstellationType(i),
                cn0DbHz = status.getCn0DbHz(i),
                elevationDeg = status.getElevationDegrees(i),
                azimuthDeg = status.getAzimuthDegrees(i),
                usedInFix = status.usedInFix(i),
                hasEphemeris = status.hasEphemerisData(i),
                hasAlmanac = status.hasAlmanacData(i),
            )
        }
        return Sats(list)
    }

    private fun batteryPercent(): Int =
        batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1

    private fun isCharging(): Boolean {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private companion object {
        const val TAG = "sender"
        const val TICK_MS = 2_000L

        /** Ticks while no receiver is connected. */
        const val IDLE_TICK_MS = 6_000L
        const val RATE_WINDOW_MS = 5_000L
        const val NMEA_TAIL = 12
        const val MAX_PEERS = 8
        const val WAKE_LOCK_LEASE_MS = 10 * 60_000L

        /** Time between attempts to bring the Bluetooth channel up. */
        const val BLUETOOTH_RETRY_MS = 10_000L

        /** How often the addresses are read again, for a hotspot switched on while streaming. */
        const val ADDRESS_REFRESH_MS = 30_000L

        /** Ticks the loop may be late by before that is taken as a sign the process was frozen. */
        const val STALL_TICKS = 3

        /** Fixes older than this are not worth replaying to a newly connected receiver. */
        const val RECENT_FIX_MS = 10_000
    }
}

package io.github.csn8079.gnssbridge.sender

import android.app.Service
import android.os.BatteryManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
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
    private var locationSource: PhoneLocationSource? = null
    private var locationSettings: PhoneLocationSource.Settings? = null
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var startedAtMs = 0L
    private var lastLocationEnabled = true
    private var lastNotification: String? = null

    /** Alive as a foreground service, but without the location type, so not streaming yet. */
    private var paused = false

    private val locationManager: LocationManager by lazy { getSystemService(LocationManager::class.java) }
    private val batteryManager: BatteryManager? by lazy { getSystemService(BatteryManager::class.java) }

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
        val text = getString(R.string.notif_sender_paused)
        lastNotification = text
        getSystemService(android.app.NotificationManager::class.java)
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
                addresses = NetUtil.serviceAddresses().map { address -> NetUtil.describe(address.address, prefs.tcpPort) },
                locationEnabled = lastLocationEnabled,
            )
        }
        DiagLog.i(TAG, "sender started on port ${prefs.tcpPort}, id ${store.senderId}")
        DiagLog.i(TAG, "location access: ${Perms.describeLocationAccess(this)}")

        if (prefs.senderKeepAwake) acquireWakeLock()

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
        startLocation(prefs)
        ticker = scope.launch { tickerLoop() }
    }

    private fun startLocation(prefs: Prefs) {
        val settings = PhoneLocationSource.Settings(prefs.senderIntervalMs, prefs.senderIncludeNetwork, prefs.senderForwardNmea)
        locationSettings = settings
        val source = locationSource ?: PhoneLocationSource(this).also { locationSource = it }
        if (!source.start(settings.intervalMs, settings.includeNetwork, settings.forwardNmea, locationCallback)) {
            DiagLog.e(TAG, "could not register for GPS updates")
        }
    }

    private fun startBluetooth() {
        if (btAcceptor != null) return
        try {
            val adapter = checkNotNull(BtProfile.adapter(this)) { "no Bluetooth adapter" }
            val acceptor = BtAcceptor(this, scope, adapter, ::handleLink)
            acceptor.start()
            btAcceptor = acceptor
            SenderRuntime.update { it.copy(bluetoothListening = true, bluetoothError = null) }
        } catch (e: SecurityException) {
            DiagLog.w(TAG, "Bluetooth server not started: BLUETOOTH_CONNECT not granted")
            SenderRuntime.update { it.copy(bluetoothListening = false, bluetoothError = getString(R.string.sender_error_bluetooth)) }
        } catch (e: Exception) {
            DiagLog.e(TAG, "Bluetooth server not started", e)
            SenderRuntime.update { it.copy(bluetoothListening = false, bluetoothError = getString(R.string.sender_error_bluetooth)) }
        }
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
                DiagLog.i(TAG, "receiver disconnected: ${session.peerName} (${event.reason ?: "closed"})")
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
            delay(TICK_MS)
            tick++
            renewWakeLock()
            val enabled = try {
                locationManager.isLocationEnabled
            } catch (_: Exception) {
                true
            }
            if (enabled != lastLocationEnabled) {
                DiagLog.i(TAG, "system location switched to ${if (enabled) "on" else "off"}")
                // Android drops GPS registrations when the master location switch is turned off.
                if (enabled) locationSettings?.let { restartLocation(it) }
                lastLocationEnabled = enabled
            }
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
                    addresses = NetUtil.serviceAddresses().map { address -> NetUtil.describe(address.address, it.tcpPort) },
                    peers = peerViews(),
                    fixRateHz = rate.rate(now),
                    pairingPausedForMs = pinThrottle.pausedForMs(),
                )
            }
            updateNotification()
        }
    }

    private fun restartLocation(settings: PhoneLocationSource.Settings) {
        locationSource?.start(settings.intervalMs, settings.includeNetwork, settings.forwardNmea, locationCallback)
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
            startLocation(prefs)
        }
        if (prefs.senderBluetooth) startBluetooth() else stopBluetooth()
        if (prefs.senderKeepAwake) acquireWakeLock() else releaseWakeLock()
        SenderRuntime.update { it.copy(pairedDevices = store.receivers(), pin = store.pin) }
    }

    private fun stopBluetooth() {
        btAcceptor?.stop()
        btAcceptor = null
        SenderRuntime.update { it.copy(bluetoothListening = false, bluetoothError = null) }
    }

    /** Stops for good, as opposed to waiting; a paused sender is stopped here as well. */
    private fun stopWork(reason: String) {
        val runningServer = server
        if (runningServer != null) {
            peers.forEach { peer ->
                peer.bye(reason)
                peer.close()
            }
            peers.clear()
            ticker?.cancel()
            ticker = null
            locationSource?.stop()
            locationSource = null
            locationSettings = null
            runningServer.stop()
            server = null
            stopBluetooth()
            releaseWakeLock()
        } else if (!paused) {
            return
        }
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
        if (text == lastNotification) return
        lastNotification = text
        getSystemService(android.app.NotificationManager::class.java)?.notify(Notifications.ID_SENDER, Notifications.sender(this, text))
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

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GnssBridge:sender").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_LEASE_MS)
        }
    }

    /** The lease is finite so that a lock can never outlive the service for long; the ticker renews it. */
    private fun renewWakeLock() {
        wakeLock?.let { if (!it.isHeld) it.acquire(WAKE_LOCK_LEASE_MS) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private companion object {
        const val TAG = "sender"
        const val TICK_MS = 2_000L
        const val RATE_WINDOW_MS = 5_000L
        const val NMEA_TAIL = 12
        const val MAX_PEERS = 8
        const val WAKE_LOCK_LEASE_MS = 10 * 60_000L

        /** Fixes older than this are not worth replaying to a newly connected receiver. */
        const val RECENT_FIX_MS = 10_000
    }
}

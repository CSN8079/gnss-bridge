package io.github.csn8079.gnssbridge

import android.Manifest
import android.app.Service
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.receiver.ReceiverPhase
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.receiver.ReceiverService
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.sender.SenderService
import io.github.csn8079.gnssbridge.shadows.ShadowMockLocationManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Runs the real sender and receiver services in one process over a real loopback TCP socket:
 * phone fix → sender service → wire protocol → receiver service → mock location → system
 * listeners. The "navigation app" is a plain LocationListener.
 */
@Config(sdk = [34], shadows = [ShadowMockLocationManager::class])
class EndToEndTest : RobolectricCase() {
    private val locationManager: LocationManager get() = app.getSystemService(LocationManager::class.java)
    private val shadow: ShadowMockLocationManager get() = Shadow.extract(locationManager)
    private val port: Int = ServerSocket(0).use { it.localPort }
    private val controllers = HashMap<Class<out Service>, ServiceController<out Service>>()
    private var startId = 0

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(locationManager).setLocationEnabled(true)
        AppSettings.update {
            it.copy(
                tcpPort = port,
                connectMode = ConnectMode.MANUAL,
                manualTarget = "127.0.0.1:$port",
                senderKeepAwake = false,
                senderForwardNmea = false,
                senderIncludeNetwork = false,
            )
        }
    }

    @After
    fun tearDown() {
        stop(SenderService::class.java)
        stop(ReceiverService::class.java)
        waitFor("both services to stop") { !SenderRuntime.state.value.running && !ReceiverRuntime.state.value.running }
        controllers.values.forEach { it.destroy() } // runs onDestroy, as the system would after stopSelf()
        controllers.clear()
    }

    @Test
    fun phoneFixesEndUpAsSystemLocationsOnTheTablet() {
        val seenByNavigationApp = CopyOnWriteArrayList<Location>()
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, { location -> seenByNavigationApp += location }, Looper.getMainLooper())

        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        assertTrue(SenderRuntime.state.value.running)
        assertTrue(SenderRuntime.state.value.udpDiscovery)
        assertTrue(AppSettings.state.value.senderEnabled)

        start(ReceiverService::class.java)
        waitFor("the pairing prompt", condition = { ReceiverRuntime.state.value.phase == ReceiverPhase.NEED_PIN })
        ReceiverRuntime.submitPin(SenderRuntime.state.value.pin)
        waitFor("the receiver to connect", condition = { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED })

        val phone = SenderRuntime.state.value
        val tablet = ReceiverRuntime.state.value
        assertEquals(phone.senderId, tablet.senderId)
        assertEquals(1, phone.peers.size)
        assertTrue(phone.peers.single().paired)
        assertTrue(tablet.mockReady)
        assertEquals(setOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER), shadow.registered)

        // The phone's receiver delivers one fix a second; the framework drops anything faster
        // than the request's minimum interval, in Robolectric as on a real device.
        val baseNs = SystemClock.elapsedRealtimeNanos()
        val baseMs = System.currentTimeMillis()
        repeat(FIXES) { index ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            shadowOf(locationManager).simulateLocation(phoneFix(index, baseMs + index * 1_000, baseNs + (index + 1) * NANOS_PER_SECOND))
        }
        waitFor("the fixes to reach the tablet", condition = { ReceiverRuntime.state.value.injectedFixes >= FIXES && shadow.injected.size >= FIXES })

        // The tablet shows exactly the phone's last position.
        val last = ReceiverRuntime.state.value.lastFix
        assertNotNull(last)
        assertEquals(31.2304 + (FIXES - 1) * 1e-5, last!!.latitude, 2e-6)
        assertEquals(121.4737 + (FIXES - 1) * 2e-5, last.longitude, 2e-6)
        assertEquals(5f, last.accuracyM, 1e-6f)
        assertEquals(18, last.satellites)
        assertEquals(FIXES.toLong(), ReceiverRuntime.state.value.injectedFixes)
        assertEquals(0L, ReceiverRuntime.state.value.skippedFixes)
        assertEquals(FIXES.toLong(), SenderRuntime.state.value.fixesTotal)

        // ...and they were published on the GPS provider for every app to see.
        assertEquals(FIXES, shadow.injected.size)
        shadow.injected.forEachIndexed { index, location ->
            assertEquals(LocationManager.GPS_PROVIDER, location.provider)
            assertEquals(31.2304 + index * 1e-5, location.latitude, 2e-6)
            assertEquals(18, location.extras?.getInt("satellites"))
        }
        // ...and the framework handed them to a listener that is not this app, in order.
        assertEquals(FIXES, seenByNavigationApp.size)
        seenByNavigationApp.forEachIndexed { index, location ->
            assertEquals(LocationManager.GPS_PROVIDER, location.provider)
            assertEquals(31.2304 + index * 1e-5, location.latitude, 2e-6)
        }

        // Both sides remember the pairing, so the next connection needs no code.
        val store = PrefsPairingStore(app)
        assertEquals(1, store.receivers().size)
        assertEquals(1, store.senders().size)
        assertEquals("127.0.0.1:$port", store.lastTarget)
        assertEquals(phone.senderId, store.lastSenderId)

        // Stopping the phone is noticed by the tablet, which goes back to searching.
        stop(SenderService::class.java)
        waitFor("the sender to stop") { !SenderRuntime.state.value.running }
        waitFor("the tablet to notice the phone stopped", condition = { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTING })
        assertFalse(AppSettings.state.value.senderEnabled)
        assertTrue(AppSettings.state.value.receiverEnabled)
    }

    @Test
    fun aSecondConnectionNeedsNoPairingCode() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }

        start(ReceiverService::class.java)
        waitFor("the pairing prompt") { ReceiverRuntime.state.value.phase == ReceiverPhase.NEED_PIN }
        ReceiverRuntime.submitPin(SenderRuntime.state.value.pin)
        waitFor("the receiver to connect") { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED }
        stop(ReceiverService::class.java)
        waitFor("the receiver to stop") { !ReceiverRuntime.state.value.running }

        // Nobody answers a prompt this time: reaching CONNECTED proves the token was accepted.
        start(ReceiverService::class.java)
        waitFor("the receiver to reconnect") { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED }
        assertEquals(1, SenderRuntime.state.value.peers.size)
        assertEquals(1, PrefsPairingStore(app).senders().size)
    }

    @Test
    fun aWrongPairingCodeIsRejectedAndCanThenBeCorrected() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        start(ReceiverService::class.java)
        waitFor("the pairing prompt") { ReceiverRuntime.state.value.phase == ReceiverPhase.NEED_PIN }

        ReceiverRuntime.submitPin("000000".takeIf { it != SenderRuntime.state.value.pin } ?: "111111")
        waitFor("the phone to reject the code") { ReceiverRuntime.state.value.phase == ReceiverPhase.NEED_PIN && ReceiverRuntime.state.value.pinError }
        assertEquals(1, ReceiverRuntime.state.value.pinAttempt)
        assertTrue(SenderRuntime.state.value.peers.isEmpty())

        ReceiverRuntime.submitPin(SenderRuntime.state.value.pin)
        waitFor("the receiver to connect") { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED }
        assertEquals(1, SenderRuntime.state.value.peers.size)
    }

    @Test
    fun theSenderRefusesToStartWithoutPreciseLocation() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        start(SenderService::class.java)
        waitFor("the sender to report the missing permission") { SenderRuntime.state.value.error != null }

        assertFalse(SenderRuntime.state.value.running)
        assertFalse(SenderRuntime.state.value.tcpListening)
        assertFalse(AppSettings.state.value.senderEnabled)
    }

    override fun diagnostics(): String = "mock providers registered=${shadow.registered} injected=${shadow.injected.size}"

    private fun start(service: Class<out Service>) = command(service, Actions.START)

    private fun stop(service: Class<out Service>) = command(service, Actions.STOP)

    /** Delivers a start command the way the system would, creating the service on first use. */
    @Suppress("DEPRECATION") // handing a running service another intent has no replacement API
    private fun command(service: Class<out Service>, action: String) {
        val intent = Intent(app, service).setAction(action)
        val controller = controllers[service]
            ?: Robolectric.buildService(service, intent).create().also { controllers[service] = it }
        controller.withIntent(intent).startCommand(0, ++startId)
        idleMain()
    }

    /** A fix as the phone's GPS engine would hand it over, measured at [utcMs] / [elapsedNs]. */
    private fun phoneFix(index: Int, utcMs: Long, elapsedNs: Long) = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = 31.2304 + index * 1e-5
        longitude = 121.4737 + index * 2e-5
        accuracy = 5f
        altitude = 10.0
        speed = 12f
        bearing = 90f
        time = utcMs
        elapsedRealtimeNanos = elapsedNs
        extras = Bundle().apply { putInt("satellites", 18) }
    }

    private companion object {
        const val FIXES = 5
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

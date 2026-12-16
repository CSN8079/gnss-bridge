package io.github.csn8079.gnssbridge

import android.Manifest
import android.app.Service
import android.content.Intent
import android.location.LocationManager
import android.os.PowerManager
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.platform.Actions
import io.github.csn8079.gnssbridge.platform.Notifications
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
import org.robolectric.android.controller.ServiceController

/**
 * Two things the first real-device round taught, after the user found the sender still streaming
 * with its notification up after "closing" it, and the battery dropping fast:
 *
 * - every way a person closes something stops the role for good: the button, the notification's
 *   own action, swiping the notification away, and swiping the app out of the recent-apps screen;
 * - the expensive parts run only while they are needed: GPS only when a receiver listens or the
 *   screen is on, the wake lock and the Wi-Fi lock only while a stream is flowing.
 */
@org.robolectric.annotation.Config(sdk = [34], shadows = [ShadowMockLocationManager::class])
class PowerAndStopTest : RobolectricCase() {
    private val locationManager: LocationManager get() = app.getSystemService(LocationManager::class.java)
    private val powerManager: PowerManager get() = app.getSystemService(PowerManager::class.java)
    private val port: Int = java.net.ServerSocket(0).use { it.localPort }
    private val controllers = HashMap<Class<out Service>, ServiceController<out Service>>()
    private var startId = 0

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(locationManager).setLocationEnabled(true)
        shadowOf(powerManager).setIsInteractive(true)
        AppSettings.update {
            it.copy(
                tcpPort = port,
                connectMode = ConnectMode.MANUAL,
                manualTarget = "127.0.0.1:$port",
                senderKeepAwake = true,
                receiverKeepAwake = true,
                senderForwardNmea = false,
                senderIncludeNetwork = false,
            )
        }
    }

    @After
    fun tearDown() {
        for (service in listOf(SenderService::class.java, ReceiverService::class.java)) {
            if (controllers.containsKey(service)) command(service, Actions.STOP)
        }
        waitFor("both services to stop") { !SenderRuntime.state.value.running && !ReceiverRuntime.state.value.running }
        controllers.values.forEach { it.destroy() }
        controllers.clear()
    }

    @Test
    fun dismissingTheNotificationStopsTheSender() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }

        // What the system starts when the user swipes the notification away.
        val notification = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(Notifications.ID_SENDER)
        assertNotNull(notification)
        val dismissal = shadowOf(notification!!.deleteIntent).savedIntent
        assertEquals(Actions.STOP, dismissal.action)
        assertEquals(SenderService::class.java.name, dismissal.component?.className)
        command(SenderService::class.java, dismissal.action!!)

        waitFor("the sender to stop") { !SenderRuntime.state.value.running }
        assertEquals("and its notification is gone", false, Notifications.isShown(app, Notifications.ID_SENDER))
    }

    @Test
    fun swipingTheAppAwayStopsBothRoles() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        start(ReceiverService::class.java)
        waitFor("the receiver to run") { ReceiverRuntime.state.value.running }

        controllers.getValue(SenderService::class.java).get().onTaskRemoved(null)
        controllers.getValue(ReceiverService::class.java).get().onTaskRemoved(null)

        waitFor("both roles to stop") { !SenderRuntime.state.value.running && !ReceiverRuntime.state.value.running }
        assertFalse(AppSettings.state.value.senderEnabled)
        assertFalse(AppSettings.state.value.receiverEnabled)
        assertEquals(false, Notifications.isShown(app, Notifications.ID_SENDER))
        assertEquals(false, Notifications.isShown(app, Notifications.ID_RECEIVER))
    }

    @Test
    fun locksAreHeldOnlyWhileAReceiverStreams() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        start(ReceiverService::class.java)
        waitFor("the receiver to run") { ReceiverRuntime.state.value.running }
        assertEquals("nobody is streaming yet", false to false, sender().holdingLocks())
        assertEquals(false to false, receiver().holdingLocks())

        pair()
        waitFor("the sender to hold its locks") { sender().holdingLocks().first }
        assertEquals(true to true, sender().holdingLocks())
        waitFor("the receiver to hold its locks") { receiver().holdingLocks().first }
        assertEquals(true to true, receiver().holdingLocks())

        stop(ReceiverService::class.java)
        waitFor("the sender to let go") { !sender().holdingLocks().first }
        assertEquals(false to false, sender().holdingLocks())
    }

    @Test
    fun gpsStandsDownWhenNobodyListensAndTheScreenIsOff() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        assertEquals("the screen is on, so the app may be showing satellites", true, gpsListeners() > 0)

        screen(false)
        waitFor("GPS to stand down") { gpsListeners() == 0 }

        screen(true)
        waitFor("GPS to come back with the screen") { gpsListeners() > 0 }
        screen(false)
        waitFor("GPS to stand down again") { gpsListeners() == 0 }

        // A tablet connecting in the night must wake GPS up, or it would never see a fix.
        start(ReceiverService::class.java)
        pair()
        waitFor("GPS to come back for the tablet") { gpsListeners() > 0 }

        val before = ReceiverRuntime.state.value.injectedFixes
        shadowOf(locationManager).simulateLocation(
            android.location.Location(LocationManager.GPS_PROVIDER).apply {
                latitude = 31.2304
                longitude = 121.4737
                accuracy = 5f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
            },
        )
        waitFor("a fix to reach the tablet with the screen off") { ReceiverRuntime.state.value.injectedFixes > before }
    }

    @Test
    fun aSenderThatIsMerelyWaitingLetsThePhoneSleep() {
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        // Give any ticker that would still take the locks time to run.
        Thread.sleep(2_500)
        idleMain()

        assertEquals(false to false, sender().holdingLocks())
    }

    private fun sender(): SenderService = controllers.getValue(SenderService::class.java).get() as SenderService

    private fun receiver(): ReceiverService = controllers.getValue(ReceiverService::class.java).get() as ReceiverService

    private fun gpsListeners(): Int = shadowOf(locationManager).requestLocationUpdateListeners.size

    private fun screen(on: Boolean) {
        shadowOf(powerManager).setIsInteractive(on)
        app.sendBroadcast(Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        idleMain()
    }

    private fun pair() {
        waitFor("the pairing prompt") { ReceiverRuntime.state.value.phase == ReceiverPhase.NEED_PIN }
        ReceiverRuntime.submitPin(SenderRuntime.state.value.pin)
        waitFor("the receiver to connect") { ReceiverRuntime.state.value.phase == ReceiverPhase.CONNECTED }
    }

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
}

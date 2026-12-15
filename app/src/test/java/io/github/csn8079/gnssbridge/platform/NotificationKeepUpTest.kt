package io.github.csn8079.gnssbridge.platform

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.location.LocationManager
import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.receiver.ReceiverService
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.sender.SenderService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.net.ServerSocket

/**
 * The status notification is the only sign outside the app that a role is running, and some
 * systems let it be cleared like any other. The roles' services look once per tick and put it
 * back; here the user's swipe is a cancel.
 */
class NotificationKeepUpTest : RobolectricCase() {
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val controllers = HashMap<Class<out Service>, ServiceController<out Service>>()
    private val port: Int = ServerSocket(0).use { it.localPort }
    private var startId = 0

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        for (service in listOf(SenderService::class.java, ReceiverService::class.java)) {
            if (controllers.containsKey(service)) command(service, Actions.STOP)
        }
        waitFor("both services to stop") { !SenderRuntime.state.value.running && !ReceiverRuntime.state.value.running }
        controllers.values.forEach { it.destroy() } // runs onDestroy, as the system would after stopSelf()
        controllers.clear()
    }

    @Test
    fun isShownSaysWhetherTheStatusIsOnScreen() {
        Notifications.createChannels(app)
        manager.notify(Notifications.ID_RECEIVER, Notifications.receiver(app, "searching"))

        assertEquals(true, Notifications.isShown(app, Notifications.ID_RECEIVER))
        assertFalse("the sender's status is another notification", Notifications.isShown(app, Notifications.ID_SENDER) == true)

        // What the user's swipe amounts to.
        manager.cancel(Notifications.ID_RECEIVER)

        assertEquals(false, Notifications.isShown(app, Notifications.ID_RECEIVER))
    }

    @Test
    fun isShownGivesUpWhenTheUserSwitchedNotificationsOff() {
        Notifications.createChannels(app)
        manager.notify(Notifications.ID_RECEIVER, Notifications.receiver(app, "searching"))
        shadowOf(manager).setNotificationsEnabled(false)

        // Null, not false: there is nothing to put back, so the roles do not keep trying.
        assertNull(Notifications.isShown(app, Notifications.ID_RECEIVER))
    }

    @Test
    fun isShownGivesUpWhenTheChannelIsSilenced() {
        manager.createNotificationChannel(NotificationChannel(Notifications.CHANNEL_SERVICE, "status", NotificationManager.IMPORTANCE_NONE))

        assertNull(Notifications.isShown(app, Notifications.ID_RECEIVER))
    }

    @Test
    fun theReceiverPutsItsStatusBackAfterItWasCleared() {
        // No phone to find; the status then simply says that it is looking.
        AppSettings.update { it.copy(connectMode = ConnectMode.MANUAL, manualTarget = "127.0.0.1:9") }
        start(ReceiverService::class.java)
        waitFor("the receiver to show its status") { shown(Notifications.ID_RECEIVER) }
        // The first connection cycle rewrites the status once without logging; a cancel landing
        // between its look and its post would be undone by it without a trace, so let it finish.
        waitFor("the first connection cycle") { DiagLog.dump().contains("no sender found") }

        manager.cancel(Notifications.ID_RECEIVER)
        assertEquals(false, shown(Notifications.ID_RECEIVER))

        // The ticker looks once a second.
        waitFor("the status to come back") { shown(Notifications.ID_RECEIVER) }
        assertTrue(DiagLog.dump(), DiagLog.dump().contains("status notification was cleared; showing it again"))
    }

    @Test
    fun theSenderPutsItsStatusBackAfterItWasCleared() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        // A port of our own: the default one may be forwarded to an emulator on the developer's machine.
        AppSettings.update { it.copy(tcpPort = port, senderKeepAwake = false, senderForwardNmea = false, senderIncludeNetwork = false) }
        start(SenderService::class.java)
        waitFor("the sender to listen") { SenderRuntime.state.value.tcpListening }
        waitFor("the sender to show its status") { shown(Notifications.ID_SENDER) }
        // Same as for the receiver: the first tick rewrites the status once. The addresses are its work.
        waitFor("the sender's first tick") { SenderRuntime.state.value.addresses.isNotEmpty() }

        manager.cancel(Notifications.ID_SENDER)
        assertEquals(false, shown(Notifications.ID_SENDER))

        // The ticker looks every two seconds.
        waitFor("the status to come back") { shown(Notifications.ID_SENDER) }
        assertTrue(DiagLog.dump(), DiagLog.dump().contains("status notification was cleared; showing it again"))
    }

    private fun shown(id: Int): Boolean = Notifications.isShown(app, id) == true

    private fun start(service: Class<out Service>) = command(service, Actions.START)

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

package io.github.csn8079.gnssbridge.platform

import android.Manifest
import android.content.Intent
import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.receiver.ReceiverService
import io.github.csn8079.gnssbridge.sender.SenderService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class BootReceiverTest : RobolectricCase() {
    @Test
    fun theManifestSubscribesToBootAndToUpdates() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            assertEquals(listOf(BootReceiver::class.java.name), receiversFor(action))
        }
    }

    @Test
    fun anUpdateBringsBackWhatWasRunning() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        AppSettings.update { it.copy(senderEnabled = true, receiverEnabled = true) }

        receive(Intent.ACTION_MY_PACKAGE_REPLACED)

        assertEquals(listOf(SenderService::class.java.name, ReceiverService::class.java.name), startedServices())
    }

    @Test
    fun anUpdateLeavesStoppedRolesAlone() {
        receive(Intent.ACTION_MY_PACKAGE_REPLACED)

        assertEquals(emptyList<String>(), startedServices())
    }

    @Test
    fun afterBootOnlyRolesWithAutostartComeBack() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        AppSettings.update { it.copy(senderEnabled = true, receiverEnabled = true, receiverAutostart = true) }

        receive(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(listOf(ReceiverService::class.java.name), startedServices())
        val prefs = AppSettings.state.value
        assertFalse("the sender does not come back, so it is no longer marked as wanted", prefs.senderEnabled)
        assertTrue(prefs.receiverEnabled)
    }

    @Test
    fun otherBroadcastsChangeNothing() {
        AppSettings.update { it.copy(senderEnabled = true, receiverEnabled = true) }

        receive(Intent.ACTION_TIME_TICK)

        assertNull(shadowOf(app).peekNextStartedService())
        assertTrue(AppSettings.state.value.senderEnabled)
    }

    /** Robolectric does not hand broadcasts to manifest-declared receivers, so the receiver is called directly. */
    private fun receive(action: String) = BootReceiver().onReceive(app, Intent(action))

    private fun receiversFor(action: String): List<String> =
        app.packageManager.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), 0).map { it.activityInfo.name }

    /** Component names of the services started since the app came up. */
    private fun startedServices(): List<String> {
        val names = ArrayList<String>()
        while (true) names += shadowOf(app).nextStartedService?.component?.className ?: break
        return names
    }
}

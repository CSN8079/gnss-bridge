package io.github.csn8079.gnssbridge.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime

/**
 * Restarts the roles the user left running when the device reboots, if they opted in.
 *
 * Android 14+ refuses some foreground-service starts from this broadcast; the services
 * handle that by stopping quietly, in which case opening the app is enough to resume.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        AppSettings.init(app)
        val prefs = AppSettings.state.value
        if (prefs.senderAutostart && prefs.senderEnabled && Perms.hasFineLocation(app)) SenderRuntime.start(app)
        if (prefs.receiverAutostart && prefs.receiverEnabled) ReceiverRuntime.start(app)
    }
}

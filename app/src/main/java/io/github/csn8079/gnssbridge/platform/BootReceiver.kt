package io.github.csn8079.gnssbridge.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime

/**
 * Restarts the roles the user left running after the device reboots, if they opted in, and after
 * the app itself was replaced by an update, which kills the process without Android restarting
 * its sticky services.
 *
 * Android 14+ refuses some foreground-service starts from a boot broadcast; the services
 * handle that by stopping quietly, in which case opening the app is enough to resume.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val afterBoot = intent.action == Intent.ACTION_BOOT_COMPLETED
        if (!afterBoot && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        AppSettings.init(app)
        if (afterBoot) {
            // Roles that do not come back are no longer wanted; the flags keep meaning "running".
            AppSettings.update {
                it.copy(
                    senderEnabled = it.senderEnabled && it.senderAutostart,
                    receiverEnabled = it.receiverEnabled && it.receiverAutostart,
                )
            }
        }
        val prefs = AppSettings.state.value
        if (prefs.senderEnabled && Perms.hasFineLocation(app)) SenderRuntime.start(app)
        if (prefs.receiverEnabled) ReceiverRuntime.start(app)
    }
}

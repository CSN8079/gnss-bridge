package io.github.csn8079.gnssbridge

import android.app.Application
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.platform.Notifications

class GnssBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        Notifications.createChannels(this)
    }
}

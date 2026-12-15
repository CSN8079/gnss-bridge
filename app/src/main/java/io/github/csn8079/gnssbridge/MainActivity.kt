package io.github.csn8079.gnssbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.ui.theme.GnssBridgeTheme
import io.github.csn8079.gnssbridge.ui.MainScreen

/** The single activity; everything else lives in foreground services that outlive it. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The "paired devices" lists come from storage; they must not wait for a role to run.
        SenderRuntime.reloadPairing(this)
        ReceiverRuntime.reloadPairing(this)
        setContent {
            GnssBridgeTheme {
                MainScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A sender started from the background may begin now that the app is visible, and the user
        // may have changed developer options or permissions while we were away.
        SenderRuntime.resumeIfNeeded(this)
        SenderRuntime.refresh(this)
        ReceiverRuntime.refresh(this)
    }
}

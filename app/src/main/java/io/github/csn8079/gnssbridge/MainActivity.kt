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
        setContent {
            GnssBridgeTheme {
                MainScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The user may have changed developer options or permissions while we were away.
        SenderRuntime.refresh(this)
        ReceiverRuntime.refresh(this)
    }
}

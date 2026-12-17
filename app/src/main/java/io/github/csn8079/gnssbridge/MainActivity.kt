package io.github.csn8079.gnssbridge

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.ui.theme.GnssBridgeTheme
import io.github.csn8079.gnssbridge.ui.MainScreen

/** The single activity; everything else lives in foreground services that outlive it. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        // The app can be darker or lighter than the system, so the status and navigation bar icons
        // follow the palette in use rather than the system setting.
        // The app can be darker or lighter than the system, so the status and navigation bar icons
        // follow the palette in use rather than the system setting.
        applySystemBars(AppSettings.state.value.themeMode.isDark(systemDark))
        // The "paired devices" lists come from storage; they must not wait for a role to run.
        SenderRuntime.reloadPairing(this)
        ReceiverRuntime.reloadPairing(this)
        setContent {
            val prefs by AppSettings.state.collectAsStateWithLifecycle()
            val dark = prefs.themeMode.isDark(isSystemInDarkTheme())
            // Applied again on every change: the framework re-derives the icon colours from the
            // theme each time insets arrive, so setting them once is not enough.
            LaunchedEffect(dark) { applySystemBars(dark) }
            GnssBridgeTheme(darkTheme = dark) {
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

    /** Transparent bars with light icons on the dark palette and dark icons on the light one. */
    private fun applySystemBars(dark: Boolean) {
        enableEdgeToEdge(
            SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
            SystemBarStyle.auto(NAV_BAR_LIGHT, NAV_BAR_DARK) { dark },
        )
    }

    private companion object {
        // Android draws its own contrast scrim behind gesture navigation; these matter for 3-button bars.
        val NAV_BAR_LIGHT = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val NAV_BAR_DARK = Color.argb(0xe6, 0x00, 0x00, 0x00)
    }
}

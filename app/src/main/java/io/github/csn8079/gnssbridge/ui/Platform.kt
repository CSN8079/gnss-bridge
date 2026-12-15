package io.github.csn8079.gnssbridge.ui

import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.net.BtProfile
import io.github.csn8079.gnssbridge.platform.Perms

/** Everything the UI checks before letting a role start; re-read whenever the activity resumes. */
class PermissionSnapshot(context: Context) {
    val fineLocation = Perms.hasFineLocation(context)
    val coarseLocation = Perms.hasCoarseLocation(context)

    /** False when the user chose "approximate" only, which hides the GPS provider. */
    val preciseLocation = Perms.isPreciseLocationAllowed(context)
    val notifications = Perms.hasNotifications(context)
    val bluetooth = Perms.hasBluetooth(context)

    /** Location "allow all the time"; what a sender needs to start or keep running in the background. */
    val backgroundLocation = Perms.hasBackgroundLocation(context)

    /** False where "nearby devices" is granted only while the app is in the foreground, as HyperOS allows. */
    val bluetoothAlways = Perms.hasBackgroundBluetooth(context)

    val camera = Perms.hasCamera(context)
    val locationEnabled = try {
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled != false
    } catch (_: Exception) {
        true
    }

    /** Null when the platform does not expose the setting. */
    val mockAppSelected = Perms.isSelectedMockLocationApp(context)
}

@Composable
fun rememberPermissionSnapshot(): PermissionSnapshot {
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    // Permission dialogs and settings pages are other activities, so resuming is the right trigger.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    return remember(resumes) { PermissionSnapshot(context.applicationContext) }
}

/**
 * Whether the Bluetooth adapter is switched on. Read again whenever the app comes back and
 * whenever the adapter itself is switched, e.g. from the quick settings panel, which does not
 * pause the app: a remark that Bluetooth is off must go away the moment it is on again.
 */
@Composable
fun rememberBluetoothOn(granted: Boolean): Boolean {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    var switches by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                switches++
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return remember(permissions, switches, granted) { granted && BtProfile.adapter(context)?.isEnabled == true }
}

/** Returns a function that opens the system permission dialog for the given permissions. */
@Composable
fun rememberPermissionRequester(): (Array<String>) -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    return launcher::launch
}

/** Deep links into system settings, each with a fallback if the ROM moved the page. */
object SystemScreens {
    fun openAppDetails(context: Context) = launch(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))

    fun openDeveloperOptions(context: Context) = launch(context, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))

    fun openLocationSettings(context: Context) = launch(context, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))

    fun openWirelessSettings(context: Context) = launch(context, Intent(Settings.ACTION_WIRELESS_SETTINGS))

    fun openBluetoothSettings(context: Context) = launch(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

    private fun launch(context: Context, intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.toast_no_settings_page, Toast.LENGTH_SHORT).show()
        }
    }
}

/** Puts text on the clipboard and tells the user so. */
fun copyToClipboard(context: Context, text: String, label: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    // Android 13+ already shows its own confirmation for clipboard writes.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }
}

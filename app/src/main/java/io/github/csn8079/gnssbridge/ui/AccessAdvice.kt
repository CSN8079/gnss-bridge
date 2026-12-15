package io.github.csn8079.gnssbridge.ui

import android.Manifest
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.csn8079.gnssbridge.R

/**
 * Two permissions have to be widened by hand in the system's app settings before the roles keep
 * working with the screen off. Neither can be had from an ordinary permission dialog on every
 * system, so the app explains where the setting is and opens the app's page.
 *
 * Location "allow all the time" is what Android asks for; "nearby devices" only knows a
 * foreground-only variant on some systems (HyperOS among them), where it breaks Bluetooth in
 * the background just the same.
 */

/** The location check, in the style of the home screen's checklist. */
@Composable
fun AlwaysAllowLocationRow() {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    val ok = permissions.backgroundLocation
    StatusRow(
        ok = ok,
        text = stringResource(R.string.perm_location_always),
        hint = stringResource(if (ok) R.string.perm_location_always_ok else R.string.perm_location_always_hint),
        actionLabel = if (ok) null else stringResource(R.string.action_allow),
        onAction = { SystemScreens.openAppDetails(context) },
    )
}

/**
 * The "nearby devices" check. Shown when [inUse], i.e. a role wants Bluetooth, or once the
 * permission exists at all; a device that never touches Bluetooth is not bothered with it.
 */
@Composable
fun AlwaysAllowBluetoothRow(inUse: Boolean) {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    val requestPermissions = rememberPermissionRequester()
    if (!permissions.bluetooth) {
        if (inUse) {
            StatusRow(
                ok = false,
                text = stringResource(R.string.perm_bluetooth_always),
                hint = stringResource(R.string.perm_bluetooth_missing),
                actionLabel = stringResource(R.string.action_grant),
                onAction = { requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT)) },
            )
        }
        return
    }
    val ok = permissions.bluetoothAlways
    StatusRow(
        ok = ok,
        text = stringResource(R.string.perm_bluetooth_always),
        hint = stringResource(if (ok) R.string.perm_bluetooth_always_ok else R.string.perm_bluetooth_always_hint),
        actionLabel = if (ok) null else stringResource(R.string.action_allow),
        onAction = { SystemScreens.openAppDetails(context) },
    )
}

/** The location advice as a single line with its button, for screens with their own layout. */
@Composable
fun AlwaysAllowLocationHint() {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    // Widening comes after granting: before the first dialog this advice would run ahead of things.
    if (!permissions.fineLocation || permissions.backgroundLocation) return
    HintLine(stringResource(R.string.perm_location_always_hint), stringResource(R.string.action_allow)) {
        SystemScreens.openAppDetails(context)
    }
}

/** The "nearby devices" advice as a single line; only once the permission exists but is narrow. */
@Composable
fun AlwaysAllowBluetoothHint() {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    if (!permissions.bluetooth || permissions.bluetoothAlways) return
    HintLine(stringResource(R.string.perm_bluetooth_always_hint), stringResource(R.string.action_allow)) {
        SystemScreens.openAppDetails(context)
    }
}

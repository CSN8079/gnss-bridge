package io.github.csn8079.gnssbridge.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.platform.Perms
import io.github.csn8079.gnssbridge.sender.SenderPeer
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.sender.SenderState
import io.github.csn8079.gnssbridge.session.TokenStore

/** Phone role: stream the phone's real GNSS position to paired tablets. */
@Composable
fun SenderScreen(reselections: Int = 0) {
    val context = LocalContext.current
    val state by SenderRuntime.state.collectAsStateWithLifecycle()
    val now = rememberClock()
    val permissions = rememberPermissionSnapshot()
    var showQr by rememberSaveable { mutableStateOf(false) }
    var preciseHint by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        when {
            // Declined entirely: the permission checklist on the home tab explains what to do.
            !Perms.hasCoarseLocation(context) -> Unit
            // "Approximate" alone hides the satellites; the hint says so instead of nothing happening.
            !Perms.isPreciseLocationAllowed(context) -> preciseHint = true
            else -> SenderRuntime.start(context)
        }
    }

    val start: () -> Unit = {
        preciseHint = false
        if (permissions.fineLocation) {
            SenderRuntime.start(context)
        } else {
            val wanted = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !permissions.notifications) {
                wanted += Manifest.permission.POST_NOTIFICATIONS
            }
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = rememberTabListState(reselections),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenHeader(stringResource(R.string.sender_title), stringResource(R.string.sender_subtitle)) }
        item { SenderControlCard(state, start, preciseHint) }
        if (state.running) {
            item { SenderPositionCard(state, now) }
            item { SenderConnectionCard(state, showQr, onToggleQr = { showQr = !showQr }) }
        } else {
            item { SenderBeforeStartCard(preciseHint) }
        }
        item { SenderReceiversCard(state) }
    }
}

@Composable
private fun SenderControlCard(state: SenderState, onStart: () -> Unit, preciseHint: Boolean) {
    val context = LocalContext.current
    val phase = when {
        !state.running -> stringResource(R.string.status_stopped)
        !state.locationEnabled -> stringResource(R.string.sender_status_location_off)
        state.lastFix == null -> stringResource(R.string.sender_status_searching)
        state.peers.isEmpty() -> stringResource(R.string.sender_status_waiting)
        else -> pluralStringResource(R.plurals.sender_status_streaming, state.peers.size, state.peers.size)
    }
    val ok: Boolean? = when {
        !state.running -> null
        !state.locationEnabled || state.error != null -> false
        state.peers.isNotEmpty() && state.lastFix != null -> true
        else -> null
    }
    SectionCard(title = stringResource(R.string.section_control)) {
        RoleControl(
            title = DeviceInfo.name(context),
            phaseText = phase,
            ok = ok,
            running = state.running,
            onStart = onStart,
            onStop = { SenderRuntime.stop(context) },
        )
        state.error?.let { ErrorLine(it) }
        if (preciseHint) {
            HintLine(stringResource(R.string.sender_hint_precise), stringResource(R.string.action_fix)) {
                SystemScreens.openAppDetails(context)
            }
        }
        if (state.running) AlwaysAllowLocationHint()
        if (state.running && !state.locationEnabled) {
            HintLine(stringResource(R.string.sender_hint_location_off), stringResource(R.string.action_enable)) {
                SystemScreens.openLocationSettings(context)
            }
        }
    }
}

@Composable
private fun SenderBeforeStartCard(preciseHint: Boolean) {
    val context = LocalContext.current
    SectionCard(title = stringResource(R.string.sender_before_start)) {
        HintLine(stringResource(R.string.sender_tip_hotspot), stringResource(R.string.action_hotspot_settings)) {
            SystemScreens.openWirelessSettings(context)
        }
        HintLine(stringResource(R.string.sender_tip_pair))
        HintLine(stringResource(R.string.sender_tip_battery))
        AlwaysAllowLocationHint()
        if (preciseHint) {
            HintLine(stringResource(R.string.sender_hint_precise), stringResource(R.string.action_fix)) {
                SystemScreens.openAppDetails(context)
            }
        }
    }
}

@Composable
private fun SenderPositionCard(state: SenderState, now: Long) {
    val fix = state.lastFix
    SectionCard(
        title = stringResource(R.string.section_position),
        subtitle = stringResource(R.string.label_updated_with, formatAge(state.fixAgeMs(now))),
    ) {
        if (fix == null) {
            Text(
                stringResource(if (state.gnssActive) R.string.sender_status_searching else R.string.sender_waiting_gnss),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val bearing = fix.bearingDeg?.let { degrees ->
                stringResource(R.string.value_bearing, compassLabel(degrees), degrees.toInt())
            } ?: "—"
            ValueRow(stringResource(R.string.label_latitude), formatCoordinate(fix.latitude), stringResource(R.string.label_longitude), formatCoordinate(fix.longitude))
            ValueRow(
                stringResource(R.string.label_accuracy),
                fix.accuracyM.takeIf { it > 0f }?.let { stringResource(R.string.unit_meters, formatMeters(it)) } ?: "—",
                stringResource(R.string.label_speed),
                stringResource(R.string.unit_kmh, formatKmh(fix.speedMps)),
            )
            ValueRow(
                stringResource(R.string.label_altitude),
                fix.altitudeM?.let { stringResource(R.string.unit_meters, formatMeters(it)) } ?: "—",
                stringResource(R.string.label_bearing),
                bearing,
            )
        }
        ValueRow(
            stringResource(R.string.label_satellites),
            stringResource(R.string.value_satellites, state.satellitesUsed, state.satellitesVisible),
            stringResource(R.string.label_rate),
            stringResource(R.string.value_hz, formatRate(state.fixRateHz)),
        )
        ValueRow(
            stringResource(R.string.label_source),
            fix?.let { sourceLabel(it.source) } ?: "—",
            stringResource(R.string.label_uptime),
            formatDuration(now - state.startedAtMs),
        )
    }
}

@Composable
private fun SenderConnectionCard(state: SenderState, showQr: Boolean, onToggleQr: () -> Unit) {
    val context = LocalContext.current
    val pairingUri = SenderRuntime.pairingUri()
    SectionCard(
        title = stringResource(R.string.section_connection),
        trailing = {
            if (pairingUri != null) {
                TextButton(onClick = onToggleQr) {
                    Text(stringResource(if (showQr) R.string.action_hide_qr else R.string.action_show_qr))
                }
            }
        },
    ) {
        StatusLine(ok = state.tcpListening, status = stringResource(if (state.tcpListening) R.string.status_tcp_listening else R.string.status_tcp_down, state.tcpPort))
        // Discovery is a convenience: a missing UDP socket is not worth a red dot.
        StatusLine(ok = if (state.udpDiscovery) true else null, status = stringResource(if (state.udpDiscovery) R.string.status_udp_on else R.string.status_udp_off))

        Text(stringResource(R.string.label_addresses), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.addresses.isEmpty()) {
            Text(stringResource(R.string.sender_no_address), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            for (address in state.addresses) CopyableRow(address)
        }
        TextButton(onClick = { SystemScreens.openWirelessSettings(context) }) {
            Text(stringResource(R.string.action_hotspot_settings))
        }

        HorizontalDivider()

        BluetoothChannelSwitch(showStatus = true)

        HorizontalDivider()

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.label_pin), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    state.pin.chunked(3).joinToString(" "),
                    style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 2.sp),
                )
            }
            TextButton(onClick = { copyToClipboard(context, state.pin, "pairing code") }) { Text(stringResource(R.string.action_copy)) }
            TextButton(onClick = { SenderRuntime.rotatePin(context) }) { Text(stringResource(R.string.action_change)) }
        }
        Text(stringResource(R.string.sender_pin_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.pairingPausedForMs > 0) {
            HintLine(stringResource(R.string.sender_pairing_paused, (state.pairingPausedForMs + 59_999) / 60_000))
        }

        if (showQr && pairingUri != null) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QrCode(pairingUri)
                Text(
                    stringResource(R.string.qr_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * The switch that lets a tablet reach this phone over Bluetooth. Turning it on asks for "nearby
 * devices" first, without which the channel cannot open at all. What is wrong afterwards shows
 * up under the switch: the service keeps retrying, so Bluetooth being off is only a remark, and
 * once it is on the channel comes up by itself.
 */
@Composable
fun BluetoothChannelSwitch(showStatus: Boolean) {
    val context = LocalContext.current
    val state by SenderRuntime.state.collectAsStateWithLifecycle()
    val prefs by AppSettings.state.collectAsStateWithLifecycle()
    val permissions = rememberPermissionSnapshot()
    var denied by remember { mutableStateOf(false) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            AppSettings.update { it.copy(senderBluetooth = true) }
            SenderRuntime.refresh(context)
        } else {
            denied = true
        }
    }
    SettingSwitch(
        title = stringResource(R.string.setting_bluetooth_channel),
        summary = stringResource(R.string.setting_bluetooth_channel_summary),
        checked = prefs.senderBluetooth,
        onCheckedChange = { on ->
            denied = false
            if (on && !permissions.bluetooth) {
                requestPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                AppSettings.update { it.copy(senderBluetooth = on) }
                SenderRuntime.refresh(context)
            }
        },
    )
    if (denied) {
        HintLine(stringResource(R.string.sender_bt_denied), stringResource(R.string.action_grant)) {
            requestPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }
    if (!prefs.senderBluetooth) return

    val adapterOn = rememberBluetoothOn(permissions.bluetooth)
    if (!permissions.bluetooth) {
        HintLine(stringResource(R.string.perm_bluetooth_missing), stringResource(R.string.action_grant)) {
            requestPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    } else if (!adapterOn) {
        HintLine(stringResource(R.string.bt_off_hint), stringResource(R.string.action_enable)) {
            SystemScreens.openBluetoothSettings(context)
        }
    }
    state.bluetoothError?.let { ErrorLine(it) }
    if (showStatus && state.bluetoothListening) HintLine(stringResource(R.string.status_bluetooth_on))
    AlwaysAllowBluetoothHint()
}

@Composable
private fun SenderReceiversCard(state: SenderState) {
    SectionCard(title = stringResource(R.string.section_receivers)) {
        if (state.peers.isEmpty()) {
            Text(stringResource(R.string.sender_no_receivers), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (peer in state.peers) PeerRow(peer)
        if (state.pairedDevices.isNotEmpty()) {
            HorizontalDivider()
            Text(stringResource(R.string.section_paired), style = MaterialTheme.typography.titleSmall)
            for (device in state.pairedDevices) PairedRow(device)
        }
    }
}

@Composable
private fun PeerRow(peer: SenderPeer) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(peer.name.ifBlank { stringResource(R.string.value_unknown_device) }, style = MaterialTheme.typography.bodyLarge)
            Text(peer.link, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val rtt = if (peer.rttMs >= 0) peer.rttMs.toString() else "—"
            Text(
                stringResource(R.string.peer_detail, rtt, peer.framesSent),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = { SenderRuntime.disconnectPeer(peer.id) }) { Text(stringResource(R.string.action_disconnect)) }
    }
}

@Composable
private fun PairedRow(peer: TokenStore.Peer) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(peer.name.ifBlank { stringResource(R.string.value_unknown_device) }, style = MaterialTheme.typography.bodyLarge)
            Text(peer.id.take(8), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { SenderRuntime.forgetReceiver(context, peer.id) }) { Text(stringResource(R.string.action_forget)) }
    }
}

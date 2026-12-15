package io.github.csn8079.gnssbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.net.BtProfile
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.receiver.ReceiverPhase
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.receiver.ReceiverState
import io.github.csn8079.gnssbridge.session.TokenStore

/** Tablet role: find the phone and publish its position to every app on this device. */
@Composable
fun ReceiverScreen(reselections: Int = 0) {
    val context = LocalContext.current
    val state by ReceiverRuntime.state.collectAsStateWithLifecycle()
    val prefs by AppSettings.state.collectAsStateWithLifecycle()
    val now = rememberClock()
    val permissions = rememberPermissionSnapshot()
    var scanError by remember { mutableStateOf(false) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        val payload = raw?.let(PairingUri::decode)
        if (payload != null) {
            scanError = false
            ReceiverRuntime.pairWith(context, payload)
        } else {
            // A null payload is a cancelled scan; anything else is a code we do not understand.
            scanError = raw != null
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchQrScan(context, scanLauncher::launch)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = rememberTabListState(reselections),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenHeader(stringResource(R.string.receiver_title), stringResource(R.string.receiver_subtitle)) }
        item { ReceiverControlCard(state) }
        item { MockStatusCard(state) }
        item {
            ReceiverConnectionCard(
                state = state,
                prefs = prefs,
                now = now,
                scanError = scanError,
                onScan = {
                    if (permissions.camera) launchQrScan(context, scanLauncher::launch) else cameraLauncher.launch(Manifest.permission.CAMERA)
                },
            )
        }
        if (state.phase == ReceiverPhase.CONNECTED) {
            item { ReceiverPositionCard(state, now) }
        }
        item { ReceiverPairedCard(state) }
    }
}

private fun launchQrScan(context: android.content.Context, launch: (ScanOptions) -> Unit) {
    launch(
        ScanOptions()
            .setDesiredBarcodeFormats(BarcodeFormat.QR_CODE.name)
            .setPrompt(context.getString(R.string.scan_prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
            .setBarcodeImageEnabled(false),
    )
}

@Composable
private fun ReceiverControlCard(state: ReceiverState) {
    val context = LocalContext.current
    val verdict = receiverVerdict(state)
    SectionCard(title = stringResource(R.string.section_control)) {
        RoleControl(
            title = DeviceInfo.name(context),
            phaseText = verdict.first,
            ok = verdict.second,
            running = state.running,
            onStart = { ReceiverRuntime.start(context) },
            onStop = { ReceiverRuntime.stop(context) },
        )
        if (state.running && state.phase == ReceiverPhase.CONNECTING) {
            state.progress?.let { HintLine(stringResource(R.string.receiver_trying, describeTarget(it))) }
            // Being allowed to inject is not the same as injecting; nothing reaches other apps yet.
            HintLine(stringResource(R.string.receiver_hint_not_linked))
        }
    }
}

@Composable
private fun MockStatusCard(state: ReceiverState) {
    val context = LocalContext.current
    val ready = state.mockReady
    val streaming = state.phase == ReceiverPhase.CONNECTED
    SectionCard(
        title = stringResource(R.string.section_mock),
        trailing = {
            if (!ready) TextButton(onClick = { ReceiverRuntime.refresh(context) }) { Text(stringResource(R.string.action_recheck)) }
        },
    ) {
        if (ready) {
            val names = state.mockProviders.filter { it.registered }.joinToString(", ") { it.name }
            // Neutral while nothing is connected: the grant alone puts no position anywhere.
            StatusLine(ok = if (streaming) true else null, status = stringResource(if (streaming) R.string.mock_ready_active else R.string.mock_ready, names))
            if (!streaming) HintLine(stringResource(R.string.mock_ready_no_link))
        } else {
            StatusLine(false, stringResource(R.string.mock_not_ready))
            HintLine(stringResource(R.string.mock_step_developer_options), stringResource(R.string.action_open)) {
                SystemScreens.openDeveloperOptions(context)
            }
            HintLine(stringResource(R.string.mock_step_select))
            Text(stringResource(R.string.mock_step_adb), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            CopyableRow("adb shell appops set ${context.packageName} android:mock_location allow")
            state.mockError?.let { ErrorLine(it) }
        }
        if (!state.systemLocationEnabled) {
            HintLine(stringResource(R.string.receiver_hint_location_switch), stringResource(R.string.action_enable)) {
                SystemScreens.openLocationSettings(context)
            }
        }
    }
}

/**
 * How this device reaches the phone, one way at a time. "Auto" needs neither an address nor a
 * scan; "Bluetooth" needs only the phone picked from the devices paired in system settings. The
 * address belongs to "Manual address" alone, so choosing Bluetooth never asks for it.
 */
@Composable
private fun ReceiverConnectionCard(
    state: ReceiverState,
    prefs: Prefs,
    now: Long,
    scanError: Boolean,
    onScan: () -> Unit,
) {
    val context = LocalContext.current
    val permissions = rememberPermissionSnapshot()
    var showPicker by rememberSaveable { mutableStateOf(false) }
    // Declining the permission simply keeps the snapshot false; the user can try again.
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showPicker = true
    }
    if (showPicker) {
        BluetoothPickerDialog(
            onDismiss = { showPicker = false },
            onPick = { address ->
                showPicker = false
                AppSettings.update { it.copy(bluetoothAddress = address) }
                ReceiverRuntime.refresh(context)
            },
        )
    }
    SectionCard(title = stringResource(R.string.section_link)) {
        LinkStatus(state, prefs, permissions, now, onRequestBluetooth = { bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) })

        HorizontalDivider()

        SettingChoice(
            title = stringResource(R.string.setting_connect_mode),
            summary = stringResource(modeSummary(prefs.connectMode)),
            options = listOf(
                ConnectMode.AUTO to stringResource(R.string.mode_auto),
                ConnectMode.BLUETOOTH to stringResource(R.string.mode_bluetooth),
                ConnectMode.MANUAL to stringResource(R.string.mode_manual),
            ),
            selected = prefs.connectMode,
            onSelect = { mode -> AppSettings.update { it.copy(connectMode = mode) } },
        )

        when (prefs.connectMode) {
            ConnectMode.AUTO -> {
                OutlinedButton(onClick = onScan) { Text(stringResource(R.string.action_scan)) }
                Text(stringResource(R.string.receiver_scan_tip), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (prefs.manualTarget.isNotBlank()) {
                    HintLine(stringResource(R.string.receiver_scan_remembered, prefs.manualTarget), stringResource(R.string.action_forget_address)) {
                        AppSettings.update { it.copy(manualTarget = "") }
                        ReceiverRuntime.refresh(context)
                    }
                }
            }

            ConnectMode.BLUETOOTH -> {
                val adapterOn = rememberBluetoothOn(permissions.bluetooth)
                val facts = remember(permissions, prefs.bluetoothAddress, adapterOn) {
                    bluetoothFacts(context, prefs.bluetoothAddress, permissions.bluetooth, adapterOn)
                }
                if (facts.pickedName == null) {
                    HintLine(stringResource(R.string.setting_bluetooth_hint))
                } else {
                    ValueRow(stringResource(R.string.setting_bluetooth), facts.pickedName, stringResource(R.string.mode_bluetooth), prefs.bluetoothAddress)
                }
                OutlinedButton(
                    onClick = { if (permissions.bluetooth) showPicker = true else bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                    enabled = !permissions.bluetooth || facts.adapterOn,
                ) { Text(stringResource(R.string.action_pick_bluetooth)) }
                if (permissions.bluetooth && !facts.adapterOn) {
                    HintLine(stringResource(R.string.bt_off_hint), stringResource(R.string.action_enable)) { SystemScreens.openBluetoothSettings(context) }
                }
                HintLine(stringResource(R.string.receiver_bt_hint))
                AlwaysAllowBluetoothHint()
            }

            ConnectMode.MANUAL -> {
                var address by rememberSaveable(prefs.manualTarget) { mutableStateOf(prefs.manualTarget) }
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_manual_target)) },
                    supportingText = { Text(stringResource(R.string.setting_manual_target_hint)) },
                    isError = address.isNotBlank() && !address.contains(":"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (ReceiverRuntime.setManualTarget(address) != null) {
                                ReceiverRuntime.refresh(context)
                            }
                        },
                        enabled = address.isNotBlank(),
                    ) { Text(stringResource(R.string.action_save_address)) }
                    OutlinedButton(onClick = onScan) { Text(stringResource(R.string.action_scan)) }
                }
            }
        }

        if (scanError) ErrorLine(stringResource(R.string.scan_invalid))
    }
}

/** What the phone's end of the link looks like right now, by connection mode. */
@Composable
private fun LinkStatus(state: ReceiverState, prefs: Prefs, permissions: PermissionSnapshot, now: Long, onRequestBluetooth: () -> Unit) {
    val context = LocalContext.current
    when (state.phase) {
        ReceiverPhase.IDLE -> HintLine(stringResource(R.string.receiver_hint_start))

        ReceiverPhase.NEED_PIN, ReceiverPhase.PAIRING -> HintLine(stringResource(R.string.receiver_hint_pin))

        ReceiverPhase.CONNECTED -> {
            ValueRow(stringResource(R.string.label_phone), state.senderName, stringResource(R.string.label_transport), state.transport)
            ValueRow(
                stringResource(R.string.label_rtt),
                if (state.rttMs >= 0) stringResource(R.string.value_ms, state.rttMs.toInt()) else "—",
                stringResource(R.string.label_rate),
                stringResource(R.string.value_hz, formatRate(state.fixRateHz)),
            )
            ValueRow(
                stringResource(R.string.label_injected),
                state.injectedFixes.toString(),
                stringResource(R.string.label_connected_for),
                formatDuration(state.connectedForMs(now)),
            )
            if (state.skippedFixes > 0 && !state.mockReady) {
                HintLine(stringResource(R.string.receiver_hint_not_injected, state.skippedFixes))
            }
        }

        ReceiverPhase.CONNECTING -> {
            when (prefs.connectMode) {
                // Each way of reaching the phone fails for its own reasons, so the advice differs.
                ConnectMode.AUTO -> {
                    state.error?.let { HintLine(it) }
                    HintLine(stringResource(R.string.receiver_hint_hotspot))
                }

                ConnectMode.MANUAL -> {
                    state.error?.let { HintLine(it) }
                    HintLine(stringResource(R.string.receiver_hint_manual))
                }

                ConnectMode.BLUETOOTH -> {
                    val adapterOn = rememberBluetoothOn(permissions.bluetooth)
                    val failing = state.error != null
                    when {
                        !permissions.bluetooth -> ErrorLine(stringResource(R.string.receiver_bt_no_permission), stringResource(R.string.action_grant), onRequestBluetooth)

                        !adapterOn -> ErrorLine(stringResource(R.string.receiver_bt_off), stringResource(R.string.action_enable)) {
                            SystemScreens.openBluetoothSettings(context)
                        }

                        prefs.bluetoothAddress.isBlank() -> HintLine(stringResource(R.string.receiver_bt_no_device))

                        failing -> ErrorLine(stringResource(R.string.receiver_bt_unreachable))
                    }
                }
            }
            state.progress?.let { HintLine(stringResource(R.string.receiver_trying, describeTarget(it))) }
        }
    }
}

private fun modeSummary(mode: ConnectMode): Int = when (mode) {
    ConnectMode.AUTO -> R.string.mode_auto_summary
    ConnectMode.BLUETOOTH -> R.string.mode_bluetooth_summary
    ConnectMode.MANUAL -> R.string.mode_manual_summary
}

/** The connector's short notes on what it is trying, in words: "gateway 10.0.2.2", "bluetooth". */
@Composable
private fun describeTarget(note: String): String = when {
    note == "bluetooth" -> stringResource(R.string.mode_bluetooth)
    note.startsWith("gateway ") -> stringResource(R.string.receiver_trying_gateway, note.removePrefix("gateway "))
    note.startsWith("discovered ") -> note.removePrefix("discovered ").replaceFirst(" at ", " · ")
    // "QR", "last" and "manual" all just name an address.
    else -> note.substringAfter(' ')
}

/** What is known about Bluetooth right now; the names need the permission to be read. */
private class BluetoothFacts(val adapterOn: Boolean, val pickedName: String?)

private fun bluetoothFacts(context: android.content.Context, address: String, granted: Boolean, adapterOn: Boolean): BluetoothFacts {
    val adapter = if (granted) BtProfile.adapter(context) else null
    val name = if (adapter == null || address.isBlank()) {
        null
    } else {
        try {
            adapter.getRemoteDevice(address)?.name
        } catch (_: SecurityException) {
            null
        }
    }
    return BluetoothFacts(adapterOn = adapterOn, pickedName = name)
}

@Composable
private fun ReceiverPositionCard(state: ReceiverState, now: Long) {
    val fix = state.lastFix
    SectionCard(
        title = stringResource(R.string.section_position),
        subtitle = stringResource(R.string.label_updated_with, formatAge(state.fixAgeMs(now))),
    ) {
        if (state.stale) {
            ErrorLine(stringResource(R.string.receiver_stale, formatAge(state.fixAgeMs(now))))
        }
        if (fix == null) {
            Text(stringResource(R.string.receiver_waiting_fix), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            ValueRow(stringResource(R.string.label_latitude), formatCoordinate(fix.latitude), stringResource(R.string.label_longitude), formatCoordinate(fix.longitude))
            ValueRow(
                stringResource(R.string.label_accuracy),
                fix.accuracyM.takeIf { it > 0f }?.let { stringResource(R.string.unit_meters, formatMeters(it)) } ?: "—",
                stringResource(R.string.label_speed),
                stringResource(R.string.unit_kmh, formatKmh(fix.speedMps)),
            )
            ValueRow(
                stringResource(R.string.label_source),
                sourceLabel(fix.source),
                stringResource(R.string.label_satellites),
                stringResource(R.string.value_satellites, state.satellitesUsed, state.satellitesVisible),
            )
        }
        ValueRow(
            stringResource(R.string.label_phone_battery),
            if (state.senderBatteryPct >= 0) "${state.senderBatteryPct}%" else "—",
            stringResource(R.string.label_injected_total),
            state.injectedFixes.toString(),
        )
    }
}

@Composable
private fun ReceiverPairedCard(state: ReceiverState) {
    val context = LocalContext.current
    SectionCard(title = stringResource(R.string.section_paired_phones)) {
        if (state.pairedSenders.isEmpty()) {
            Text(stringResource(R.string.receiver_no_paired), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (peer in state.pairedSenders) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    peer.name.ifBlank { stringResource(R.string.value_unknown_device) },
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { ReceiverRuntime.forgetSender(context, peer.id) }) { Text(stringResource(R.string.action_forget)) }
            }
        }
    }
}

/** Lists devices already bonded in system settings; pairing itself happens there. */
@Composable
private fun BluetoothPickerDialog(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val context = LocalContext.current
    // Name and address of every bonded device; empty without the Bluetooth permission.
    val devices: List<Pair<String, String>> = remember {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            emptyList()
        } else {
            try {
                BtProfile.adapter(context)?.bondedDevices
                    ?.sortedBy { it.name ?: it.address }
                    ?.map { (it.name ?: it.address) to it.address }
                    ?: emptyList()
            } catch (e: SecurityException) {
                emptyList()
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bt_pick_title)) },
        text = {
            if (devices.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.bt_pick_empty))
                    TextButton(onClick = { SystemScreens.openBluetoothSettings(context) }) { Text(stringResource(R.string.bt_open_settings)) }
                }
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((name, address) in devices) {
                        TextButton(
                            onClick = { onPick(address) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(name, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    address,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

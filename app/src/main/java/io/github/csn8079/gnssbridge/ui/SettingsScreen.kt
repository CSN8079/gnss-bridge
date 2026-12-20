package io.github.csn8079.gnssbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.HostPort
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.data.ThemeMode
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.sender.SenderRuntime

/** Everything the user can tune, grouped by role. */
@Composable
fun SettingsScreen(reselections: Int = 0) {
    val context = LocalContext.current
    val prefs by AppSettings.state.collectAsStateWithLifecycle()
    val sender by SenderRuntime.state.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = rememberTabListState(reselections),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenHeader(stringResource(R.string.settings_title), stringResource(R.string.settings_subtitle)) }

        item {
            SectionCard(title = stringResource(R.string.settings_section_appearance)) {
                SettingChoice(
                    title = stringResource(R.string.setting_theme),
                    summary = stringResource(R.string.setting_theme_summary),
                    options = ThemeMode.entries.map { it to themeLabel(it) },
                    selected = prefs.themeMode,
                    onSelect = { mode -> AppSettings.update { it.copy(themeMode = mode) } },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.settings_section_sender)) {
                SettingChoice(
                    title = stringResource(R.string.setting_interval),
                    summary = stringResource(R.string.setting_interval_summary),
                    options = Prefs.INTERVAL_CHOICES.map { it to intervalLabel(it) },
                    selected = prefs.senderIntervalMs,
                    onSelect = { ms ->
                        AppSettings.update { it.copy(senderIntervalMs = ms) }
                        SenderRuntime.refresh(context)
                    },
                )
                SettingSwitch(
                    title = stringResource(R.string.setting_include_network),
                    summary = stringResource(R.string.setting_include_network_summary),
                    checked = prefs.senderIncludeNetwork,
                    onCheckedChange = { on ->
                        AppSettings.update { it.copy(senderIncludeNetwork = on) }
                        SenderRuntime.refresh(context)
                    },
                )
                SettingSwitch(
                    title = stringResource(R.string.setting_forward_nmea_sender),
                    summary = stringResource(R.string.setting_forward_nmea_sender_summary),
                    checked = prefs.senderForwardNmea,
                    onCheckedChange = { on ->
                        AppSettings.update { it.copy(senderForwardNmea = on) }
                        SenderRuntime.refresh(context)
                    },
                )
                BluetoothChannelSwitch(showStatus = false)
                SettingSwitch(
                    title = stringResource(R.string.setting_keep_awake),
                    summary = stringResource(R.string.setting_keep_awake_summary),
                    checked = prefs.senderKeepAwake,
                    onCheckedChange = { on ->
                        AppSettings.update { it.copy(senderKeepAwake = on) }
                        SenderRuntime.refresh(context)
                    },
                )
                SettingSwitch(
                    title = stringResource(R.string.setting_autostart_sender),
                    summary = stringResource(R.string.setting_autostart_summary),
                    checked = prefs.senderAutostart,
                    onCheckedChange = { on -> AppSettings.update { it.copy(senderAutostart = on) } },
                )
                // Android 14+ only lets a service that starts in the background use location that is
                // allowed "all the time"; the switch alone then only raises a notification after boot.
                if (prefs.senderAutostart) AlwaysAllowLocationHint()
            }
        }

        item {
            SectionCard(title = stringResource(R.string.settings_section_receiver)) {
                SettingSwitch(
                    title = stringResource(R.string.setting_smoothing),
                    summary = stringResource(R.string.setting_smoothing_summary),
                    checked = prefs.smoothing,
                    onCheckedChange = { on -> AppSettings.update { it.copy(smoothing = on) } },
                )
                if (prefs.smoothing) {
                    SettingChoice(
                        title = stringResource(R.string.setting_smoothing_rate),
                        summary = stringResource(R.string.setting_smoothing_rate_summary),
                        options = Prefs.SMOOTHING_RATES.map { it to stringResource(R.string.value_hz, it.toString()) },
                        selected = prefs.smoothingRateHz,
                        onSelect = { hz -> AppSettings.update { it.copy(smoothingRateHz = hz) } },
                    )
                }
                SettingChoice(
                    title = stringResource(R.string.setting_stale),
                    summary = stringResource(R.string.setting_stale_summary),
                    options = Prefs.STALE_CHOICES.map { it to stringResource(R.string.value_seconds_int, (it / 1000).toInt()) },
                    selected = prefs.staleAfterMs,
                    onSelect = { ms -> AppSettings.update { it.copy(staleAfterMs = ms) } },
                )
                SettingSwitch(
                    title = stringResource(R.string.setting_keep_awake_receiver),
                    summary = stringResource(R.string.setting_keep_awake_receiver_summary),
                    checked = prefs.receiverKeepAwake,
                    onCheckedChange = { on ->
                        AppSettings.update { it.copy(receiverKeepAwake = on) }
                        ReceiverRuntime.refresh(context)
                    },
                )
                SettingSwitch(
                    title = stringResource(R.string.setting_nmea_output),
                    summary = stringResource(R.string.setting_nmea_output_summary),
                    checked = prefs.forwardNmea,
                    onCheckedChange = { on -> AppSettings.update { it.copy(forwardNmea = on) } },
                )
                if (prefs.forwardNmea) NmeaTargetField(prefs.nmeaTarget)
                SettingSwitch(
                    title = stringResource(R.string.setting_autostart_receiver),
                    summary = stringResource(R.string.setting_autostart_summary),
                    checked = prefs.receiverAutostart,
                    onCheckedChange = { on -> AppSettings.update { it.copy(receiverAutostart = on) } },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.settings_section_network)) {
                PortField(prefs, senderRunning = sender.running)
            }
        }

        item { AboutCard() }
    }
}

@Composable
private fun intervalLabel(ms: Long): String = stringResource(R.string.value_seconds, ms / 1000.0f)

@Composable
private fun themeLabel(mode: ThemeMode): String = stringResource(
    when (mode) {
        ThemeMode.SYSTEM -> R.string.theme_system
        ThemeMode.LIGHT -> R.string.theme_light
        ThemeMode.DARK -> R.string.theme_dark
    },
)

@Composable
private fun NmeaTargetField(current: String) {
    val context = LocalContext.current
    var text by rememberSaveable(current) { mutableStateOf(current) }
    val valid = HostPort.parse(text, 10110) != null
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(stringResource(R.string.setting_nmea_target)) },
        supportingText = { Text(stringResource(R.string.setting_nmea_target_hint)) },
        isError = text.isNotBlank() && !valid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(
            onClick = {
                HostPort.parse(text, 10110)?.let { AppSettings.update { p -> p.copy(nmeaTarget = it.toString()) } }
            },
            enabled = valid && text != current,
        ) { Text(stringResource(R.string.action_save)) }
    }
}

@Composable
private fun PortField(prefs: Prefs, senderRunning: Boolean) {
    var text by rememberSaveable(prefs.tcpPort) { mutableStateOf(prefs.tcpPort.toString()) }
    val port = text.toIntOrNull()?.takeIf { it in 1024..65535 }
    OutlinedTextField(
        value = text,
        onValueChange = { value -> text = value.filter(Char::isDigit).take(5) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(stringResource(R.string.setting_port)) },
        supportingText = { Text(stringResource(if (senderRunning) R.string.setting_port_hint_restart else R.string.setting_port_hint)) },
        isError = text.isNotEmpty() && port == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(
            onClick = { port?.let { p -> AppSettings.update { it.copy(tcpPort = p) } } },
            enabled = port != null && port != prefs.tcpPort,
        ) { Text(stringResource(R.string.action_save)) }
    }
}

@Composable
private fun AboutCard() {
    val context = LocalContext.current
    SectionCard(title = stringResource(R.string.settings_section_about)) {
        // One under the other: model names can be long, and side by side they get cut off on phones.
        LabeledValue(stringResource(R.string.label_version), BuildConfig.VERSION_NAME, Modifier.fillMaxWidth())
        LabeledValue(stringResource(R.string.label_device), DeviceInfo.model, Modifier.fillMaxWidth())
        LinkValue(
            stringResource(R.string.about_repo_label),
            stringResource(R.string.about_repo_value),
            REPO_URL,
            Modifier.fillMaxWidth(),
        )
        LinkValue(
            stringResource(R.string.about_author_label),
            stringResource(R.string.about_author_value),
            AUTHOR_URL,
            Modifier.fillMaxWidth(),
        )
        Text(stringResource(R.string.about_body), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { SystemScreens.openAppDetails(context) }) { Text(stringResource(R.string.action_app_details)) }
            TextButton(onClick = { SystemScreens.openDeveloperOptions(context) }) { Text(stringResource(R.string.action_developer_options)) }
        }
        HorizontalDivider()
        // The About card is the only place this lives, so the check runs from here.
        LabeledValue(stringResource(R.string.about_build_commit), builtFromText(BuildConfig.GIT_COMMIT, BuildConfig.GIT_DIRTY), Modifier.fillMaxWidth())
        UpdateBox()
    }
}

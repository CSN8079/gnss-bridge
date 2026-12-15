package io.github.csn8079.gnssbridge.ui

import android.os.Build
import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.AppSettings
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.data.FixView
import io.github.csn8079.gnssbridge.receiver.ReceiverPhase
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.receiver.ReceiverState
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.platform.DeviceInfo

/** Landing page: what this device is, which role it should play, and what still needs attention. */
@Composable
fun HomeScreen(onOpen: (String) -> Unit, reselections: Int = 0) {
    val context = LocalContext.current
    val sender by SenderRuntime.state.collectAsStateWithLifecycle()
    val receiver by ReceiverRuntime.state.collectAsStateWithLifecycle()
    val prefs by AppSettings.state.collectAsStateWithLifecycle()
    val permissions = rememberPermissionSnapshot()
    val requestPermissions = rememberPermissionRequester()
    // Only a device with a GNSS chip streams location, so only there is "all the time" worth asking for.
    val streamsLocation = DeviceInfo.gnssCapabilities(context) != false
    val bluetoothInUse = permissions.bluetooth || prefs.senderBluetooth || prefs.connectMode == ConnectMode.BLUETOOTH

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = rememberTabListState(reselections),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(Modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                Text(
                    stringResource(R.string.home_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item { DeviceCard() }

        item {
            val status: String
            val ok: Boolean?
            when {
                sender.running && sender.peers.isNotEmpty() -> {
                    status = pluralStringResource(R.plurals.sender_status_streaming, sender.peers.size, sender.peers.size)
                    ok = sender.locationEnabled
                }

                sender.running -> {
                    status = if (sender.locationEnabled) stringResource(R.string.sender_status_waiting) else stringResource(R.string.sender_status_location_off)
                    ok = sender.locationEnabled
                }

                else -> {
                    status = stringResource(R.string.status_stopped)
                    ok = null
                }
            }
            RoleCard(
                title = stringResource(R.string.home_role_sender),
                description = stringResource(R.string.home_role_sender_desc),
                status = status,
                ok = ok,
                onOpen = { onOpen(Destination.SENDER.route) },
            )
        }

        item {
            val verdict = receiverVerdict(receiver)
            RoleCard(
                title = stringResource(R.string.home_role_receiver),
                description = stringResource(R.string.home_role_receiver_desc),
                status = verdict.first,
                ok = verdict.second,
                onOpen = { onOpen(Destination.RECEIVER.route) },
            )
        }

        item {
            SectionCard(title = stringResource(R.string.home_permissions)) {
                when {
                    permissions.fineLocation -> StatusRow(true, stringResource(R.string.perm_precise_location))
                    permissions.coarseLocation -> StatusRow(
                        ok = false,
                        text = stringResource(R.string.perm_precise_location),
                        hint = stringResource(R.string.perm_approx_only),
                        actionLabel = stringResource(R.string.action_fix),
                        onAction = { SystemScreens.openAppDetails(context) },
                    )

                    else -> StatusRow(
                        ok = false,
                        text = stringResource(R.string.perm_precise_location),
                        hint = stringResource(R.string.perm_precise_hint),
                        actionLabel = stringResource(R.string.action_grant),
                        onAction = { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) },
                    )
                }
                // Granted, the next step is to widen it so that the sender also runs with the screen off.
                if (permissions.fineLocation && streamsLocation) AlwaysAllowLocationRow()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    StatusRow(
                        ok = permissions.notifications,
                        text = stringResource(R.string.perm_notifications),
                        hint = if (permissions.notifications) null else stringResource(R.string.perm_notifications_hint),
                        actionLabel = if (permissions.notifications) null else stringResource(R.string.action_grant),
                        onAction = { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) },
                    )
                }
                StatusRow(
                    ok = permissions.locationEnabled,
                    text = stringResource(R.string.perm_location_switch),
                    hint = if (permissions.locationEnabled) null else stringResource(R.string.perm_location_switch_hint),
                    actionLabel = if (permissions.locationEnabled) null else stringResource(R.string.action_enable),
                    onAction = { SystemScreens.openLocationSettings(context) },
                )
                if (bluetoothInUse) AlwaysAllowBluetoothRow(inUse = prefs.senderBluetooth || prefs.connectMode == ConnectMode.BLUETOOTH)
                val mockReady = if (receiver.running) receiver.mockReady else permissions.mockAppSelected
                StatusRow(
                    ok = mockReady,
                    text = stringResource(R.string.perm_mock),
                    hint = when {
                        mockReady == true -> stringResource(R.string.perm_mock_ready)
                        mockReady == false -> stringResource(R.string.perm_mock_hint)
                        else -> stringResource(R.string.perm_mock_unknown)
                    },
                    actionLabel = if (mockReady == true) null else stringResource(R.string.action_enable),
                    onAction = { SystemScreens.openDeveloperOptions(context) },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.home_howto)) {
                for (step in 1..4) {
                    HowToStep(step, stringResource(stepText(step)))
                }
            }
        }
    }
}

private fun stepText(step: Int): Int = when (step) {
    1 -> R.string.howto_step_1
    2 -> R.string.howto_step_2
    3 -> R.string.howto_step_3
    else -> R.string.howto_step_4
}

/** One-line verdict for the receiver role used on the home page: text and health. */
@Composable
fun receiverVerdict(state: ReceiverState): Pair<String, Boolean?> = when (state.phase) {
    ReceiverPhase.IDLE -> stringResource(R.string.status_stopped) to null
    ReceiverPhase.CONNECTING -> stringResource(R.string.receiver_status_searching) to null
    ReceiverPhase.NEED_PIN -> stringResource(R.string.receiver_status_need_pin) to false
    ReceiverPhase.PAIRING -> stringResource(R.string.receiver_status_pairing) to null
    ReceiverPhase.CONNECTED -> {
        when {
            !state.mockReady -> stringResource(R.string.receiver_status_no_mock, state.senderName) to false
            state.stale -> stringResource(R.string.receiver_status_stale, state.senderName) to false
            else -> stringResource(R.string.receiver_status_connected, state.senderName) to true
        }
    }
}

@Composable
private fun DeviceCard() {
    val context = LocalContext.current
    val gnss = remember(context) { DeviceInfo.gnssCapabilities(context) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.home_this_device), style = MaterialTheme.typography.labelLarge)
            Text(
                "${DeviceInfo.name(context)} · Android ${DeviceInfo.androidVersion}",
                style = MaterialTheme.typography.bodyLarge,
            )
            val advice = when (gnss) {
                false -> stringResource(R.string.home_gnss_absent)
                true -> stringResource(R.string.home_gnss_present)
                null -> stringResource(R.string.home_gnss_unknown)
            }
            Text(advice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RoleCard(title: String, description: String, status: String, ok: Boolean?, onOpen: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                AssistChip(
                    onClick = onOpen,
                    label = { Text(stringResource(R.string.home_open)) },
                    trailingIcon = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                )
            }
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StatusLine(ok, status)
        }
    }
}

/** Dot plus status text, reused by the role cards and the role screens. */
@Composable
fun StatusLine(ok: Boolean?, status: String) {
    val color = when (ok) {
        true -> healthyGreen()
        false -> MaterialTheme.colorScheme.error
        null -> MaterialTheme.colorScheme.outline
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun HowToStep(number: Int, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                number.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                textAlign = TextAlign.Center,
            )
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** Coordinates as "lat, lon"; "—" when nothing has been received yet. */
@Composable
fun FixView?.coordinatesOrPlaceholder(): String {
    val fix = this ?: return stringResource(R.string.value_none)
    return "${formatCoordinate(fix.latitude)}, ${formatCoordinate(fix.longitude)}"
}

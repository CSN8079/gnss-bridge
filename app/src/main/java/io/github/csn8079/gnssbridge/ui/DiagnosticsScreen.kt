package io.github.csn8079.gnssbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.net.NetUtil
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.platform.DeviceInfo
import io.github.csn8079.gnssbridge.platform.Perms
import io.github.csn8079.gnssbridge.receiver.ReceiverPhase
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime
import io.github.csn8079.gnssbridge.receiver.ReceiverState
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import io.github.csn8079.gnssbridge.sender.SenderState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A diagnostic value that has the whole width wraps up to this many lines rather than being cut off. */
private const val MAX_DETAIL_LINES = 6

/**
 * Subscribes to the system's location providers exactly the way a third-party app would.
 * Whatever shows up here is what a navigation app on this device gets, which is the most
 * direct proof that the injected positions reach the rest of the system.
 */
class LocationReadback(private val context: Context) {
    data class Sample(
        val provider: String,
        val latitude: Double,
        val longitude: Double,
        val accuracyM: Float,
        val speedMps: Float?,
        val timeUtcMs: Long,
        val elapsedNs: Long,
        val isMock: Boolean,
        val receivedAtMs: Long,
    )

    private val locationManager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val _samples = MutableStateFlow<Map<String, Sample>>(emptyMap())
    val samples: StateFlow<Map<String, Sample>> = _samples.asStateFlow()

    @Volatile
    var total: Long = 0
        private set

    private val listener = LocationListener { location ->
        val provider = location.provider ?: "?"
        val sample = Sample(
            provider = provider,
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyM = location.accuracy,
            speedMps = location.speed.takeIf { location.hasSpeed() },
            timeUtcMs = location.time,
            elapsedNs = location.elapsedRealtimeNanos,
            isMock = location.isMock,
            receivedAtMs = SystemClock.elapsedRealtime(),
        )
        total++
        _samples.value = _samples.value + (provider to sample)
    }

    /** Subscribes to every provider the device has; false when none could be subscribed. */
    fun start(): Boolean {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return false
        val executor = ContextCompat.getMainExecutor(context)
        var any = false
        for (provider in locationManager.allProviders) {
            try {
                val request = LocationRequest.Builder(500L).setMinUpdateIntervalMillis(100L).setMinUpdateDistanceMeters(0f).build()
                locationManager.requestLocationUpdates(provider, request, executor, listener)
                any = true
            } catch (e: SecurityException) {
                DiagLog.w("readback", "cannot subscribe to $provider: location permission missing")
            } catch (e: Exception) {
                DiagLog.w("readback", "cannot subscribe to $provider: $e")
            }
        }
        return any
    }

    fun stop() {
        runCatching { locationManager.removeUpdates(listener) }
    }
}

/** Log, a system-level readback of the location service, and the environment facts useful for bug reports. */
@Composable
fun DiagnosticsScreen(reselections: Int = 0) {
    val context = LocalContext.current
    val entries by DiagLog.entries.collectAsStateWithLifecycle()
    val sender by SenderRuntime.state.collectAsStateWithLifecycle()
    val receiver by ReceiverRuntime.state.collectAsStateWithLifecycle()
    val now = rememberClock()
    val permissions = rememberPermissionSnapshot()
    val requestPermissions = rememberPermissionRequester()
    val readback = remember { LocationReadback(context.applicationContext) }
    val samples by readback.samples.collectAsStateWithLifecycle()
    var readbackOn by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(readbackOn, permissions.coarseLocation) {
        val active = readbackOn && permissions.coarseLocation
        if (active) readback.start()
        onDispose { if (active) readback.stop() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = rememberTabListState(reselections),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenHeader(stringResource(R.string.diag_title), stringResource(R.string.diag_subtitle)) }

        item {
            SectionCard(
                title = stringResource(R.string.diag_readback),
                trailing = {
                    TextButton(onClick = {
                        if (readbackOn) {
                            readbackOn = false
                        } else if (permissions.coarseLocation) {
                            readbackOn = true
                        } else {
                            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                        }
                    }) {
                        Text(stringResource(if (readbackOn) R.string.action_stop_readback else R.string.action_start_readback))
                    }
                },
            ) {
                Text(stringResource(R.string.diag_readback_summary), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (readbackOn) {
                    Text(stringResource(R.string.diag_readback_count, readback.total))
                    for ((provider, sample) in samples) {
                        HorizontalDivider()
                        ReadbackRow(provider, sample, now)
                    }
                }
            }
        }

        item {
            val locationManager = remember { context.getSystemService(LocationManager::class.java) }
            val providers = remember {
                locationManager.allProviders.joinToString(", ") { provider ->
                    val enabled = try {
                        locationManager.isProviderEnabled(provider)
                    } catch (_: Exception) {
                        false
                    }
                    val state = if (enabled) "on" else "off"
                    "$provider($state)"
                }
            }
            SectionCard(title = stringResource(R.string.diag_environment)) {
                ValueRow(stringResource(R.string.label_device), DeviceInfo.model, stringResource(R.string.label_android), "${DeviceInfo.androidVersion} (API ${DeviceInfo.sdkInt})")
                ValueRow(stringResource(R.string.label_app_version), "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", stringResource(R.string.label_build_type), BuildConfig.BUILD_TYPE)
                // Long values: beside another column they would be cut off on a phone, and these
                // are the ones a bug report needs whole.
                ValueRow(stringResource(R.string.label_providers), providers, stringResource(R.string.label_location_enabled), permissions.locationEnabled.toString(), maxLines = MAX_DETAIL_LINES)
                ValueRow(stringResource(R.string.label_gnss_hardware), DeviceInfo.gnssCapabilities(context)?.toString() ?: "unknown", stringResource(R.string.label_mock_appop), permissions.mockAppSelected?.toString() ?: "unknown")
                LabeledValue(stringResource(R.string.label_location_access), Perms.describeLocationAccess(context), Modifier.fillMaxWidth(), maxLines = MAX_DETAIL_LINES)
                LabeledValue(stringResource(R.string.label_bluetooth_access), Perms.describeBluetoothAccess(context), Modifier.fillMaxWidth(), maxLines = MAX_DETAIL_LINES)
                // No address to offer while the sender is stopped, e.g. on a tablet that only receives.
                val addresses = sender.addresses.joinToString("  ")
                LabeledValue(stringResource(R.string.label_addresses), addresses.ifEmpty { stringResource(R.string.value_none) }, Modifier.fillMaxWidth(), maxLines = MAX_DETAIL_LINES)
            }
        }

        item {
            SectionCard(title = stringResource(R.string.diag_runtime)) {
                ValueRow(stringResource(R.string.diag_sender), senderStatus(sender, now), stringResource(R.string.diag_receiver), receiverStatus(receiver, now))
            }
        }

        item {
            SectionCard(
                title = stringResource(R.string.diag_log),
                trailing = {
                    Row {
                        TextButton(onClick = { copyToClipboard(context, DiagLog.dump(), "log") }) { Text(stringResource(R.string.action_copy)) }
                        TextButton(onClick = { share(context, diagnosticsText(sender, receiver)) }) { Text(stringResource(R.string.action_share)) }
                        TextButton(onClick = { DiagLog.clear() }) { Text(stringResource(R.string.action_clear)) }
                    }
                },
            ) {
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.diag_log_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    val shown = entries.takeLast(200).asReversed()
                    LazyColumn(Modifier.fillMaxWidth().height(360.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(shown) { entry ->
                            Text(
                                "${entry.time} ${entry.level}/${entry.tag}: ${entry.message}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = if (entry.level == DiagLog.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadbackRow(provider: String, sample: LocationReadback.Sample, now: Long) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(provider, style = MaterialTheme.typography.titleSmall)
            Text(
                "${formatCoordinate(sample.latitude)}, ${formatCoordinate(sample.longitude)}",
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
            Text(
                // The speed is what a navigation app shows; seeing it here proves it made it across.
                if (sample.speedMps != null) {
                    stringResource(
                        R.string.diag_readback_detail_speed,
                        formatMeters(sample.accuracyM),
                        stringResource(R.string.unit_kmh, formatKmh(sample.speedMps)),
                        formatAge((now - sample.receivedAtMs).coerceAtLeast(0L)),
                    )
                } else {
                    stringResource(R.string.diag_readback_detail, formatMeters(sample.accuracyM), formatAge((now - sample.receivedAtMs).coerceAtLeast(0L)))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            stringResource(if (sample.isMock) R.string.diag_mock else R.string.diag_real),
            style = MaterialTheme.typography.labelLarge,
            color = if (sample.isMock) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun senderStatus(state: SenderState, now: Long): String {
    if (!state.running) return stringResource(R.string.status_stopped)
    val peers = state.peers.size
    val age = formatAge(state.fixAgeMs(now))
    return stringResource(R.string.diag_sender_summary, peers, age, formatRate(state.fixRateHz))
}

@Composable
private fun receiverStatus(state: ReceiverState, now: Long): String {
    val verdict = receiverVerdict(state).first
    if (state.phase != ReceiverPhase.CONNECTED) return verdict
    return "$verdict · ${stringResource(R.string.label_injected)} ${state.injectedFixes} · ${formatAge(state.fixAgeMs(now))}"
}

private fun share(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.diag_share_subject))
        .putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun diagnosticsText(sender: SenderState, receiver: ReceiverState): String = buildString {
    appendLine("GNSS Bridge ${BuildConfig.VERSION_NAME} diagnostics")
    appendLine("device=${DeviceInfo.model} android=${DeviceInfo.androidVersion} sdk=${DeviceInfo.sdkInt}")
    appendLine("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.BUILD_TYPE}")
    appendLine("sender running=${sender.running} listening=${sender.tcpListening} peers=${sender.peers.size} fixes=${sender.fixesTotal} addresses=${sender.addresses}")
    appendLine("receiver running=${receiver.running} phase=${receiver.phase} sender=${receiver.senderName} injected=${receiver.injectedFixes} mock=${receiver.mockReady} error=${receiver.mockError}")
    appendLine("--- log ---")
    append(DiagLog.dump())
}

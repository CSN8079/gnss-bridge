package io.github.csn8079.gnssbridge.ui

import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.proto.Source
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import java.util.Locale

/** Locale-independent formatting; coordinates always use a dot so that they can be copied. */
fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.6f", value)

/** Metres with no decimals; "—" when unknown. */
fun formatMeters(value: Float?): String = value?.let { String.format(Locale.US, "%.0f", it) } ?: DASH

/** Kilometres per hour. */
fun formatKmh(mps: Float?): String = mps?.let { String.format(Locale.US, "%.1f", it * 3.6f) } ?: DASH

fun formatAge(ageMs: Long): String = when {
    ageMs < 0 -> DASH
    ageMs < 10_000 -> String.format(Locale.US, "%.1f s", ageMs / 1000.0)
    else -> String.format(Locale.US, "%d s", ageMs / 1000)
}

fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

fun formatRate(hz: Float): String = String.format(Locale.US, "%.1f", hz)

/** Degrees to a sixteen-point compass label such as "NE". */
fun compassLabel(bearingDeg: Float?): String {
    if (bearingDeg == null) return DASH
    val index = (((bearingDeg % 360f + 360f) % 360f + 11.25f) / 22.5f).toInt() % 16
    return COMPASS[index]
}

@Composable
fun sourceLabel(source: Int): String = when (source) {
    Source.GPS -> stringResource(R.string.source_gps)
    Source.NETWORK -> stringResource(R.string.source_network)
    Source.FUSED -> stringResource(R.string.source_fused)
    else -> stringResource(R.string.source_other)
}

private const val DASH = "—"
private val COMPASS = listOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")

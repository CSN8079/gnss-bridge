package io.github.csn8079.gnssbridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.ui.theme.LocalDarkTheme
import kotlinx.coroutines.delay

/** Navigation destinations of the single activity. */
enum class Destination(val route: String, val labelRes: Int, val icon: ImageVector) {
    HOME("home", R.string.nav_home, Icons.Filled.Home),
    SENDER("sender", R.string.nav_sender, Icons.AutoMirrored.Filled.Send),
    RECEIVER("receiver", R.string.nav_receiver, Icons.Filled.LocationOn),
    SETTINGS("settings", R.string.nav_settings, Icons.Filled.Settings),
    DIAGNOSTICS("diagnostics", R.string.nav_diagnostics, Icons.Filled.Info),
}

/** Green used for "healthy" indicators, in the light and the dark theme. */
private val HealthyGreen = Color(0xFF2E7D32)
private val HealthyGreenDark = Color(0xFF81C784)

/** A titled card with a header row, used for every block on every screen. */
@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    OutlinedCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    if (subtitle != null) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                trailing()
            }
            HorizontalDivider()
            content()
        }
    }
}

/**
 * A label with a value under it; values use a monospace font so that digits do not jitter.
 * A value takes at most [maxLines] lines, the last of which is cut short with an ellipsis.
 */
@Composable
fun LabeledValue(label: String, value: String, modifier: Modifier = Modifier, mono: Boolean = true, maxLines: Int = 2) {
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            value,
            style = if (mono) {
                MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyLarge
            },
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Two labeled values side by side; each takes at most [maxLines] lines. */
@Composable
fun ValueRow(firstLabel: String, firstValue: String, secondLabel: String, secondValue: String, maxLines: Int = 2) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        LabeledValue(firstLabel, firstValue, Modifier.weight(1f), maxLines = maxLines)
        LabeledValue(secondLabel, secondValue, Modifier.weight(1f), maxLines = maxLines)
    }
}

/** Green for "healthy" indicators, adjusted for the dark theme. */
@Composable
fun healthyGreen(): Color = if (LocalDarkTheme.current) HealthyGreenDark else HealthyGreen

@Composable
private fun statusColor(ok: Boolean?): Color = when (ok) {
    true -> healthyGreen()
    false -> MaterialTheme.colorScheme.error
    null -> MaterialTheme.colorScheme.outline
}

/** Coloured dot plus text. [ok] null means "not checked", rendered in a neutral colour. */
@Composable
fun StatusRow(
    ok: Boolean?,
    text: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(statusColor(ok)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (hint != null) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** Headline of a role screen: state, status line and the one start/stop button. */
@Composable
fun RoleControl(
    title: String,
    phaseText: String,
    ok: Boolean?,
    running: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    startEnabled: Boolean = true,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(statusColor(ok)))
                Text(phaseText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (running) {
            FilledTonalButton(onClick = onStop, modifier = Modifier.height(48.dp)) {
                Text(stringResource(R.string.action_stop))
            }
        } else {
            Button(onClick = onStart, modifier = Modifier.height(48.dp), enabled = startEnabled) {
                Text(stringResource(R.string.action_start))
            }
        }
    }
}

/** The two-line switch row used on the settings screens. */
@Composable
fun SettingSwitch(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (summary != null) {
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * A row of chips for a small set of choices. It wraps rather than scrolls: a chip hidden past the
 * edge of a phone screen, as the two-second interval was, looks like a choice that does not exist.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> SettingChoice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (summary != null) {
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((value, label) in options) {
                FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(label) })
            }
        }
    }
}

/**
 * The list state of a page, scrolling back to its top whenever the page's tab is chosen again.
 * [reselections] counts taps on that tab while the page was already showing, so that choosing
 * the current tab never looks like a dead button.
 */
@Composable
fun rememberTabListState(reselections: Int): LazyListState {
    val state = rememberLazyListState()
    LaunchedEffect(reselections) {
        if (reselections > 0) state.animateScrollToItem(0)
    }
    return state
}

/** Title and one-line description at the top of each tab. */
@Composable
fun ScreenHeader(title: String, subtitle: String) {
    Column(Modifier.padding(top = 4.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A problem the user has to act on. */
@Composable
fun ErrorLine(text: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) =
    AdviceLine(text, MaterialTheme.colorScheme.error, actionLabel, onAction)

/**
 * Text with an optional button beside it. A button only stays on the same line while the text fits
 * there as a whole; longer text takes the full width and the button moves below it, instead of
 * squeezing the text into a narrow column.
 */
@Composable
private fun AdviceLine(text: String, color: Color, actionLabel: String?, onAction: (() -> Unit)?) {
    val style = MaterialTheme.typography.bodyMedium
    if (actionLabel == null || onAction == null) {
        Text(text, style = style, color = color)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val measurer = rememberTextMeasurer()
        val textWidth = measurer.measure(AnnotatedString(text), style, softWrap = false).size.width
        val labelWidth = measurer.measure(AnnotatedString(actionLabel), MaterialTheme.typography.labelLarge).size.width
        val needed = with(LocalDensity.current) { (textWidth + labelWidth).toDp() } + TEXT_BUTTON_PADDING + 12.dp
        if (needed <= maxWidth) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text, style = style, color = color, modifier = Modifier.weight(1f))
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        } else {
            Column {
                Text(text, style = style, color = color)
                TextButton(onClick = onAction, contentPadding = PaddingValues(end = 16.dp)) { Text(actionLabel) }
            }
        }
    }
}

/** Horizontal padding Material 3 puts inside a text button, both sides together. */
private val TEXT_BUTTON_PADDING = 48.dp

/** Advice that is not an error, optionally with a button that leads to the right settings page. */
@Composable
fun HintLine(text: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) =
    AdviceLine(text, MaterialTheme.colorScheme.onSurfaceVariant, actionLabel, onAction)

/** A value that can be copied with one tap, e.g. an address. */
@Composable
fun CopyableRow(value: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable { copyToClipboard(context, value, value) }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            value,
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(stringResource(R.string.action_copy), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

/** Emits the elapsed-realtime clock every 500 ms so that age displays stay fresh. */
@Composable
fun rememberClock(): Long {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    return now
}

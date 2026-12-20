package io.github.csn8079.gnssbridge.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.update.ApkInstaller
import io.github.csn8079.gnssbridge.update.CheckResult
import io.github.csn8079.gnssbridge.update.Release
import io.github.csn8079.gnssbridge.update.UpdateManager
import io.github.csn8079.gnssbridge.update.UpdateUi
import java.io.File
import java.util.Locale

const val REPO_URL = "https://github.com/CSN8079/gnss-bridge"
const val AUTHOR_URL = "https://github.com/CSN8079"

/** A label with a tinted value that opens [url] in the browser. */
@Composable
fun LinkValue(label: String, text: String, url: String, modifier: Modifier = Modifier) {
    val browser = LocalUriHandler.current
    Column(modifier.fillMaxWidth().clickable { runCatching { browser.openUri(url) } }) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, maxLines = 2)
    }
}

/** The commit an APK was built from, short, with a mark for uncommitted changes; for the About card. */
fun builtFromText(commit: String, dirty: Boolean): String =
    (if (commit.length >= 12) commit.substring(0, 12) else commit) + (if (dirty) " *" else "")

private fun shortSha(sha: String): String = if (sha.length >= 12) sha.substring(0, 12) else sha

private fun megabytes(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)

/**
 * Compares this APK with the repository and offers a newer Release for download. It checks by
 * itself the first time it appears in a process; the button checks again.
 */
@Composable
fun UpdateBox() {
    val context = LocalContext.current
    val ui by UpdateManager.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { UpdateManager.checkOnce(context) }
    val browser = LocalUriHandler.current

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val headline = when (val state = ui) {
            UpdateUi.Idle -> Headline(null, stringResource(R.string.update_auto_hint), null)
            UpdateUi.Checking -> Headline(null, stringResource(R.string.update_checking), null)
            is UpdateUi.Checked -> verdict(state.result)
            is UpdateUi.CheckFailed -> Headline(false, stringResource(R.string.update_check_failed, state.message), null)
            is UpdateUi.Downloading -> Headline(
                null,
                stringResource(R.string.update_downloading, if (state.total > 0) (state.received * 100 / state.total).toInt() else 0),
                stringResource(R.string.update_received, megabytes(state.received), if (state.total > 0) megabytes(state.total) else "?"),
            )
            // Neutral dot: a file waiting to be installed is neither good nor bad news.
            is UpdateUi.Downloaded -> Headline(null, stringResource(R.string.update_release_new, state.release.tag), null)
            is UpdateUi.DownloadFailed -> Headline(false, stringResource(R.string.update_download_failed, state.message), null)
        }
        StatusRow(
            ok = headline.ok,
            text = headline.text,
            hint = headline.hint,
            actionLabel = stringResource(if (ui is UpdateUi.Checked || ui is UpdateUi.CheckFailed) R.string.update_check_again else R.string.update_check),
            onAction = { UpdateManager.checkNow(context) },
        )

        when (val state = ui) {
            is UpdateUi.Checked -> {
                val release = state.result.release
                when {
                    state.result.newerRelease && release != null -> DownloadRow(release)

                    release?.pageUrl != null ->
                        TextButton(onClick = { runCatching { browser.openUri(release.pageUrl!!) } }) {
                            Text(stringResource(R.string.update_view_release))
                        }
                }
            }

            is UpdateUi.Downloading -> LinearProgressIndicator(
                progress = { if (state.total > 0) (state.received.toFloat() / state.total).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth(),
            )

            is UpdateUi.Downloaded -> DownloadRow(state.release, state.file)

            is UpdateUi.DownloadFailed -> DownloadRow(state.release)

            else -> Unit
        }
    }
}

private class Headline(val ok: Boolean?, val text: String, val hint: String?)

/** Status dot, one line of verdict and a second one with the reason. */
@Composable
private fun verdict(result: CheckResult): Headline {
    val dirty = stringResource(R.string.update_dirty_hint).takeIf { BuildConfig.GIT_DIRTY }
    val ahead = result.aheadBy
    return when {
        result.upToDate -> Headline(true, stringResource(R.string.update_up_to_date, shortSha(result.headSha)), dirty)

        result.newerRelease -> Headline(
            false,
            stringResource(R.string.update_release_new, result.release?.tag ?: ""),
            when {
                ahead != null && ahead > 0 -> stringResource(R.string.update_ahead, ahead, shortSha(result.headSha))
                dirty != null -> dirty
                else -> null
            },
        )

        ahead != null && ahead > 0 -> Headline(
            false,
            stringResource(R.string.update_ahead, ahead, shortSha(result.headSha)),
            stringResource(R.string.update_ahead_no_release),
        )

        !result.sameCommit -> Headline(null, stringResource(R.string.update_unknown_commit, builtFromText(BuildConfig.GIT_COMMIT, BuildConfig.GIT_DIRTY)), null)

        else -> Headline(true, stringResource(R.string.update_release_same, result.release?.tag ?: ""), dirty)
    }
}

/** Download, or install what was downloaded; plus the way to the "unknown apps" allowance. */
@Composable
private fun DownloadRow(release: Release, downloaded: File? = null) {
    val context = LocalContext.current
    val allowed = ApkInstaller.canInstall(context)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (downloaded != null) {
                TextButton(
                    onClick = {
                        if (allowed) UpdateManager.install(context, downloaded) else UpdateManager.allowUnknownSources(context)
                    },
                ) { Text(stringResource(if (allowed) R.string.update_install else R.string.update_allow_install)) }
            }
            TextButton(
                onClick = { UpdateManager.download(context, release) },
                enabled = release.assetUrl != null,
            ) { Text(stringResource(if (downloaded == null) R.string.update_download else R.string.update_download_again)) }
        }
        if (downloaded != null && !allowed) {
            Text(
                stringResource(R.string.update_install_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

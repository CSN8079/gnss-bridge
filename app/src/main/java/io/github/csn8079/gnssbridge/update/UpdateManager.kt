package io.github.csn8079.gnssbridge.update

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.csn8079.gnssbridge.platform.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** What the update box shows. */
sealed interface UpdateUi {
    data object Idle : UpdateUi

    data object Checking : UpdateUi

    data class Checked(val result: CheckResult) : UpdateUi

    data class CheckFailed(val message: String) : UpdateUi

    data class Downloading(val received: Long, val total: Long) : UpdateUi

    data class Downloaded(val file: File, val release: Release) : UpdateUi

    data class DownloadFailed(val message: String, val release: Release) : UpdateUi
}

/**
 * Runs the check and the download off the main thread and publishes what happened. Process-wide,
 * so that the result survives leaving and re-entering the settings screen.
 */
object UpdateManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateUi>(UpdateUi.Idle)
    val state: StateFlow<UpdateUi> = _state.asStateFlow()

    private var downloadJob: Job? = null
    private var checkedThisProcess = false

    /** Checks once per process, when the About card first appears. */
    fun checkOnce(context: Context, checker: UpdateChecker = UpdateChecker()) {
        synchronized(this) {
            if (checkedThisProcess) return
            checkedThisProcess = true
        }
        checkNow(context, checker)
    }

    fun checkNow(context: Context, checker: UpdateChecker = UpdateChecker()) {
        // A file fetched earlier is still worth offering after a re-check.
        val kept = (_state.value as? UpdateUi.Downloaded)?.release
        _state.value = UpdateUi.Checking
        scope.launch {
            _state.value = try {
                val result = checker.check()
                val ready = kept?.takeIf { it.assetUrl == result.release?.assetUrl }
                if (ready != null) downloaded(context, ready) ?: UpdateUi.Checked(result) else UpdateUi.Checked(result)
            } catch (e: IOException) {
                UpdateUi.CheckFailed(e.message ?: "no connection")
            }
        }
    }

    /** Downloads the Release APK unless an intact copy from an earlier download is still there. */
    fun download(context: Context, release: Release) {
        val url = release.assetUrl ?: return
        val name = release.assetName ?: return
        val existing = File(directory(context), name)
        if (existing.isFile && (release.assetSize <= 0 || existing.length() == release.assetSize)) {
            _state.value = UpdateUi.Downloaded(existing, release)
            return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            _state.value = UpdateUi.Downloading(0, release.assetSize)
            _state.value = try {
                UpdateUi.Downloaded(
                    ApkDownloader(directory(context)).download(url, name, release.assetSize, release.sha256) { received, total ->
                        _state.value = UpdateUi.Downloading(received, total)
                    },
                    release,
                )
            } catch (e: IOException) {
                DiagLog.w(TAG, "update download failed: ${e.message}")
                UpdateUi.DownloadFailed(e.message ?: "download failed", release)
            }
        }
    }

    private fun downloaded(context: Context, release: Release): UpdateUi? {
        val file = release.assetName?.let { File(directory(context), it) } ?: return null
        return if (file.isFile) UpdateUi.Downloaded(file, release) else null
    }

    fun install(context: Context, file: File): Boolean = try {
        context.startActivity(ApkInstaller.installIntent(context, file).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        DiagLog.w(TAG, "cannot start the installer: ${e.message}")
        false
    }

    fun allowUnknownSources(context: Context) {
        runCatching { context.startActivity(ApkInstaller.unknownSourcesIntent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun directory(context: Context): File = File(context.applicationContext.cacheDir, "updates")

    /** For tests: forgets that a check ran, as a new process would. */
    @VisibleForTesting
    fun reset() {
        checkedThisProcess = false
        _state.value = UpdateUi.Idle
    }

    /** For tests: returns once the download started by [download] has ended, one way or the other. */
    internal suspend fun awaitDownload() = downloadJob?.join()

    private const val TAG = "update"
}

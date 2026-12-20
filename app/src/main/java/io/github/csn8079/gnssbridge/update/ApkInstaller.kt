package io.github.csn8079.gnssbridge.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands a downloaded APK to the system installer. Installing is the user's decision: the
 * system shows its own prompt, and on Android 8+ the user has to allow this app to install
 * from unknown sources once.
 */
object ApkInstaller {
    /** Suffix of the FileProvider authority declared for the update downloads. */
    const val AUTHORITY_SUFFIX = ".updates"

    /** True once the user allowed "install unknown apps" for this app. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the system page where that allowance is given. */
    fun unknownSourcesIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /** A content URI the installer is allowed to read; Android 7 rejects plain file URIs. */
    fun uriFor(context: Context, apk: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk.canonicalFile)

    /** The installer prompt for a downloaded APK, given as a content URI. */
    fun installIntent(apk: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(apk, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun installIntent(context: Context, apk: File): Intent = installIntent(uriFor(context, apk))
}

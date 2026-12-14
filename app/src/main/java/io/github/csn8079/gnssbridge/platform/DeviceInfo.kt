package io.github.csn8079.gnssbridge.platform

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import java.util.UUID

/** Device facts used for display names and for guessing the role this device should play. */
object DeviceInfo {
    val model: String get() = Build.MODEL

    val androidVersion: String get() = Build.VERSION.RELEASE

    val sdkInt: Int get() = Build.VERSION.SDK_INT

    /** The name the user gave the device in system settings, falling back to the model. */
    fun name(context: Context): String {
        val configured = Settings.Global.getString(context.contentResolver, "device_name")?.trim()
        if (!configured.isNullOrEmpty() && !configured.equals("unknown", ignoreCase = true)) return configured
        return Build.MODEL
    }

    /** Null when the device has no GNSS hardware at all, such as a Wi-Fi only tablet. */
    fun gnssCapabilities(context: Context): Boolean? = try {
        context.getSystemService(LocationManager::class.java)?.gnssCapabilities != null
    } catch (_: Exception) {
        null
    }

    fun hasTelephony(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    /** Stable per-install identifier used as this device's receiver id in the handshake. */
    fun receiverInstallId(context: Context): String {
        val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
        prefs.getString("receiver_id", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit { putString("receiver_id", id) }
        return id
    }
}

/** Runtime permission checks, including the two Android specialties this app depends on. */
object Perms {
    fun hasFineLocation(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) && isPreciseLocationAllowed(context)

    fun hasCoarseLocation(context: Context): Boolean = granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    fun hasNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)

    fun hasBluetooth(context: Context): Boolean = granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    fun hasCamera(context: Context): Boolean = granted(context, Manifest.permission.CAMERA)

    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false

    /**
     * Android 12+ lets the user grant only "approximate" location, which hides the GPS
     * provider from the app. In that case the fine-location op is in "foreground" mode rather
     * than "allowed".
     */
    // unsafeCheckOpNoThrow is the only public way to read an app op's mode without recording
    // an attribution event, which is exactly what a passive UI check should do.
    @Suppress("DEPRECATION")
    fun isPreciseLocationAllowed(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return true
        val mode = appOps.unsafeCheckOpNoThrow("android:fine_location", Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Whether this app is currently selected as the mock location app. This is only a hint
     * for the UI; the definitive test is trying to register a test provider.
     */
    @Suppress("DEPRECATION")
    fun isSelectedMockLocationApp(context: Context): Boolean? = try {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return null
        appOps.unsafeCheckOpNoThrow("android:mock_location", Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        null
    }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

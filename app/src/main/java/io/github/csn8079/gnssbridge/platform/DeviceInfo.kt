package io.github.csn8079.gnssbridge.platform

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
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

    /**
     * Screen and network as they are right now, for the log lines that record why a stream
     * stopped: whether the screen was off, when radios doze, and which network carried it.
     */
    fun surroundings(context: Context): String {
        val power = context.getSystemService(PowerManager::class.java)
        val screen = when {
            power?.isInteractive == true -> "on"
            power?.isDeviceIdleMode == true -> "off,doze"
            else -> "off"
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        return "screen=$screen network=${describeNetwork(capabilities)}"
    }

    /** The kind of network behind [capabilities], with whether the system found internet on it. */
    fun describeNetwork(capabilities: NetworkCapabilities?): String {
        if (capabilities == null) return "none"
        val kind = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        val internet = if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "" else ",no-internet"
        return kind + internet
    }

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

    /** "Allow all the time"; the only form of location access a service started from the background may use. */
    fun hasBackgroundLocation(context: Context): Boolean = granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    fun hasBluetooth(context: Context): Boolean = granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    /**
     * Whether "nearby devices" is granted without a foreground-only restriction. Stock Android
     * only knows "allowed", but some systems (HyperOS among them) also offer "while using the app"
     * for it, which stops covering the app once it is in the background, where the services run.
     */
    fun hasBackgroundBluetooth(context: Context): Boolean =
        granted(context, Manifest.permission.BLUETOOTH_CONNECT) && isUnrestricted(bluetoothConnectOp(context, raw = true))

    fun hasCamera(context: Context): Boolean = granted(context, Manifest.permission.CAMERA)

    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false

    /**
     * Whether the user lets this app see precise positions, as opposed to Android 12's
     * "approximate" only, which hides the GPS provider from the app.
     *
     * The app-op mode is read raw, that is without regard to whether the app is in the foreground
     * at the moment: a "while using the app" grant is stored as a foreground-only mode, which the
     * resolved check reports as "ignored" in the background, where a service restarted after
     * process death and the boot receiver both run.
     */
    fun isPreciseLocationAllowed(context: Context): Boolean {
        val mode = op(context, "android:fine_location", raw = true)
        return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_FOREGROUND || mode == AppOpsManager.MODE_DEFAULT
    }

    /** For the diagnostics: "precise" or "approximate", with the app-op modes as the system stores and resolves them. */
    fun describeLocationAccess(context: Context): String {
        val verdict = if (isPreciseLocationAllowed(context)) "precise" else "approximate"
        return "$verdict (fine location app op: stored ${op(context, "android:fine_location", raw = true)}, resolved ${op(context, "android:fine_location", raw = false)})"
    }

    /**
     * For the diagnostics and the "allow all the time" advice: "always", "foreground" or "denied",
     * with the app-op modes as the system stores and resolves them.
     */
    fun describeBluetoothAccess(context: Context): String {
        if (!hasBluetooth(context)) return "denied"
        val verdict = if (hasBackgroundBluetooth(context)) "always" else "foreground"
        return "$verdict (nearby devices app op: stored ${bluetoothConnectOp(context, raw = true)}, resolved ${bluetoothConnectOp(context, raw = false)})"
    }

    private fun isUnrestricted(mode: Int): Boolean =
        mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT

    @Suppress("DEPRECATION")
    private fun bluetoothConnectOp(context: Context, raw: Boolean): Int = op(context, OP_BLUETOOTH_CONNECT, raw)

    // unsafeCheckOpRawNoThrow is the only public way to read an app op's mode without recording
    // an attribution event, which is exactly what a passive UI check should do.
    @Suppress("DEPRECATION")
    private fun op(context: Context, name: String, raw: Boolean): Int {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return AppOpsManager.MODE_DEFAULT
        val uid = Process.myUid()
        val mode = if (raw) {
            appOps.unsafeCheckOpRawNoThrow(name, uid, context.packageName)
        } else {
            appOps.unsafeCheckOpNoThrow(name, uid, context.packageName)
        }
        return if (mode == AppOpsManager.MODE_ERRORED) AppOpsManager.MODE_DEFAULT else mode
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

    // The public constant for this app op is not in the SDK; the string is what the system records.
    private const val OP_BLUETOOTH_CONNECT = "android:bluetooth_connect"
}

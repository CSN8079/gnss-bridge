package io.github.csn8079.gnssbridge.platform

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * A partial wake lock and a Wi-Fi lock, held for as long as a role streams, so that the stream
 * also flows with the screen off. The wake lock keeps the device computing; the Wi-Fi lock keeps
 * the Wi-Fi chip from dozing, which matters on both ends: a phone whose chip dozes stops passing
 * traffic for the tablets on its hotspot, and a tablet whose chip dozes stops hearing the phone.
 *
 * The wake lock is leased rather than held outright, so that a service that vanishes without
 * releasing it loses it when the lease runs out. A Wi-Fi lock has no lease, but the system drops
 * it with the process.
 */
class KeepAwake(private val context: Context, private val name: String) {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    val isHeld: Boolean get() = wakeLock?.isHeld == true

    /** Whether the Wi-Fi lock is held; unlike the wake lock it has no lease. */
    val isHoldingWifi: Boolean get() = wifiLock?.isHeld == true

    /** Takes both locks; the wake lock for [leaseMs], which [renew] extends. */
    fun acquire(leaseMs: Long) {
        if (wakeLock == null) {
            wakeLock = context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GnssBridge:$name")
                ?.apply { setReferenceCounted(false) }
        }
        if (wifiLock == null) {
            // Low latency is the only mode that rules out power save; the phone's hotspot needs that.
            wifiLock = context.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "GnssBridge:$name")
                ?.apply { setReferenceCounted(false) }
        }
        // Taking a held wake lock again only moves its expiry.
        wakeLock?.acquire(leaseMs)
        wifiLock?.let { if (!it.isHeld) it.acquire() }
    }

    fun renew(leaseMs: Long) {
        if (wakeLock?.isHeld == true) wakeLock?.acquire(leaseMs)
    }

    fun release() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }
}

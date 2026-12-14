package io.github.csn8079.gnssbridge.sender

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.location.OnNmeaMessageListener
import androidx.core.content.ContextCompat
import io.github.csn8079.gnssbridge.platform.DiagLog
import java.util.concurrent.Executors

/**
 * Subscribes to the phone's location providers and reports every fix as it arrives.
 *
 * GPS is requested with the fastest cadence the chipset offers and without batching, so that
 * the tablet sees each fix with the least possible delay. Network fixes are requested as a
 * secondary source for a quick first position and for indoors.
 */
class PhoneLocationSource(private val context: Context) {
    interface Callback {
        fun onLocation(location: Location, source: Int)

        fun onGnssStatus(visible: Int, used: Int, ttffMs: Long, active: Boolean)

        fun onNmea(sentence: String)
    }

    class Settings(val intervalMs: Long, val includeNetwork: Boolean, val forwardNmea: Boolean)

    private val locationManager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GnssBridge-Location").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    @Volatile
    private var callback: Callback? = null

    @Volatile
    var ttffMs: Long = 0
        private set

    @Volatile
    var gnssActive: Boolean = false
        private set

    @Volatile
    private var lastSatelliteStatus: GnssStatus? = null

    private val listener = LocationListener { location ->
        callback?.onLocation(location, FixMapper.sourceOf(location.provider))
    }

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onStarted() {
            gnssActive = true
            publishStatus()
        }

        override fun onStopped() {
            gnssActive = false
            publishStatus()
        }

        override fun onFirstFix(ttffMillis: Int) {
            ttffMs = ttffMillis.toLong()
            publishStatus()
        }

        override fun onSatelliteStatusChanged(status: GnssStatus) {
            lastSatelliteStatus = status
            publishStatus()
        }
    }

    private val nmeaListener = OnNmeaMessageListener { message, _ -> callback?.onNmea(message) }

    /**
     * (Re)subscribes. Returns false when the GPS registration itself failed, which only
     * happens without permission or on a device without a GPS provider at all.
     */
    fun start(intervalMs: Long, includeNetwork: Boolean, forwardNmea: Boolean, callback: Callback): Boolean {
        unregister()
        this.callback = callback
        return register(Settings(intervalMs, includeNetwork, forwardNmea))
    }

    fun stop() {
        callback = null
        unregister()
    }

    /** Latest satellite snapshot, or null when the engine has not reported one. */
    fun satelliteStatus(): GnssStatus? = lastSatelliteStatus

    private fun register(config: Settings): Boolean {
        // The user can withdraw the permission while we are running; the framework then throws.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            DiagLog.e(TAG, "not registering for location: precise location permission missing")
            return false
        }
        var gpsOk = false
        try {
            val gps = LocationRequest.Builder(config.intervalMs)
                .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                // Accept faster fixes than the nominal interval whenever the chipset produces them.
                .setMinUpdateIntervalMillis(MIN_UPDATE_MS)
                .setMinUpdateDistanceMeters(0f)
                // Deliver immediately instead of batching; every 100 ms of delay matters for navigation.
                .setMaxUpdateDelayMillis(0L)
                .build()
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, gps, executor, listener)
            gpsOk = true
        } catch (e: SecurityException) {
            DiagLog.e(TAG, "GPS registration refused: location permission revoked")
        } catch (e: Exception) {
            DiagLog.e(TAG, "GPS registration failed", e)
        }

        if (config.includeNetwork) {
            try {
                val network = LocationRequest.Builder(maxOf(NETWORK_INTERVAL_MS, config.intervalMs))
                    .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                    .setMinUpdateDistanceMeters(0f)
                    .setMaxUpdateDelayMillis(0L)
                    .build()
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, network, executor, listener)
            } catch (e: Exception) {
                // Plenty of devices run with network location disabled; GPS alone is fine.
                DiagLog.w(TAG, "Network location not available: $e")
            }
        }

        try {
            locationManager.registerGnssStatusCallback(executor, gnssCallback)
        } catch (e: Exception) {
            DiagLog.w(TAG, "GNSS status callback unavailable: $e")
        }
        if (config.forwardNmea) {
            try {
                locationManager.addNmeaListener(executor, nmeaListener)
            } catch (e: Exception) {
                DiagLog.w(TAG, "NMEA listener unavailable: $e")
            }
        }
        return gpsOk
    }

    private fun unregister() {
        runCatching { locationManager.removeUpdates(listener) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssCallback) }
        runCatching { locationManager.removeNmeaListener(nmeaListener) }
        lastSatelliteStatus = null
        gnssActive = false
    }

    private fun publishStatus() {
        val status = lastSatelliteStatus
        val visible = status?.satelliteCount ?: 0
        var used = 0
        if (status != null) {
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
        }
        callback?.onGnssStatus(visible, used, ttffMs, gnssActive)
    }

    private companion object {
        const val TAG = "location"
        const val MIN_UPDATE_MS = 100L
        const val NETWORK_INTERVAL_MS = 2_000L
    }
}

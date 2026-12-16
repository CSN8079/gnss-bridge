package io.github.csn8079.gnssbridge.receiver

import android.os.Bundle
import io.github.csn8079.gnssbridge.proto.SatInfo
import io.github.csn8079.gnssbridge.proto.Sats
import io.github.csn8079.gnssbridge.proto.Status
import kotlin.math.roundToInt

/**
 * What the phone knows about its GNSS that an `android.location.Location` has no field for: the
 * satellite list, the NMEA sentences, and the phone's battery and fix state.
 *
 * The receiver attaches these to every location it injects, so that another app with location
 * permission — GNSS状态 in particular — reads them straight from the system location instead of
 * opening a second connection to the phone. The key names and the encodings are a contract with
 * those apps; they are documented in docs/PROTOCOL.md under "附带数据".
 */
object LocationExtras {
    /** Bumped whenever the meaning of a key changes. Readers take only a version they know. */
    const val VERSION = 1

    const val KEY_VERSION = "gb.v"
    const val KEY_RTT_MS = "gb.rtt"
    const val KEY_BATTERY_PCT = "gb.bat"
    const val KEY_CHARGING = "gb.chg"
    const val KEY_LOCATION_ENABLED = "gb.loc"
    const val KEY_TTFF_MS = "gb.ttff"
    const val KEY_UPTIME_MS = "gb.up"
    const val KEY_SATS_USED = "gb.suu"
    const val KEY_SATS_VISIBLE = "gb.suv"
    const val KEY_FIX_RATE_HUNDREDTHS = "gb.rate"
    const val KEY_SV_ID = "gb.sv.id"
    const val KEY_SV_CONSTELLATION = "gb.sv.c"
    const val KEY_SV_CN0 = "gb.sv.cn0"
    const val KEY_SV_ELEVATION = "gb.sv.el"
    const val KEY_SV_AZIMUTH = "gb.sv.az"
    const val KEY_SV_FLAGS = "gb.sv.f"
    const val KEY_NMEA = "gb.nmea"

    /** Stands in for "no value" in the fixed-point arrays. */
    const val NONE = Int.MIN_VALUE

    /** Bits of the per-satellite flags, the same as in the SATS message. */
    const val FLAG_USED_IN_FIX = 1
    const val FLAG_HAS_EPHEMERIS = 2
    const val FLAG_HAS_ALMANAC = 4

    /** The most NMEA sentences one location carries. */
    private const val MAX_NMEA = 120

    /** Everything a carried Bundle says. */
    data class Decoded(
        val satellites: List<SatInfo>,
        val nmea: List<String>,
        val status: Status?,
        val rttMs: Int,
    )

    /** Packs the three sources into one Bundle; null when there is nothing to carry. */
    fun encode(sats: Sats?, nmea: List<String>, status: Status?, rttMs: Int): Bundle? {
        if (sats == null && nmea.isEmpty() && status == null && rttMs < 0) return null
        return Bundle().apply {
            putInt(KEY_VERSION, VERSION)
            if (rttMs >= 0) putInt(KEY_RTT_MS, rttMs)
            status?.let {
                putInt(KEY_BATTERY_PCT, it.batteryPct)
                putBoolean(KEY_CHARGING, it.charging)
                putBoolean(KEY_LOCATION_ENABLED, it.locationEnabled)
                putLong(KEY_TTFF_MS, it.timeToFirstFixMs)
                putLong(KEY_UPTIME_MS, it.uptimeMs)
                putInt(KEY_SATS_USED, it.satellitesUsed)
                putInt(KEY_SATS_VISIBLE, it.satellitesVisible)
                putInt(KEY_FIX_RATE_HUNDREDTHS, it.fixRateHundredths)
            }
            val list = sats?.satellites.orEmpty()
            if (list.isNotEmpty()) {
                putIntArray(KEY_SV_ID, IntArray(list.size) { list[it].svid })
                putIntArray(KEY_SV_CONSTELLATION, IntArray(list.size) { list[it].constellation })
                putIntArray(KEY_SV_CN0, IntArray(list.size) { fixed(list[it].cn0DbHz) })
                putIntArray(KEY_SV_ELEVATION, IntArray(list.size) { fixed(list[it].elevationDeg) })
                putIntArray(KEY_SV_AZIMUTH, IntArray(list.size) { fixed(list[it].azimuthDeg) })
                putIntArray(KEY_SV_FLAGS, IntArray(list.size) { i ->
                    var f = 0
                    if (list[i].usedInFix) f = f or FLAG_USED_IN_FIX
                    if (list[i].hasEphemeris) f = f or FLAG_HAS_EPHEMERIS
                    if (list[i].hasAlmanac) f = f or FLAG_HAS_ALMANAC
                    f
                })
            }
            if (nmea.isNotEmpty()) putStringArray(KEY_NMEA, nmea.take(MAX_NMEA).toTypedArray())
        }
    }

    /**
     * Reads a Bundle written by [encode]. Null when it carries nothing of ours, or comes from a
     * version this build does not know; a reader must then get by without rather than guess.
     */
    fun decode(extras: Bundle?): Decoded? {
        if (extras == null || !extras.containsKey(KEY_VERSION) || extras.getInt(KEY_VERSION) != VERSION) return null
        val ids = extras.getIntArray(KEY_SV_ID)
        val constellations = extras.getIntArray(KEY_SV_CONSTELLATION)
        val cn0 = extras.getIntArray(KEY_SV_CN0)
        val elevation = extras.getIntArray(KEY_SV_ELEVATION)
        val azimuth = extras.getIntArray(KEY_SV_AZIMUTH)
        val flags = extras.getIntArray(KEY_SV_FLAGS)
        val satellites = if (ids == null) emptyList() else ids.indices.map { i ->
            val f = flags?.getOrNull(i) ?: 0
            SatInfo(
                svid = ids[i],
                constellation = constellations?.getOrNull(i) ?: 0,
                cn0DbHz = real(cn0?.getOrNull(i)),
                elevationDeg = real(elevation?.getOrNull(i)),
                azimuthDeg = real(azimuth?.getOrNull(i)),
                usedInFix = f and FLAG_USED_IN_FIX != 0,
                hasEphemeris = f and FLAG_HAS_EPHEMERIS != 0,
                hasAlmanac = f and FLAG_HAS_ALMANAC != 0,
            )
        }
        val status = if (extras.containsKey(KEY_BATTERY_PCT)) Status(
            batteryPct = extras.getInt(KEY_BATTERY_PCT),
            charging = extras.getBoolean(KEY_CHARGING),
            satellitesVisible = extras.getInt(KEY_SATS_VISIBLE),
            satellitesUsed = extras.getInt(KEY_SATS_USED),
            timeToFirstFixMs = extras.getLong(KEY_TTFF_MS),
            uptimeMs = extras.getLong(KEY_UPTIME_MS),
            locationEnabled = extras.getBoolean(KEY_LOCATION_ENABLED),
            fixRateHundredths = extras.getInt(KEY_FIX_RATE_HUNDREDTHS),
        ) else {
            null
        }
        return Decoded(
            satellites = satellites,
            // Written as a String array, so it has to be read back as one: Bundle keeps the two
            // representations apart and answers null when they differ.
            nmea = extras.getStringArray(KEY_NMEA)?.filterNotNull()?.toList() ?: emptyList(),
            status = status,
            rttMs = extras.getInt(KEY_RTT_MS, -1),
        )
    }

    /** Degrees or dB-Hz as an integer hundredth; NaN and infinities become [NONE]. */
    private fun fixed(value: Float): Int = if (value.isFinite()) (value * 100f).roundToInt() else NONE

    private fun real(hundredths: Int?): Float = if (hundredths == null || hundredths == NONE) Float.NaN else hundredths / 100f
}

/**
 * The latest satellite list, phone status and NMEA sentences, fed by the session and drained by
 * the injector: each injected location takes the sentences collected since the previous one.
 */
class LocationExtrasBuffer {
    private val lock = Any()
    private var sats: Sats? = null
    private var satsAtMs = 0L
    private val nmea = ArrayList<String>()
    private var status: Status? = null

    /** Round trip to the phone in milliseconds, or -1 while it is unknown. */
    @Volatile
    var rttMs: Int = -1

    fun onSats(sats: Sats, nowMs: Long) = synchronized(lock) {
        this.sats = sats
        satsAtMs = nowMs
    }

    fun onNmea(sentence: String) = synchronized(lock) {
        nmea += sentence
        while (nmea.size > MAX_PENDING_NMEA) nmea.removeAt(0)
    }

    fun onStatus(status: Status) = synchronized(lock) { this.status = status }

    /** Forgets everything, e.g. because the phone went away or another one took over. */
    fun clear() = synchronized(lock) {
        sats = null
        satsAtMs = 0L
        nmea.clear()
        status = null
        rttMs = -1
    }

    /**
     * The extras for the next location. A satellite list older than [SATS_TTL_MS] is left out
     * rather than passed off as current: the phone sends one every two seconds while its engine
     * reports, so a long silence means it has stopped.
     */
    fun take(nowMs: Long): Bundle? = synchronized(lock) {
        if (sats != null && nowMs - satsAtMs > SATS_TTL_MS) sats = null
        val bundle = LocationExtras.encode(sats, nmea, status, rttMs)
        nmea.clear()
        bundle
    }

    private companion object {
        const val SATS_TTL_MS = 10_000L

        /** Sentences waiting for the next fix; a slow fix rate must not let these grow without bound. */
        const val MAX_PENDING_NMEA = 120
    }
}

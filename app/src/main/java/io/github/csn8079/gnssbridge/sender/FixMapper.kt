package io.github.csn8079.gnssbridge.sender

import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import io.github.csn8079.gnssbridge.proto.Fix
import io.github.csn8079.gnssbridge.proto.Source

/** Converts Android [Location] objects to the wire representation. */
object FixMapper {
    fun sourceOf(provider: String?): Int = when (provider) {
        LocationManager.GPS_PROVIDER -> Source.GPS
        LocationManager.NETWORK_PROVIDER -> Source.NETWORK
        "fused" -> Source.FUSED
        "passive" -> Source.PASSIVE
        else -> Source.OTHER
    }

    fun toFix(location: Location, sequence: Long): Fix = Fix(
        source = sourceOf(location.provider),
        latE7 = Math.round(location.latitude * 1e7),
        lonE7 = Math.round(location.longitude * 1e7),
        accuracyM = location.accuracy,
        timeUtcMs = location.time,
        elapsedNs = location.elapsedRealtimeNanos,
        ageMs = ageMs(location).toInt(),
        sequence = sequence,
        altitudeM = location.altitude.takeIf { location.hasAltitude() }?.toFloat(),
        speedMps = location.speed.takeIf { location.hasSpeed() },
        bearingDeg = location.bearing.takeIf { location.hasBearing() },
        verticalAccM = location.verticalAccuracyMeters.takeIf { location.hasVerticalAccuracy() },
        speedAccMps = location.speedAccuracyMetersPerSecond.takeIf { location.hasSpeedAccuracy() },
        bearingAccDeg = location.bearingAccuracyDegrees.takeIf { location.hasBearingAccuracy() },
        satellites = location.extras?.getInt("satellites", -1)?.takeIf { it >= 0 },
    )

    /** How old the fix was by the time it is transmitted, clamped to the wire field's range. */
    private fun ageMs(location: Location): Long =
        ((SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L).coerceIn(0L, 0xFFFFL)
}

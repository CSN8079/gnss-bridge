package io.github.csn8079.gnssbridge.proto

/** Frame type identifiers. The values are part of the wire protocol and must never be reordered. */
object MsgType {
    /** Receiver → sender, plaintext. Starts every session. */
    const val HELLO = 0x01

    /** Sender → receiver, plaintext. Carries the sender's ephemeral key and nonce. */
    const val CHALLENGE = 0x02

    /** Receiver → sender. PIN proof when the receiver is not paired yet. */
    const val AUTH = 0x03

    /** Sender → receiver. Session accepted. */
    const val WELCOME = 0x04

    /** Sender → receiver. The receiver's credentials were refused. */
    const val REJECT = 0x05

    /** Receiver → sender. Key confirmation; the last handshake frame. */
    const val CONFIRM = 0x06

    /** Sender → receiver. One location fix. */
    const val FIX = 0x10

    /** Sender → receiver. Battery, GNSS and link health. */
    const val STATUS = 0x11

    /** Sender → receiver. One raw NMEA 0183 sentence. */
    const val NMEA = 0x12

    /** Sender → receiver. Satellite detail list. */
    const val SATS = 0x13

    /** Either direction. Keepalive; the peer answers with [PONG]. */
    const val PING = 0x20
    const val PONG = 0x21

    /** Either direction. Announces a clean shutdown. */
    const val BYE = 0x30
}

/** Version of the protocol spoken by this build. Peers on other versions are refused. */
const val PROTOCOL_VERSION = 1

/** Size in bytes of pairing tokens, HMAC outputs and ECDSA-less P-256 shared secrets. */
const val TOKEN_BYTES = 32

/** Which system location provider produced a fix. */
object Source {
    const val GPS = 1
    const val NETWORK = 2
    const val FUSED = 3
    const val PASSIVE = 4
    const val OTHER = 5

    fun name(source: Int): String = when (source) {
        GPS -> "GPS"
        NETWORK -> "network"
        FUSED -> "fused"
        PASSIVE -> "passive"
        else -> "other"
    }
}

object FixFlag {
    const val HAS_ALTITUDE = 1
    const val HAS_SPEED = 1 shl 1
    const val HAS_BEARING = 1 shl 2
    const val HAS_VERTICAL_ACCURACY = 1 shl 3
    const val HAS_SPEED_ACCURACY = 1 shl 4
    const val HAS_BEARING_ACCURACY = 1 shl 5
    const val HAS_SATELLITES = 1 shl 6
}

object RejectReason {
    const val BAD_PIN = 1
    const val BAD_TOKEN = 2
    const val BUSY = 3
    const val UNSUPPORTED_VERSION = 4
    const val TOO_MANY_ATTEMPTS = 5
}

/**
 * A single location fix.
 *
 * Coordinates are stored as signed 1e-7 degrees (about 1 cm at the equator). Optional fields
 * are present when the corresponding [FixFlag] bit is set and are then laid out in the order
 * they are declared on this class.
 */
data class Fix(
    val source: Int,
    val latE7: Long,
    val lonE7: Long,
    val accuracyM: Float,
    val timeUtcMs: Long,
    val elapsedNs: Long,
    /** Age of the fix, in milliseconds, measured on the sender when it was transmitted. */
    val ageMs: Int,
    val sequence: Long,
    val altitudeM: Float? = null,
    val speedMps: Float? = null,
    val bearingDeg: Float? = null,
    val verticalAccM: Float? = null,
    val speedAccMps: Float? = null,
    val bearingAccDeg: Float? = null,
    val satellites: Int? = null,
    /** Local only (never encoded): true for a dead-reckoned fix produced by the receiver. */
    val extrapolated: Boolean = false,
) {
    val latitude: Double get() = latE7 / 1e7
    val longitude: Double get() = lonE7 / 1e7

    val flags: Int
        get() {
            var f = 0
            if (altitudeM != null) f = f or FixFlag.HAS_ALTITUDE
            if (speedMps != null) f = f or FixFlag.HAS_SPEED
            if (bearingDeg != null) f = f or FixFlag.HAS_BEARING
            if (verticalAccM != null) f = f or FixFlag.HAS_VERTICAL_ACCURACY
            if (speedAccMps != null) f = f or FixFlag.HAS_SPEED_ACCURACY
            if (bearingAccDeg != null) f = f or FixFlag.HAS_BEARING_ACCURACY
            if (satellites != null) f = f or FixFlag.HAS_SATELLITES
            return f
        }

    fun encode(): ByteArray {
        val w = ByteWriter(80)
        w.u8(source).u8(flags)
        w.i64(latE7).i64(lonE7).f32(accuracyM)
        w.i64(timeUtcMs).i64(elapsedNs).u16(ageMs.coerceIn(0, 0xFFFF)).u32(sequence and 0xFFFFFFFFL)
        altitudeM?.let(w::f32)
        speedMps?.let(w::f32)
        bearingDeg?.let(w::f32)
        verticalAccM?.let(w::f32)
        speedAccMps?.let(w::f32)
        bearingAccDeg?.let(w::f32)
        satellites?.let { w.u8(it.coerceIn(0, 0xFF)) }
        return w.toByteArray()
    }

    companion object {
        fun decode(r: ByteReader): Fix {
            val source = r.u8()
            val flags = r.u8()
            val lat = r.i64()
            val lon = r.i64()
            val accuracy = r.f32()
            val time = r.i64()
            val elapsed = r.i64()
            val age = r.u16()
            val sequence = r.u32()
            var altitude: Float? = null
            var speed: Float? = null
            var bearing: Float? = null
            var verticalAcc: Float? = null
            var speedAcc: Float? = null
            var bearingAcc: Float? = null
            var satellites: Int? = null
            if (flags and FixFlag.HAS_ALTITUDE != 0) altitude = r.f32()
            if (flags and FixFlag.HAS_SPEED != 0) speed = r.f32()
            if (flags and FixFlag.HAS_BEARING != 0) bearing = r.f32()
            if (flags and FixFlag.HAS_VERTICAL_ACCURACY != 0) verticalAcc = r.f32()
            if (flags and FixFlag.HAS_SPEED_ACCURACY != 0) speedAcc = r.f32()
            if (flags and FixFlag.HAS_BEARING_ACCURACY != 0) bearingAcc = r.f32()
            if (flags and FixFlag.HAS_SATELLITES != 0) satellites = r.u8()
            r.expectEnd()
            return Fix(
                source, lat, lon, accuracy, time, elapsed, age, sequence,
                altitude, speed, bearing, verticalAcc, speedAcc, bearingAcc, satellites,
            )
        }
    }
}

/**
 * First frame of a session. `ephPub` is an X.509-encoded P-256 public key.
 *
 * [tokenProof] is an HMAC over [core] keyed with a previously issued pairing token, or null
 * if this receiver has never paired with that sender.
 */
class Hello(
    val deviceId: String,
    val deviceName: String,
    val ephPub: ByteArray,
    val tokenProof: ByteArray?,
    /** Bytes of [core] as parsed from the wire, so that decoding does not re-encode. */
    parsedCore: ByteArray? = null,
) {
    /** The fields that are bound into every proof and into the transcript hash. */
    val core: ByteArray = parsedCore ?: ByteWriter(160)
        .u8(PROTOCOL_VERSION)
        .str(deviceId)
        .str(deviceName)
        .bytes16(ephPub)
        .toByteArray()

    fun encode(): ByteArray {
        val w = ByteWriter()
        w.raw(core)
        w.u8(if (tokenProof != null) 1 else 0)
        tokenProof?.let { w.raw(it) }
        return w.toByteArray()
    }

    companion object {
        fun decode(r: ByteReader): Hello {
            val start = r.position
            val version = r.u8()
            if (version != PROTOCOL_VERSION) throw ProtocolException("unsupported protocol version $version")
            val deviceId = r.str()
            val deviceName = r.str()
            val ephPub = r.bytes16()
            val core = r.slice(start, r.position)
            val hasProof = r.u8()
            val tokenProof = if (hasProof and 1 != 0) {
                if (ephPub.isEmpty()) throw ProtocolException("HELLO without an ephemeral key")
                r.raw(TOKEN_BYTES)
            } else {
                null
            }
            r.expectEnd()
            return Hello(deviceId, deviceName, ephPub, tokenProof, core)
        }
    }
}

/** Sender's reply to [Hello]. Plain text because keys are not established yet. */
class Challenge(
    val ephPub: ByteArray,
    val nonce: ByteArray,
    val senderId: String,
    val senderName: String,
    /** True when [Hello.tokenProof] matched a token the sender issued earlier. */
    val paired: Boolean,
) {
    fun encode(): ByteArray = ByteWriter(160)
        .bytes16(ephPub)
        .raw(nonce)
        .str(senderId)
        .str(senderName)
        .u8(if (paired) 1 else 0)
        .toByteArray()

    companion object {
        const val NONCE_BYTES = 16

        fun decode(r: ByteReader): Challenge {
            val ephPub = r.bytes16()
            val nonce = r.raw(NONCE_BYTES)
            val senderId = r.str()
            val senderName = r.str()
            val paired = r.u8() == 1
            r.expectEnd()
            return Challenge(ephPub, nonce, senderId, senderName, paired)
        }
    }
}

/** PIN proof for an unpaired receiver. */
class Auth(val pinProof: ByteArray) {
    fun encode(): ByteArray = pinProof.copyOf()

    companion object {
        fun decode(r: ByteReader): Auth = Auth(r.raw(TOKEN_BYTES)).also { r.expectEnd() }
    }
}

/**
 * Session acceptance.
 *
 * Exactly one of [newToken] / [senderProof] is present: a freshly paired receiver gets a
 * [newToken]; an already paired receiver gets a [senderProof] demonstrating that the sender
 * still holds the token (so an impostor cannot talk it into a session).
 */
class Welcome(
    val senderId: String,
    val senderName: String,
    val newToken: ByteArray?,
    val senderProof: ByteArray?,
) {
    fun encode(): ByteArray {
        val w = ByteWriter(120)
        w.str(senderId).str(senderName)
        w.u8(if (newToken != null) 1 else 0)
        w.u8(if (senderProof != null) 1 else 0)
        newToken?.let(w::raw)
        senderProof?.let(w::raw)
        return w.toByteArray()
    }

    companion object {
        fun decode(r: ByteReader): Welcome {
            val senderId = r.str()
            val senderName = r.str()
            val hasToken = r.u8()
            val hasProof = r.u8()
            val token = if (hasToken == 1) r.raw(TOKEN_BYTES) else null
            val proof = if (hasProof == 1) r.raw(TOKEN_BYTES) else null
            r.expectEnd()
            return Welcome(senderId, senderName, token, proof)
        }
    }
}

/** The sender refused the session. */
class Reject(val reason: Int, val message: String) {
    fun encode(): ByteArray = ByteWriter().u8(reason).str(message).toByteArray()

    companion object {
        fun decode(r: ByteReader) = Reject(r.u8(), r.str()).also { r.expectEnd() }
    }
}

/** Battery, GNSS and link health of the sender. */
data class Status(
    /** 0..100, or -1 when unknown. */
    val batteryPct: Int,
    val charging: Boolean,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val timeToFirstFixMs: Long,
    val uptimeMs: Long,
    val locationEnabled: Boolean,
    /** Fixes per second the sender is currently producing. Fixed point, 1/100 Hz. */
    val fixRateHundredths: Int,
) {
    fun encode(): ByteArray = ByteWriter(32)
        .u8(if (batteryPct < 0) 0xFF else batteryPct.coerceIn(0, 100))
        .u8(if (charging) 1 else 0)
        .u8(satellitesVisible.coerceIn(0, 0xFF))
        .u8(satellitesUsed.coerceIn(0, 0xFF))
        .u32(timeToFirstFixMs.coerceIn(0, 0xFFFFFFFFL))
        .u64(uptimeMs)
        .u8(if (locationEnabled) 1 else 0)
        .u16(fixRateHundredths.coerceIn(0, 0xFFFF))
        .toByteArray()

    companion object {
        fun decode(r: ByteReader): Status {
            val battery = r.u8()
            val charging = r.u8() == 1
            val visible = r.u8()
            val used = r.u8()
            val ttff = r.u32()
            val uptime = r.u64()
            val locationEnabled = r.u8() == 1
            val rate = r.u16()
            r.expectEnd()
            return Status(if (battery == 0xFF) -1 else battery, charging, visible, used, ttff, uptime, locationEnabled, rate)
        }
    }
}

/** One NMEA 0183 sentence without its line terminator. */
class Nmea(val sentence: String) {
    fun encode(): ByteArray = ByteWriter(sentence.length + 2).str(sentence).toByteArray()

    companion object {
        fun decode(r: ByteReader) = Nmea(r.str()).also { r.expectEnd() }
    }
}

data class SatInfo(
    val svid: Int,
    val constellation: Int,
    val cn0DbHz: Float,
    val elevationDeg: Float,
    val azimuthDeg: Float,
    val usedInFix: Boolean,
    val hasEphemeris: Boolean,
    val hasAlmanac: Boolean,
)

/** Satellite detail snapshot, sent at a low rate for the diagnostics screen. */
data class Sats(val satellites: List<SatInfo>) {
    fun encode(): ByteArray {
        val w = ByteWriter(8 * satellites.size + 1)
        w.u8(satellites.size)
        satellites.forEach {
            w.u16(it.svid).u8(it.constellation).f32(it.cn0DbHz).f32(it.elevationDeg).f32(it.azimuthDeg)
            var f = 0
            if (it.usedInFix) f = f or 1
            if (it.hasEphemeris) f = f or 2
            if (it.hasAlmanac) f = f or 4
            w.u8(f)
        }
        return w.toByteArray()
    }

    companion object {
        fun decode(r: ByteReader): Sats {
            val count = r.u8()
            val list = ArrayList<SatInfo>(count)
            repeat(count) {
                val svid = r.u16()
                val constellation = r.u8()
                val cn0 = r.f32()
                val elevation = r.f32()
                val azimuth = r.f32()
                val flags = r.u8()
                list += SatInfo(svid, constellation, cn0, elevation, azimuth, flags and 1 != 0, flags and 2 != 0, flags and 4 != 0)
            }
            r.expectEnd()
            return Sats(list)
        }
    }
}

class Ping(val nonce: Long) {
    fun encode(): ByteArray = ByteWriter(8).u64(nonce).toByteArray()

    companion object {
        fun decode(r: ByteReader) = Ping(r.u64()).also { r.expectEnd() }
    }
}

class Pong(val nonce: Long) {
    fun encode(): ByteArray = ByteWriter(8).u64(nonce).toByteArray()

    companion object {
        fun decode(r: ByteReader) = Pong(r.u64()).also { r.expectEnd() }
    }
}

class Bye(val reason: String) {
    fun encode(): ByteArray = ByteWriter().str(reason).toByteArray()

    companion object {
        fun decode(r: ByteReader) = Bye(r.str()).also { r.expectEnd() }
    }
}

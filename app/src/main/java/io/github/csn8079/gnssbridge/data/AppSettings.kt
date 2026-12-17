package io.github.csn8079.gnssbridge.data

import android.content.Context
import androidx.annotation.VisibleForTesting
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How the receiver looks for the phone. */
enum class ConnectMode {
    /** Gateway of the current Wi-Fi/hotspot first, then UDP discovery. */
    AUTO,

    /** Only the address typed by the user. */
    MANUAL,

    /** Only the Bluetooth RFCOMM transport. */
    BLUETOOTH,
}

/** Light or dark colours, chosen by the user instead of only by the system setting. */
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK;

    /** Whether the dark palette is shown, given whether the system itself is in dark mode. */
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

/** Everything the user can configure. Values are persisted as individual preference entries. */
data class Prefs(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** TCP and UDP discovery port used by the sender. */
    val tcpPort: Int = DEFAULT_PORT,
    /** Requested interval between location updates on the phone. */
    val senderIntervalMs: Long = 1_000L,
    /** Also forward the phone's network (Wi-Fi/cell) fixes, not just GNSS. */
    val senderIncludeNetwork: Boolean = true,
    /** Also accept receivers over Bluetooth. */
    val senderBluetooth: Boolean = false,
    /** Forward raw NMEA sentences (for the diagnostics view and NMEA output). */
    val senderForwardNmea: Boolean = true,
    /** Hold a partial wake lock so that streaming survives the screen turning off. */
    val senderKeepAwake: Boolean = true,
    val senderAutostart: Boolean = false,
    /** The user wants the sender running; restored after process death and on boot. */
    val senderEnabled: Boolean = false,

    val receiverAutostart: Boolean = false,
    /** The user wants the receiver running; restored after process death and on boot. */
    val receiverEnabled: Boolean = false,
    /** Hold a wake lock and a Wi-Fi lock so that the stream also flows with this device's screen off. */
    val receiverKeepAwake: Boolean = true,
    val connectMode: ConnectMode = ConnectMode.AUTO,
    /** "host:port" used in [ConnectMode.MANUAL]. */
    val manualTarget: String = "",
    /** Bluetooth MAC address used in [ConnectMode.BLUETOOTH]. */
    val bluetoothAddress: String = "",
    /** Interpolate between fixes so that apps see a smoother, faster position stream. */
    val smoothing: Boolean = false,
    /** Positions per second while smoothing, measurements and estimates together. */
    val smoothingRateHz: Int = 5,
    /** Without a fix for this long the receiver reports the signal as lost. */
    val staleAfterMs: Long = 5_000L,
    /** Re-broadcast received NMEA sentences over UDP for other apps. */
    val forwardNmea: Boolean = false,
    val nmeaTarget: String = "255.255.255.255:10110",
) {
    companion object {
        const val DEFAULT_PORT = 47890
        /** Requested GNSS interval on the phone. 100 ms is the floor of common chipsets; slower ones simply repeat less often. */
        val INTERVAL_CHOICES: List<Long> = listOf(100L, 200L, 500L, 1_000L, 2_000L)
        val SMOOTHING_RATES: List<Int> = listOf(5, 10, 20)
        val STALE_CHOICES: List<Long> = listOf(3_000L, 5_000L, 10_000L)
    }
}

/** Process-wide access to [Prefs]; every change is persisted and published atomically. */
object AppSettings {
    private const val FILE = "settings"
    private const val KEY_TCP_PORT = "tcp_port"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_SENDER_INTERVAL = "sender_interval_ms"
    private const val KEY_SENDER_NETWORK = "sender_include_network"
    private const val KEY_SENDER_BLUETOOTH = "sender_bluetooth"
    private const val KEY_SENDER_NMEA = "sender_forward_nmea"
    private const val KEY_SENDER_KEEP_AWAKE = "sender_keep_awake"
    private const val KEY_SENDER_AUTOSTART = "sender_autostart"
    private const val KEY_SENDER_ENABLED = "sender_enabled"
    private const val KEY_RECEIVER_AUTOSTART = "receiver_autostart"
        private const val KEY_RECEIVER_ENABLED = "receiver_enabled"
        private const val KEY_RECEIVER_KEEP_AWAKE = "receiver_keep_awake"
        private const val KEY_CONNECT_MODE = "connect_mode"
    private const val KEY_MANUAL_TARGET = "manual_target"
    private const val KEY_BLUETOOTH_ADDRESS = "bluetooth_address"
        private const val KEY_SMOOTHING = "smoothing"
        private const val KEY_SMOOTHING_RATE = "smoothing_rate_hz"
        private const val KEY_STALE_MS = "stale_after_ms"
    private const val KEY_FORWARD_NMEA = "forward_nmea"
    private const val KEY_NMEA_TARGET = "nmea_target"

    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(Prefs())
    val state: StateFlow<Prefs> = _state.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            _state.value = read()
        }
    }

    /** Drops everything so that another application context (in a test) can initialise again. */
    @VisibleForTesting
    internal fun reset() {
        synchronized(lock) {
            prefs = null
            _state.value = Prefs()
        }
    }

    fun update(transform: (Prefs) -> Prefs) {
        synchronized(lock) {
            val current = checkNotNull(prefs) { "AppSettings.init() was not called" }
            val next = transform(_state.value)
            write(current, next)
            _state.value = next
        }
    }

    private fun read(): Prefs {
        val p = checkNotNull(prefs)
        return Prefs(
            themeMode = p.getString(KEY_THEME_MODE, null)?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } } ?: ThemeMode.SYSTEM,
            tcpPort = p.getInt(KEY_TCP_PORT, Prefs.DEFAULT_PORT),
            senderIntervalMs = p.getLong(KEY_SENDER_INTERVAL, Prefs().senderIntervalMs),
            senderIncludeNetwork = p.getBoolean(KEY_SENDER_NETWORK, true),
            senderBluetooth = p.getBoolean(KEY_SENDER_BLUETOOTH, false),
            senderForwardNmea = p.getBoolean(KEY_SENDER_NMEA, true),
            senderKeepAwake = p.getBoolean(KEY_SENDER_KEEP_AWAKE, true),
            senderAutostart = p.getBoolean(KEY_SENDER_AUTOSTART, false),
            senderEnabled = p.getBoolean(KEY_SENDER_ENABLED, false),
            receiverAutostart = p.getBoolean(KEY_RECEIVER_AUTOSTART, false),
            receiverEnabled = p.getBoolean(KEY_RECEIVER_ENABLED, false),
            receiverKeepAwake = p.getBoolean(KEY_RECEIVER_KEEP_AWAKE, true),
            connectMode = readConnectMode(p),
            manualTarget = p.getString(KEY_MANUAL_TARGET, "") ?: "",
            bluetoothAddress = p.getString(KEY_BLUETOOTH_ADDRESS, "") ?: "",
            smoothing = p.getBoolean(KEY_SMOOTHING, false),
            smoothingRateHz = p.getInt(KEY_SMOOTHING_RATE, Prefs().smoothingRateHz),
            staleAfterMs = p.getLong(KEY_STALE_MS, Prefs().staleAfterMs),
            forwardNmea = p.getBoolean(KEY_FORWARD_NMEA, false),
            nmeaTarget = p.getString(KEY_NMEA_TARGET, Prefs().nmeaTarget) ?: Prefs().nmeaTarget,
        )
    }

    private fun readConnectMode(p: SharedPreferences): ConnectMode {
        val stored = p.getString(KEY_CONNECT_MODE, null) ?: return ConnectMode.AUTO
        return ConnectMode.entries.firstOrNull { it.name == stored } ?: ConnectMode.AUTO
    }

    private fun write(prefs: SharedPreferences, v: Prefs) {
        prefs.edit {
            putString(KEY_THEME_MODE, v.themeMode.name)
            putInt(KEY_TCP_PORT, v.tcpPort)
            putLong(KEY_SENDER_INTERVAL, v.senderIntervalMs)
            putBoolean(KEY_SENDER_NETWORK, v.senderIncludeNetwork)
            putBoolean(KEY_SENDER_BLUETOOTH, v.senderBluetooth)
            putBoolean(KEY_SENDER_NMEA, v.senderForwardNmea)
            putBoolean(KEY_SENDER_KEEP_AWAKE, v.senderKeepAwake)
            putBoolean(KEY_SENDER_AUTOSTART, v.senderAutostart)
            putBoolean(KEY_SENDER_ENABLED, v.senderEnabled)
            putBoolean(KEY_RECEIVER_AUTOSTART, v.receiverAutostart)
            putBoolean(KEY_RECEIVER_ENABLED, v.receiverEnabled)
            putBoolean(KEY_RECEIVER_KEEP_AWAKE, v.receiverKeepAwake)
            putString(KEY_CONNECT_MODE, v.connectMode.name)
            putString(KEY_MANUAL_TARGET, v.manualTarget)
            putString(KEY_BLUETOOTH_ADDRESS, v.bluetoothAddress)
            putBoolean(KEY_SMOOTHING, v.smoothing)
            putInt(KEY_SMOOTHING_RATE, v.smoothingRateHz)
            putLong(KEY_STALE_MS, v.staleAfterMs)
            putBoolean(KEY_FORWARD_NMEA, v.forwardNmea)
            putString(KEY_NMEA_TARGET, v.nmeaTarget)
        }
    }
}

/** Parses "host:port" strings; the port falls back to [Prefs.DEFAULT_PORT] when omitted. */
data class HostPort(val host: String, val port: Int) {
    override fun toString(): String = "$host:$port"

    companion object {
        private val SHAPE = Regex("^(\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9._-]+)(?::(\\d{1,5}))?$")

        fun parse(text: String, defaultPort: Int = Prefs.DEFAULT_PORT): HostPort? {
            val match = SHAPE.matchEntire(text.trim()) ?: return null
            val host = match.groupValues[1].removeSurrounding("[", "]")
            if (host.isEmpty()) return null
            val port = match.groupValues[2].toIntOrNull() ?: defaultPort
            if (port !in 1..65535) return null
            return HostPort(host, port)
        }
    }
}

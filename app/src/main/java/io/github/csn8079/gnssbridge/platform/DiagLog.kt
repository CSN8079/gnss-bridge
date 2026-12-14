package io.github.csn8079.gnssbridge.platform

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory event log shown on the diagnostics screen, mirrored to logcat.
 *
 * The messages are technical and intentionally not localized: they are meant for bug reports.
 */
object DiagLog {
    const val INFO = 'I'
    const val WARN = 'W'
    const val ERROR = 'E'

    data class Entry(val timeMs: Long, val level: Char, val tag: String, val message: String) {
        val time: String
            get() = FORMAT.get()!!.format(Date(timeMs))
    }

    private const val TAG = "GnssBridge"
    private const val MAX_ENTRIES = 400
    private val FORMAT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    }

    private val lock = Any()
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun i(tag: String, message: String) = add(INFO, tag, message)

    fun w(tag: String, message: String) = add(WARN, tag, message)

    fun e(tag: String, message: String, error: Throwable? = null) {
        val text = if (error != null) "$message ($error)" else message
        add(ERROR, tag, text)
        if (error != null) Log.e(TAG, "[$tag] $message", error)
    }

    private fun add(level: Char, tag: String, message: String) {
        val entry = Entry(System.currentTimeMillis(), level, tag, message)
        synchronized(lock) {
            _entries.value = (_entries.value + entry).takeLast(MAX_ENTRIES)
        }
        Log.println(if (level == ERROR) Log.ERROR else if (level == WARN) Log.WARN else Log.INFO, TAG, "[$tag] $message")
    }

    fun clear() {
        synchronized(lock) { _entries.value = emptyList() }
    }

    /** Plain-text dump for the share button. */
    fun dump(): String = _entries.value.joinToString("\n") { "${it.level}/${it.time} [${it.tag}] ${it.message}" }
}

package io.github.csn8079.gnssbridge.data

import android.net.Uri
import androidx.core.net.toUri

/**
 * `gnssbridge://pair?i=<sender id>&a=<host:port>&p=<PIN>`
 *
 * Shown as a QR code on the phone. Scanning it on the tablet fills in the address and the
 * pairing code in one step; nothing in it is secret beyond the six-digit code.
 */
object PairingUri {
    data class Payload(val senderId: String, val target: HostPort, val pin: String)

    private const val SCHEME = "gnssbridge"
    private const val AUTHORITY = "pair"
    const val PIN_LENGTH = 6

    fun encode(senderId: String, target: HostPort, pin: String): String =
        Uri.Builder()
            .scheme(SCHEME)
            .authority(AUTHORITY)
            .appendQueryParameter("i", senderId)
            .appendQueryParameter("a", target.toString())
            .appendQueryParameter("p", pin)
            .build()
            .toString()

    fun decode(text: String): Payload? {
        val uri = try {
            text.trim().toUri()
        } catch (_: Exception) {
            return null
        }
        if (uri.scheme != SCHEME || uri.authority != AUTHORITY) return null
        val senderId = uri.getQueryParameter("i")?.takeIf { it.isNotBlank() } ?: return null
        val target = HostPort.parse(uri.getQueryParameter("a") ?: return null) ?: return null
        val pin = uri.getQueryParameter("p")?.takeIf(::isPin) ?: return null
        return Payload(senderId, target, pin)
    }

    fun isPin(text: String): Boolean = text.length == PIN_LENGTH && text.all { it in '0'..'9' }

    /** Accepts a pasted code with spaces or a dash in the middle, e.g. "123 456" or "123-456". */
    fun normalizePin(text: String): String = text.filter { it in '0'..'9' }
}

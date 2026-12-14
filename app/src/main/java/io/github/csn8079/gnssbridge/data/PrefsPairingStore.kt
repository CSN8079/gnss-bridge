package io.github.csn8079.gnssbridge.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import io.github.csn8079.gnssbridge.proto.Crypto
import io.github.csn8079.gnssbridge.proto.TOKEN_BYTES
import io.github.csn8079.gnssbridge.session.TokenStore
import java.util.UUID

/**
 * Persistent pairing material.
 *
 * Sender side: this phone's identity, the pairing code shown on screen and the tokens handed
 * to each receiver. Receiver side: the tokens received from senders. Entries live in
 * SharedPreferences as `<role>:<peer id>:<token|name|seen>` triples.
 */
class PrefsPairingStore(context: Context) : TokenStore.SenderSide, TokenStore.ReceiverSide {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val lock = Any()

    /** Stable random identifier of this device as a sender; never derived from hardware. */
    val senderId: String by lazy {
        synchronized(lock) {
            prefs.getString(KEY_SENDER_ID, null) ?: UUID.randomUUID().toString()
                .also { prefs.edit().putString(KEY_SENDER_ID, it).apply() }
        }
    }

    var senderName: String
        get() = prefs.getString(KEY_SENDER_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SENDER_NAME, value).apply()

    /** Six-digit pairing code for new receivers. Changing it does not affect paired devices. */
    var pin: String
        get() = prefs.getString(KEY_PIN, null)?.takeIf { it.length == PIN_LENGTH } ?: rotatePin()
        set(value) = prefs.edit().putString(KEY_PIN, value).apply()

    fun rotatePin(): String = Crypto.randomPin().also { pin = it }

    /** Last address that accepted a connection, tried first next time. */
    var lastTarget: String
        get() = prefs.getString(KEY_LAST_TARGET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_TARGET, value).apply()

    /** Sender that accepted the last connection; its token is offered first on the next attempt. */
    var lastSenderId: String
        get() = prefs.getString(KEY_LAST_SENDER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SENDER, value).apply()

    override fun receiverToken(deviceId: String): ByteArray? = readToken(SENDER_PREFIX, deviceId)

    override fun putReceiver(deviceId: String, token: ByteArray, name: String) =
        writePeer(SENDER_PREFIX, deviceId, token, name)

    override fun receivers(): List<TokenStore.Peer> = listPeers(SENDER_PREFIX)

    override fun removeReceiver(deviceId: String) = removePeer(SENDER_PREFIX, deviceId)

    override fun senderToken(senderId: String): ByteArray? = readToken(RECEIVER_PREFIX, senderId)

    override fun putSender(senderId: String, token: ByteArray, name: String) =
        writePeer(RECEIVER_PREFIX, senderId, token, name)

    override fun senders(): List<TokenStore.Peer> = listPeers(RECEIVER_PREFIX)

    override fun removeSender(senderId: String) = removePeer(RECEIVER_PREFIX, senderId)

    /** Records that a peer was seen just now without changing its token. */
    fun touchPeer(onSenderSide: Boolean, peerId: String) {
        val prefix = if (onSenderSide) SENDER_PREFIX else RECEIVER_PREFIX
        prefs.edit().putLong(key(prefix, peerId, FIELD_SEEN), System.currentTimeMillis()).apply()
    }

    private fun key(prefix: String, peerId: String, field: String) = "$prefix:$peerId:$field"

    private fun writePeer(prefix: String, peerId: String, token: ByteArray, name: String) {
        prefs.edit()
            .putString(key(prefix, peerId, FIELD_TOKEN), Base64.encodeToString(token, Base64.NO_WRAP))
            .putString(key(prefix, peerId, FIELD_NAME), name)
            .putLong(key(prefix, peerId, FIELD_SEEN), System.currentTimeMillis())
            .apply()
    }

    private fun readToken(prefix: String, peerId: String): ByteArray? {
        val encoded = prefs.getString(key(prefix, peerId, FIELD_TOKEN), null) ?: return null
        return try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun listPeers(prefix: String): List<TokenStore.Peer> =
        prefs.all.keys.filter { it.startsWith("$prefix:") && it.endsWith(":$FIELD_TOKEN") }
            .map { key -> key.removePrefix("$prefix:").removeSuffix(":$FIELD_TOKEN") }
            .mapNotNull { id ->
                val token = readToken(prefix, id) ?: return@mapNotNull null
                if (token.size != TOKEN_BYTES) return@mapNotNull null
                TokenStore.Peer(
                    id = id,
                    name = prefs.getString(key(prefix, id, FIELD_NAME), "") ?: "",
                    lastSeenMs = prefs.getLong(key(prefix, id, FIELD_SEEN), 0L),
                )
            }
            .sortedByDescending { it.lastSeenMs }

    private fun removePeer(prefix: String, peerId: String) {
        val editor = prefs.edit()
        listOf(FIELD_TOKEN, FIELD_NAME, FIELD_SEEN).forEach { editor.remove(key(prefix, peerId, it)) }
        editor.apply()
    }

    private companion object {
        const val FILE = "pairing"
        const val KEY_SENDER_ID = "sender_id"
        const val KEY_SENDER_NAME = "sender_name"
        const val KEY_PIN = "pin"
        const val KEY_LAST_TARGET = "last_target"
        const val KEY_LAST_SENDER = "last_sender"

        /** Peers known to the sender (this device handed them a token). */
        const val SENDER_PREFIX = "r"

        /** Peers known to the receiver (this device received a token from them). */
        const val RECEIVER_PREFIX = "s"

        const val FIELD_TOKEN = "token"
        const val FIELD_NAME = "name"
        const val FIELD_SEEN = "seen"
        const val PIN_LENGTH = 6
    }
}

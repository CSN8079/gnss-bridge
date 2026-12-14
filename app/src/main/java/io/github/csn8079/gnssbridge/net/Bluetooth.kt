package io.github.csn8079.gnssbridge.net

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.session.Link
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Service record shared by both roles for the optional Bluetooth RFCOMM transport. */
object BtProfile {
    val SERVICE_UUID: UUID = UUID.fromString("8E0C4A52-6D3E-4A9B-9F3D-2B1C7F0A5E11")
    const val SERVICE_NAME = "GNSS Bridge"

    fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter
}

/** A connected RFCOMM socket. */
class BtLink(private val socket: BluetoothSocket, override val description: String) : Link {
    override val transport: String get() = "Bluetooth"

    override val inputStream: InputStream by lazy { socket.inputStream }

    override val outputStream: OutputStream by lazy { BufferedOutputStream(socket.outputStream, 8 * 1024) }

    override val isConnected: Boolean
        get() = try {
            socket.isConnected
        } catch (_: Exception) {
            false
        }

    override fun close() {
        runCatching { socket.close() }
    }
}

/** Sender side: waits for receivers to connect over Bluetooth. */
class BtAcceptor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val adapter: BluetoothAdapter,
    private val onLink: (Link) -> Unit,
) {
    private var serverSocket: BluetoothServerSocket? = null
    private var job: Job? = null

    /**
     * Throws SecurityException without BLUETOOTH_CONNECT and IOException when the Bluetooth
     * stack refuses (off, busy, unsupported).
     */
    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("BLUETOOTH_CONNECT not granted")
        }
        val server = adapter.listenUsingRfcommWithServiceRecord(BtProfile.SERVICE_NAME, BtProfile.SERVICE_UUID)
        serverSocket = server
        job = scope.launch(Dispatchers.IO) {
            while (scope.isActive) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    break // stop() closed the server socket, or the stack failed
                }
                // The permission may have been revoked meanwhile; then the name is simply unknown.
                val name = try {
                    socket.remoteDevice.name ?: socket.remoteDevice.address
                } catch (e: SecurityException) {
                    "unknown"
                }
                onLink(BtLink(socket, "Bluetooth $name"))
            }
        }
        DiagLog.i(TAG, "Bluetooth RFCOMM server listening")
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        job?.cancel()
        serverSocket = null
        job = null
    }

    private companion object {
        const val TAG = "bluetooth"
    }
}

/** Receiver side: dials a bonded sender. */
object BtClient {
    /**
     * Blocking; fails within roughly 12 seconds. Throws SecurityException without
     * BLUETOOTH_CONNECT, IOException when the peer is unreachable.
     */
    fun connect(context: Context, adapter: BluetoothAdapter, address: String): BtLink {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("BLUETOOTH_CONNECT not granted")
        }
        val device = adapter.getRemoteDevice(address)
        runCatching { adapter.cancelDiscovery() }
        val description = "Bluetooth ${try { device.name ?: device.address } catch (e: SecurityException) { address }}"

        val primary = device.createRfcommSocketToServiceRecord(BtProfile.SERVICE_UUID)
        try {
            primary.connect()
            return BtLink(primary, description)
        } catch (primaryFailure: IOException) {
            runCatching { primary.close() }
            // Some stacks lose the SDP record after a reboot; the well-known channel still works.
            val fallback = try {
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(device, 1) as BluetoothSocket
            } catch (_: Exception) {
                throw primaryFailure
            }
            try {
                fallback.connect()
                return BtLink(fallback, description)
            } catch (e: IOException) {
                runCatching { fallback.close() }
                throw e
            }
        }
    }
}

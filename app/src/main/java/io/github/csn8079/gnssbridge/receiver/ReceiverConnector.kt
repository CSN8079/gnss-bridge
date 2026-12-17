package io.github.csn8079.gnssbridge.receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.github.csn8079.gnssbridge.data.ConnectMode
import io.github.csn8079.gnssbridge.data.HostPort
import io.github.csn8079.gnssbridge.data.Prefs
import io.github.csn8079.gnssbridge.net.BtClient
import io.github.csn8079.gnssbridge.net.BtProfile
import io.github.csn8079.gnssbridge.net.NetUtil
import io.github.csn8079.gnssbridge.platform.DiagLog
import io.github.csn8079.gnssbridge.proto.Discovery
import io.github.csn8079.gnssbridge.session.Link
import io.github.csn8079.gnssbridge.session.ReceiverSession
import io.github.csn8079.gnssbridge.session.TcpLink
import io.github.csn8079.gnssbridge.session.TokenStore
import io.github.csn8079.gnssbridge.session.WireSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Finds the phone and opens a connection to it.
 *
 * "Auto" candidates, best first:
 * 1. an address the user scanned from the phone's QR code;
 * 2. the address that worked last time;
 * 3. the default gateway of every Wi-Fi/Ethernet network, which is the phone itself when the
 *    tablet sits on its hotspot;
 * 4. senders that answer a UDP discovery broadcast (shared Wi-Fi).
 *
 * "Manual address" tries only what the user typed, and "Bluetooth" dials only the bonded phone
 * the user picked.
 *
 * Sockets are pinned to the network a candidate was learned from, so that a tablet with its
 * own mobile data still reaches the phone's hotspot even when that network is not the default.
 */
class ReceiverConnector(
    private val context: Context,
    private val scope: CoroutineScope,
    private val deviceId: String,
    private val deviceName: String,
    private val tokens: TokenStore.ReceiverSide,
    private val requestPin: suspend (attempt: Int) -> String?,
    private val listener: ReceiverSession.Listener,
) {
    /** A session whose transport is connected but whose handshake has not run yet. */
    class Candidate(val key: String, val description: String, val session: ReceiverSession)

    class Request(
        val prefs: Prefs,
        /** Address scanned from the phone's QR code, tried before anything else. */
        val preferredTarget: HostPort?,
        /** Address that accepted a connection previously. */
        val lastTarget: HostPort?,
        /** Sender whose pairing token should be offered, when known. */
        val expectedSenderId: String?,
        /** Sender named by the scanned pairing code; any other device answering is refused. */
        val scannedSenderId: String? = null,
        /** Targets whose handshake just failed during this connection cycle. */
        val rejected: Set<String>,
        /** Receives short progress messages for the status line. */
        val report: (String) -> Unit,
    )

    private data class Target(val host: String, val port: Int, val network: Network?, val description: String, val trusted: Boolean) {
        val key: String get() = "$host:$port"
    }

    private val connectivityManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

    /** Blocking; returns null when no candidate answered. */
    suspend fun connect(request: Request): Candidate? = withContext(Dispatchers.IO) {
        val prefs = request.prefs
        val port = prefs.tcpPort
        val connectivity = connectivityManager ?: return@withContext null

        // 1. The addresses that need no guessing: typed, scanned, or the one that worked last time.
        //    They go first and over the default route, because asking the system for its networks
        //    can take seconds just after the Wi-Fi came back, which is exactly when a reconnect
        //    is due. Tried once; the lists below skip what failed here.
        val known = ArrayList<Target>()
        when (prefs.connectMode) {
            ConnectMode.MANUAL -> HostPort.parse(prefs.manualTarget, port)
                ?.let { known += Target(it.host, it.port, null, "manual ${it}", trusted = true) }

            ConnectMode.AUTO -> {
                request.preferredTarget?.let { known += Target(it.host, it.port, null, "QR ${it}", trusted = true) }
                request.lastTarget?.let { known += Target(it.host, it.port, null, "last ${it}", trusted = true) }
            }

            ConnectMode.BLUETOOTH -> Unit
        }
        val tried = HashSet<String>(request.rejected)
        for (target in known) {
            if (!tried.add(target.key)) continue
            reach(target, request, defaultRouteOnly = true)?.let { return@withContext it }
        }

        // 2. The gateway of every local network, which is the phone itself when the tablet sits
        //    on its hotspot, and then whoever answers a discovery broadcast. A gateway is tried
        //    on its own network even if its address just failed over the default route: a tablet
        //    with mobile data of its own routes there first.
        val networks = NetUtil.localNetworks(connectivity)
        val targets = ArrayList<Target>()

        fun add(host: String, targetPort: Int, network: Network?, description: String, trusted: Boolean) {
            val key = "$host:$targetPort"
            if (key in request.rejected || targets.any { it.key == key }) return
            targets += Target(host, targetPort, network, description, trusted)
        }

        if (prefs.connectMode == ConnectMode.AUTO) {
            for (network in networks) {
                for (gateway in NetUtil.gateways(connectivity, network)) {
                    add(gateway.hostAddress ?: continue, port, network, "gateway ${gateway.hostAddress}", trusted = false)
                }
            }
        }

        for (target in targets) reach(target, request)?.let { return@withContext it }

        if (prefs.connectMode == ConnectMode.AUTO && networks.isNotEmpty()) {
            for ((address, name, network) in discover(port, networks, request.rejected)) {
                val target = Target(address, port, network, "discovered $name at $address", trusted = false)
                reach(target, request)?.let { return@withContext it }
            }
        }

        // Bluetooth is its own mode rather than a fallback: a dial to a phone whose channel is off
        // takes its time to fail, which would slow every search of a tablet that only wants Wi-Fi.
        if (prefs.connectMode == ConnectMode.BLUETOOTH && prefs.bluetoothAddress.isNotBlank()) {
            request.report("bluetooth")
            try {
                val adapter = BtProfile.adapter(context) ?: return@withContext null
                val link = BtClient.connect(context, adapter, prefs.bluetoothAddress)
                val target = Target(prefs.bluetoothAddress, port, null, link.description, trusted = true)
                return@withContext candidate(link, target, request)
            } catch (e: SecurityException) {
                DiagLog.w(TAG, "Bluetooth connection to ${prefs.bluetoothAddress} refused: no nearby devices permission")
            } catch (e: Exception) {
                DiagLog.w(TAG, "Bluetooth connection to ${prefs.bluetoothAddress} failed: $e")
            }
        }

        null
    }

    /** Dials one address; null when it did not answer in time. */
    private fun reach(target: Target, request: Request, defaultRouteOnly: Boolean = false): Candidate? {
        request.report(target.description)
        DiagLog.i(TAG, "trying $target.description")
        val link = openTcp(target, defaultRouteOnly) ?: return null
        DiagLog.i(TAG, "reached ${target.key} via ${link.transport}")
        return candidate(link, target, request)
    }

    private fun candidate(link: Link, target: Target, request: Request): Candidate {
        // Trusted addresses get the normal grace period; guessed ones should fail fast so that
        // the next candidate gets its turn.
        val timeout = if (target.trusted) WireSession.IDLE_TIMEOUT_MS else CANDIDATE_TIMEOUT_MS
        val session = ReceiverSession(
            scope, link, deviceId, deviceName, tokens, request.expectedSenderId, request.scannedSenderId, requestPin, listener,
            { message -> DiagLog.i("session", message) }, timeout,
        )
        return Candidate(target.key, target.description, session)
    }

    /**
     * Tries the pinned network first, then every local network, then the default route. With
     * [defaultRouteOnly] it dials over the default route alone, without asking what networks exist.
     */
    private fun openTcp(target: Target, defaultRouteOnly: Boolean = false): Link? {
        val routes: List<Network?> = when {
            target.network != null -> listOf(target.network)
            defaultRouteOnly -> listOf(null)
            else -> connectivityManager?.let { NetUtil.localNetworks(it) }?.plus(listOf(null)) ?: listOf(null)
        }
        for (network in routes) {
            val socket = try {
                network?.socketFactory?.createSocket() ?: Socket()
            } catch (_: IOException) {
                continue
            }
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
                // Backstop only; the session watchdog is the real timeout.
                socket.soTimeout = SOCKET_TIMEOUT_MS
                return TcpLink(socket, "TCP ${target.key}")
            } catch (e: IOException) {
                runCatching { socket.close() }
            }
        }
        return null
    }

    /** Broadcasts a discovery request on every local network and waits briefly for answers. */
    private fun discover(port: Int, networks: List<Network>, rejected: Set<String>): List<Triple<String, String?, Network?>> {
        val sockets = openDiscoverySockets(networks)
        if (sockets.isEmpty()) return emptyList()
        try {
            val request = Discovery.encodeRequest(deviceId)
            val destinations = broadcastDestinations()
            for ((socket, _) in sockets) {
                for (destination in destinations) {
                    try {
                        socket.send(DatagramPacket(request, request.size, destination, port))
                    } catch (e: IOException) {
                        DiagLog.w(TAG, "discovery send via $destination failed: $e")
                    }
                }
            }

            val found = LinkedHashMap<String, Triple<String, String?, Network?>>()
            val buffer = ByteArray(512)
            val deadline = System.nanoTime() + DISCOVERY_TIMEOUT_MS * 1_000_000L
            while (System.nanoTime() < deadline && found.size < MAX_DISCOVERED) {
                var heardSomething = false
                for ((socket, network) in sockets) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        continue
                    }
                    heardSomething = true
                    val announce = Discovery.decodeAnnounce(packet.data, packet.length) ?: continue
                    val address = packet.address?.hostAddress ?: continue
                    val key = "$address:${announce.tcpPort}"
                    if (key in rejected || key in found) continue
                    found[key] = Triple(address, announce.senderName, network)
                }
                // Stop as soon as the wire is quiet instead of always waiting the full timeout.
                if (found.isNotEmpty() && !heardSomething) break
            }
            return found.values.toList()
        } finally {
            sockets.forEach { runCatching { it.first.close() } }
        }
    }

    private fun openDiscoverySockets(networks: List<Network>): List<Pair<DatagramSocket, Network?>> {
        val sockets = ArrayList<Pair<DatagramSocket, Network?>>()
        for (network in networks) {
            // A network that refused binding once refuses it every cycle; saying so every time
            // would drown the log, which has more useful things to say about a stream that stops.
            if (network.networkHandle in UNBINDABLE) continue
            try {
                val socket = DatagramSocket(null)
                socket.broadcast = true
                socket.soTimeout = POLL_MS
                socket.bind(InetSocketAddress(0))
                network.bindSocket(socket)
                sockets += socket to network
            } catch (e: IOException) {
                UNBINDABLE += network.networkHandle
                DiagLog.w(TAG, "cannot bind a discovery socket to network ${network.networkHandle}: $e")
            }
        }
        if (sockets.isEmpty()) {
            try {
                sockets += DatagramSocket().also {
                    it.broadcast = true
                    it.soTimeout = POLL_MS
                } to null
            } catch (_: IOException) {
            }
        }
        return sockets
    }

    private fun broadcastDestinations(): List<InetAddress> {
        val all = ArrayList<InetAddress>()
        runCatching { all += InetAddress.getByName("255.255.255.255") }
        all += NetUtil.broadcastAddresses()
        return all.distinct()
    }

    private companion object {
        const val TAG = "connector"
        const val CONNECT_TIMEOUT_MS = 1_200
        const val SOCKET_TIMEOUT_MS = 30_000
        const val CANDIDATE_TIMEOUT_MS = 5_000L
        const val DISCOVERY_TIMEOUT_MS = 1_200L
        const val POLL_MS = 150
        const val MAX_DISCOVERED = 8

        /** Networks that refused a socket binding, shared because a connector lives for one cycle. */
        val UNBINDABLE = HashSet<Long>()
    }
}

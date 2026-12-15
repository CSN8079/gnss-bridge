package io.github.csn8079.gnssbridge.net

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections

/** IPv4 inventory of this device: what the sender should print and what the receiver should try. */
object NetUtil {
    /** An IPv4 address of this device together with the interface it lives on. */
    data class LocalAddress(val address: Inet4Address, val interfaceName: String, val isTethering: Boolean)

    /**
     * Addresses other devices could reach this phone on, best candidates first. Interfaces on
     * which the phone is the access point (hotspot, USB or Bluetooth tethering) come before
     * ordinary Wi-Fi client addresses.
     */
    fun serviceAddresses(): List<LocalAddress> =
        interfaces().flatMap { info ->
            info.addresses.map { address -> LocalAddress(address, info.name, looksLikeTethering(info.name, address)) }
        }.sortedWith(compareByDescending<LocalAddress> { it.isTethering }.thenBy { rank(it.interfaceName) })

    /**
     * Networks a socket can be pinned to: everything except cellular and VPN, so that a phone's
     * hotspot, a shared Wi-Fi or Bluetooth PAN is always eligible even when it is not the
     * default network (for instance on a 5G tablet whose Wi-Fi has no internet). Networks the
     * system keeps for other apps (restricted ones) are left out: binding to those is refused.
     */
    // getAllNetworks is deprecated in favour of callbacks, which do not give a synchronous snapshot.
    @Suppress("DEPRECATION")
    fun localNetworks(connectivityManager: ConnectivityManager): List<Network> = try {
        connectivityManager.allNetworks.filter { network ->
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return@filter false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * IPv4 gateways of a network. The default gateway is the phone itself when this device is
     * connected to its hotspot or Bluetooth PAN, which makes it the first address to try.
     */
    fun gateways(connectivityManager: ConnectivityManager, network: Network): List<Inet4Address> {
        val link: LinkProperties = connectivityManager.getLinkProperties(network) ?: return emptyList()
        return link.routes.mapNotNull { route ->
            (route.gateway as? Inet4Address)?.takeIf { !it.isAnyLocalAddress && !it.isLoopbackAddress }
        }.distinct()
    }

    /** IPv4 broadcast addresses of every interface, for discovery on networks without a usable gateway. */
    fun broadcastAddresses(): List<InetAddress> =
        interfaces().flatMap { info -> info.nic.interfaceAddresses.mapNotNull { it.broadcast } }.distinct()

    fun describe(address: InetAddress, port: Int): String =
        if (address is Inet4Address) "${address.hostAddress}:$port" else "[${address.hostAddress}]:$port"

    private class InterfaceInfo(val nic: NetworkInterface, val name: String, val addresses: List<Inet4Address>)

    private fun interfaces(): List<InterfaceInfo> {
        val nics: List<NetworkInterface> = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        } catch (_: SocketException) {
            return emptyList()
        }
        return nics.mapNotNull { nic ->
            try {
                if (!nic.isUp || nic.isLoopback || nic.isPointToPoint) return@mapNotNull null
                val addresses = Collections.list(nic.inetAddresses).filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
                if (addresses.isEmpty()) null else InterfaceInfo(nic, nic.name, addresses)
            } catch (_: SocketException) {
                null
            }
        }
    }

    // Android names the hotspot interface ap0/softap0/swlan0, Wi-Fi wlan0, USB tethering rndis0 and
    // Bluetooth PAN bt-pan. A Wi-Fi style interface that owns x.x.x.1 is acting as the hotspot.
    private fun looksLikeTethering(name: String, address: Inet4Address): Boolean {
        val lower = name.lowercase()
        if (TETHERING_PREFIXES.any { lower == it || lower.startsWith("${it}0") || lower.startsWith("${it}1") }) return true
        val endsWithOne = address.address[3] == 1.toByte()
        return endsWithOne && (lower.contains("wlan") || lower.contains("ap"))
    }

    private fun rank(name: String): Int {
        val lower = name.lowercase()
        return when {
            lower.startsWith("ap") || lower.contains("softap") || lower.contains("swlan") -> 0
            lower.startsWith("wlan") -> 1
            lower.contains("rndis") || lower.contains("bt") -> 2
            lower.startsWith("eth") -> 3
            else -> 4
        }
    }

    private val TETHERING_PREFIXES = listOf("ap", "softap", "swlan", "rndis", "ncm", "bt-pan", "bt_pan", "pan")
}

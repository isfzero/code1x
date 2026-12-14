package com.lumen.core.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * Keeps the home/office LAN out of the VPN tunnel.
 *
 * With `0.0.0.0/0` routed into the TUN, traffic between the phone and a device on the same
 * Wi-Fi (for example a screen-mirroring Android box) is captured too. The mirroring stream
 * then dies and the TV goes black. We route everything except the private IPv4 subnets that
 * the phone's own Wi-Fi/Ethernet networks are attached to; those stay on the physical network.
 */
internal object LanRoutes {
    private const val ALL_BITS = 0xFFFFFFFFL

    /** A network as (address, prefixLength). The address is unsigned 32-bit in a Long. */
    internal data class Prefix(val address: Long, val length: Int)

    /** The IPv4 default route, split around [excluded]. Returns (dotted address, prefix length). */
    fun defaultRouteExcluding(excluded: List<Prefix>): List<Pair<String, Int>> {
        var routes = listOf(Prefix(0L, 0))
        for (ex in excluded) {
            routes = routes.flatMap { subtract(it, ex) }
        }
        return routes.map { toDotted(it.address) to it.length }
    }

    /** Private IPv4 subnets of the Wi-Fi and Ethernet networks that are currently attached. */
    fun lanPrefixes(manager: ConnectivityManager): List<Prefix> {
        val result = mutableListOf<Prefix>()
        runCatching {
            for (network in manager.allNetworks) {
                val caps = manager.getNetworkCapabilities(network) ?: continue
                // Never take the VPN's own TUN subnet (VPN transport) or cellular addresses.
                val onLan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!onLan || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val props = manager.getLinkProperties(network) ?: continue
                for (link in props.linkAddresses) {
                    val addr = link.address as? Inet4Address ?: continue
                    val len = link.prefixLength
                    if (len !in 8..30) continue
                    val ip = toLong(addr.address)
                    if (!isPrivate(ip)) continue
                    val prefix = Prefix(ip and mask(len), len)
                    if (prefix !in result) result += prefix
                }
            }
        }
        return result
    }

    /** Dotted IPv4 DNS servers that fall inside one of the [excluded] subnets. */
    fun dnsHostRoutes(dnsServers: List<String>, excluded: List<Prefix>): List<String> =
        dnsServers.filter { server ->
            val ip = parse(server) ?: return@filter false
            excluded.any { (ip and mask(it.length)) == it.address }
        }

    private fun parse(dotted: String): Long? {
        val parts = dotted.trim().split('.')
        if (parts.size != 4) return null
        val bytes = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return null }
        return toLong(bytes[0], bytes[1], bytes[2], bytes[3])
    }

    internal fun isPrivate(ip: Long): Boolean =
        (ip and mask(8)) == toLong(10, 0, 0, 0) ||
            (ip and mask(12)) == toLong(172, 16, 0, 0) ||
            (ip and mask(16)) == toLong(192, 168, 0, 0) ||
            (ip and mask(16)) == toLong(169, 254, 0, 0)

    internal fun mask(len: Int): Long =
        if (len <= 0) 0L else (ALL_BITS shl (32 - len)) and ALL_BITS

    private fun subtract(route: Prefix, ex: Prefix): List<Prefix> {
        val common = minOf(route.length, ex.length)
        val m = mask(common)
        // Disjoint: nothing to remove from this route.
        if ((route.address and m) != (ex.address and m)) return listOf(route)
        // The exclusion covers the whole route.
        if (ex.length <= route.length) return emptyList()
        // The route contains the exclusion: split it in two halves and keep going.
        val childLen = route.length + 1
        val low = Prefix(route.address, childLen)
        val high = Prefix(route.address or (1L shl (32 - childLen)), childLen)
        return subtract(low, ex) + subtract(high, ex)
    }

    private fun toLong(bytes: ByteArray): Long =
        bytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }

    private fun toLong(a: Int, b: Int, c: Int, d: Int): Long =
        (a.toLong() shl 24) or (b.toLong() shl 16) or (c.toLong() shl 8) or d.toLong()

    private fun toDotted(ip: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { ((ip shr it) and 0xFF).toString() }
}

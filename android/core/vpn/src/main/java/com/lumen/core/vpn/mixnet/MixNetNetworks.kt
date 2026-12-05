package com.lumen.core.vpn.mixnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.lumen.core.vpn.VpnLogBus
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class MixNetKind { WIFI, CELL }

/** One usable underlying network, tagged with its kind. */
class MixNetLink(val kind: MixNetKind, val network: Network)

/**
 * Keeps the Wi-Fi and the mobile network alive at the same time and picks one of them for each
 * new connection or flow. Least active flows wins, ties alternate.
 */
class MixNetNetworks(context: Context) {

    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    @Volatile private var wifi: Network? = null
    @Volatile private var cell: Network? = null

    // Indexed by MixNetKind.ordinal: open connections and UDP flows per network.
    private val active = arrayOf(AtomicInteger(), AtomicInteger())
    // Connections opened since start, and bytes relayed, per network (same indexing).
    private val total = arrayOf(AtomicInteger(), AtomicInteger())
    private val bytes = arrayOf(AtomicLong(), AtomicLong())
    private val turn = AtomicInteger()
    // Connect failures in a row per network, and when the last one happened (see [balanced]).
    private val failStreak = arrayOf(AtomicInteger(), AtomicInteger())
    private val lastFailAt = arrayOf(AtomicLong(), AtomicLong())
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()

    @Synchronized
    fun start() {
        if (callbacks.isNotEmpty()) return
        callbacks += request(NetworkCapabilities.TRANSPORT_WIFI, MixNetKind.WIFI)
        callbacks += request(NetworkCapabilities.TRANSPORT_CELLULAR, MixNetKind.CELL)
    }

    @Synchronized
    fun stop() {
        for (callback in callbacks) runCatching { cm.unregisterNetworkCallback(callback) }
        callbacks.clear()
        wifi = null
        cell = null
    }

    private companion object {
        /** Failures in a row before a network is tried last. */
        const val FAILS_BEFORE_HOLD = 3
        /** How long a network stays last after such a streak. */
        const val HOLD_MS = 4_000L
    }

    private fun request(transport: Int, kind: MixNetKind): ConnectivityManager.NetworkCallback {
        // NET_CAPABILITY_VALIDATED is deliberately not required: many networks fail the
        // system probe yet carry traffic fine.
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = set(kind, network)
            override fun onLost(network: Network) = clear(kind, network)
        }
        // requestNetwork keeps the mobile radio up while Wi-Fi is the default network.
        runCatching { cm.requestNetwork(request, callback) }
            .onFailure { runCatching { cm.registerNetworkCallback(request, callback) } }
        return callback
    }

    private fun set(kind: MixNetKind, network: Network) {
        if (kind == MixNetKind.WIFI) wifi = network else cell = network
        VpnLogBus.info("MIXNET", "${kind.name} network available (${network})")
    }

    private fun clear(kind: MixNetKind, network: Network) {
        if (kind == MixNetKind.WIFI) {
            if (wifi == network) wifi = null
        } else {
            if (cell == network) cell = null
        }
        VpnLogBus.info("MIXNET", "${kind.name} network lost (${network})")
    }

    fun isUp(kind: MixNetKind): Boolean = (if (kind == MixNetKind.WIFI) wifi else cell) != null

    /** Every network that is up right now, Wi-Fi first. */
    fun available(): List<MixNetLink> = listOfNotNull(
        wifi?.let { MixNetLink(MixNetKind.WIFI, it) },
        cell?.let { MixNetLink(MixNetKind.CELL, it) }
    )

    /** True when [link]'s network has a global IPv6 address. Most mobile and home links here have none. */
    fun hasIpv6(link: MixNetLink): Boolean = runCatching {
        cm.getLinkProperties(link.network)?.linkAddresses.orEmpty().any { info ->
            val address = info.address
            address is java.net.Inet6Address && !address.isLinkLocalAddress && !address.isLoopbackAddress
        }
    }.getOrDefault(false)

    /** The IPv4 resolvers that [link]'s network itself announces (the operator's or the router's). */
    fun resolversOf(link: MixNetLink): List<String> = runCatching {
        cm.getLinkProperties(link.network)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress }
            .filter { it.count { c -> c == '.' } == 3 && it.all { c -> c.isDigit() || c == '.' } }
            .distinct()
    }.getOrDefault(emptyList())

    /** Picks the network for a new flow, skipping the kinds in [exclude] (ones that already failed). */
    fun pick(exclude: Set<MixNetKind> = emptySet()): MixNetLink? {
        val wifiLink = wifi?.takeIf { MixNetKind.WIFI !in exclude }?.let { MixNetLink(MixNetKind.WIFI, it) }
        val cellLink = cell?.takeIf { MixNetKind.CELL !in exclude }?.let { MixNetLink(MixNetKind.CELL, it) }
        if (wifiLink == null || cellLink == null) return wifiLink ?: cellLink
        val wifiLoad = active[MixNetKind.WIFI.ordinal].get()
        val cellLoad = active[MixNetKind.CELL.ordinal].get()
        return when {
            wifiLoad < cellLoad -> wifiLink
            cellLoad < wifiLoad -> cellLink
            turn.getAndIncrement() % 2 == 0 -> wifiLink
            else -> cellLink
        }
    }

    /**
     * The usable links in the order a new TCP connection should try them: the less loaded network
     * first, so connections are shared between the two networks rather than going to the faster one.
     * A network that failed several times in a row is tried last for a short while.
     */
    fun balanced(): List<MixNetLink> {
        val links = available()
        if (links.size < 2) return links
        val now = System.currentTimeMillis()
        val (good, held) = links.partition { link ->
            val i = link.kind.ordinal
            failStreak[i].get() < FAILS_BEFORE_HOLD || now - lastFailAt[i].get() >= HOLD_MS
        }
        if (good.size < 2) return good + held
        val wifi = good.first { it.kind == MixNetKind.WIFI }
        val cell = good.first { it.kind == MixNetKind.CELL }
        val wifiLoad = active[MixNetKind.WIFI.ordinal].get()
        val cellLoad = active[MixNetKind.CELL.ordinal].get()
        val preferWifi = when {
            wifiLoad < cellLoad -> true
            cellLoad < wifiLoad -> false
            else -> turn.getAndIncrement() % 2 == 0
        }
        return if (preferWifi) listOf(wifi, cell) + held else listOf(cell, wifi) + held
    }

    fun markOk(kind: MixNetKind) {
        failStreak[kind.ordinal].set(0)
    }

    fun markFailed(kind: MixNetKind) {
        failStreak[kind.ordinal].incrementAndGet()
        lastFailAt[kind.ordinal].set(System.currentTimeMillis())
    }

    fun onOpen(kind: MixNetKind) {
        active[kind.ordinal].incrementAndGet()
        total[kind.ordinal].incrementAndGet()
    }

    fun onClose(kind: MixNetKind) {
        active[kind.ordinal].decrementAndGet()
    }

    /** Bytes relayed through [kind] (both directions) since MixNet started. */
    fun addBytes(kind: MixNetKind, count: Long) {
        bytes[kind.ordinal].addAndGet(count)
    }

    fun byteCount(kind: MixNetKind): Long = bytes[kind.ordinal].get()

    /** Connections (TCP) and UDP flows open right now on [kind]. */
    fun activeCount(kind: MixNetKind): Int = active[kind.ordinal].get()

    /** Connections and UDP flows opened on [kind] since MixNet started. */
    fun totalCount(kind: MixNetKind): Int = total[kind.ordinal].get()
}

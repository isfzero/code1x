package com.lumen.core.vpn.mixnet

import android.content.Context
import android.os.ParcelFileDescriptor
import com.lumen.core.config.mixnet.MixNetDetour
import com.lumen.core.vpn.VpnLogBus
import com.lumen.core.vpn.VpnStartIntentFactory
import java.net.Socket

/**
 * Owns the MixNet server for the running VPN session: one network watcher and one SOCKS5
 * server on [MixNetDetour.PORT].
 */
object MixNetRuntime {
    @Volatile private var networks: MixNetNetworks? = null
    @Volatile private var server: MixNetSocks5Server? = null
    private val pinned = mutableListOf<MixNetSocks5Server>()

    /** Local ports of the Wi-Fi-only and the mobile-only servers, for Tor instances pinned to one link. */
    const val PINNED_WIFI_PORT = 10892
    const val PINNED_CELL_PORT = 10893

    val isRunning: Boolean get() = server != null

    /** The pinned port for [kind]. Tor slot 0 uses Wi-Fi, slot 1 the mobile network. */
    fun pinnedPortFor(slot: Int): Int = if (slot == 0) PINNED_WIFI_PORT else PINNED_CELL_PORT

    /** True when both Wi-Fi and the mobile network are up, so two pinned instances make sense. */
    fun bothLinksUp(): Boolean = networks?.let { it.isUp(MixNetKind.WIFI) && it.isUp(MixNetKind.CELL) } ?: false

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val appContext = context.applicationContext
        MixNetDns.setAppDnsSource { readAppDns(appContext) }
        val nm = MixNetNetworks(context)
        nm.start()
        val socks = MixNetSocks5Server(nm, "127.0.0.1", MixNetDetour.PORT)
        try {
            socks.start()
        } catch (error: Exception) {
            nm.stop()
            throw IllegalStateException("MixNet port ${MixNetDetour.PORT} is busy", error)
        }
        // Pinned servers share the same network watcher; a busy port only disables that pinned server.
        for ((kind, port) in listOf(MixNetKind.WIFI to PINNED_WIFI_PORT, MixNetKind.CELL to PINNED_CELL_PORT)) {
            val extra = MixNetSocks5Server(nm, "127.0.0.1", port, only = kind)
            runCatching { extra.start() }.onSuccess { pinned += extra }
        }
        networks = nm
        server = socks
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop() }
        for (extra in pinned) runCatching { extra.stop() }
        pinned.clear()
        runCatching { networks?.stop() }
        server = null
        networks = null
    }

    /** Counters of one network, as the status panel shows them. */
    data class KindStats(val bytes: Long, val active: Int, val total: Int)

    /** Counters for Wi-Fi and mobile data. All zero while MixNet is not running. */
    data class Stats(val wifi: KindStats, val cell: KindStats)

    private val idle = KindStats(0L, 0, 0)

    fun stats(): Stats {
        val nm = networks ?: return Stats(idle, idle)
        fun of(kind: MixNetKind) = KindStats(nm.byteCount(kind), nm.activeCount(kind), nm.totalCount(kind))
        return Stats(of(MixNetKind.WIFI), of(MixNetKind.CELL))
    }

    /**
     * The DNS servers from the app's settings. Plain IPs also serve UDP; a known host name is reached
     * over DoH at its address. Other entries (unknown names, URLs) are not usable without a lookup.
     */
    private fun readAppDns(context: Context): MixNetDns.AppDns = runCatching {
        val prefs = context.getSharedPreferences(VpnStartIntentFactory.PREFS_NAME, Context.MODE_PRIVATE)
        val entries = { key: String ->
            prefs.getString(key, null).orEmpty().split(Regex("[\\n,;]+")).map { it.trim() }.filter { it.isNotEmpty() }
        }
        val ips = (entries("dns_direct_servers") + entries("dns_proxy_servers"))
            .filter { entry -> entry.count { it == '.' } == 3 && entry.all { it.isDigit() || it == '.' } }
            .distinct()
        val names = (entries("dns_direct_servers") + entries("dns_proxy_servers"))
            .filter { !it.contains('/') && !it.contains(':') }
            .mapNotNull { name -> MixNetDns.knownDohAddress(name)?.let { name to it } }
            .distinct()
        MixNetDns.AppDns(ips, names)
    }.getOrDefault(MixNetDns.AppDns(emptyList(), emptyList()))

    /** Binds a connected or unconnected socket to a network chosen for it. False when none is usable. */
    fun bindSocket(socket: Socket): Boolean {
        val link = networks?.pick() ?: return false
        val bound = runCatching { link.network.bindSocket(socket) }.isSuccess
        if (bound) logBound(link)
        return bound
    }

    /** Same as [bindSocket] for a raw descriptor handed over by a native library. */
    fun bindFd(fd: Int): Boolean {
        val link = networks?.pick() ?: return false
        val bound = runCatching {
            ParcelFileDescriptor.fromFd(fd).use { duplicate -> link.network.bindSocket(duplicate.fileDescriptor) }
        }.isSuccess
        if (bound) logBound(link)
        return bound
    }

    /**
     * A tunnel protocol (OpenConnect, SSTP) keeps one TCP or UDP connection, which can only sit on one
     * network at a time. This records which network carries it, so the mode can be checked in the logs.
     */
    private fun logBound(link: MixNetLink) {
        VpnLogBus.info("MIXNET", "tunnel connection bound to ${link.kind.name}")
    }
}

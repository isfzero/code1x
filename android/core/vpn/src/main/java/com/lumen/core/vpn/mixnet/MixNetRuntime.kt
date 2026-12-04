package com.lumen.core.vpn.mixnet

import android.content.Context
import android.os.ParcelFileDescriptor
import com.lumen.core.config.mixnet.MixNetDetour
import java.net.Socket

/**
 * Owns the MixNet server for the running VPN session: one network watcher and one SOCKS5
 * server on [MixNetDetour.PORT].
 */
object MixNetRuntime {
    @Volatile private var networks: MixNetNetworks? = null
    @Volatile private var server: MixNetSocks5Server? = null

    val isRunning: Boolean get() = server != null

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val nm = MixNetNetworks(context)
        nm.start()
        val socks = MixNetSocks5Server(nm, "127.0.0.1", MixNetDetour.PORT)
        try {
            socks.start()
        } catch (error: Exception) {
            nm.stop()
            throw IllegalStateException("MixNet port ${MixNetDetour.PORT} is busy", error)
        }
        networks = nm
        server = socks
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop() }
        runCatching { networks?.stop() }
        server = null
        networks = null
    }

    /** Binds a connected or unconnected socket to a network chosen for it. False when none is usable. */
    fun bindSocket(socket: Socket): Boolean {
        val link = networks?.pick() ?: return false
        return runCatching { link.network.bindSocket(socket) }.isSuccess
    }

    /** Same as [bindSocket] for a raw descriptor handed over by a native library. */
    fun bindFd(fd: Int): Boolean {
        val link = networks?.pick() ?: return false
        return runCatching {
            ParcelFileDescriptor.fromFd(fd).use { duplicate -> link.network.bindSocket(duplicate.fileDescriptor) }
        }.isSuccess
    }
}

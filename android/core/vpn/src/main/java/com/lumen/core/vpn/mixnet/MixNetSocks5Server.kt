package com.lumen.core.vpn.mixnet

import com.lumen.core.vpn.VpnLogBus
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicReference

/** How long one TCP connect may take on one network before it counts as failed. */
private const val CONNECT_TIMEOUT_MS = 3000

/**
 * SOCKS5 server (RFC 1928, no authentication) that sends every connection and every UDP flow
 * over Wi-Fi or the mobile network. Each outbound socket is bound to its network with
 * `Network.bindSocket`, so it never enters the VPN and the two links are used side by side.
 *
 * Supported: CONNECT (TCP) and UDP ASSOCIATE (UDP). A UDP flow is one destination; it stays on
 * the network it was given, so a flow that loses its network is dropped and the application
 * opens a new one.
 */
class MixNetSocks5Server(
    private val networks: MixNetNetworks,
    private val host: String,
    private val port: Int,
    /** When set, TCP connections use only this network (a server pinned to one link). */
    private val only: MixNetKind? = null,
) {
    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }
    private val openTcp = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var running = false
    private var server: ServerSocket? = null

    @Throws(IOException::class)
    fun start() {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName(host), port), 256)
        server = socket
        running = true
        pool.execute {
            while (running) {
                try {
                    val client = socket.accept()
                    openTcp.add(client)
                    pool.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (!running) break
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        for (socket in openTcp) runCatching { socket.close() }
        openTcp.clear()
        pool.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        var remote: Socket? = null
        var link: MixNetLink? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15000
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()

            // Greeting: only "no authentication" is offered.
            if (input.readUnsignedByte() != 5) return
            val methodCount = input.readUnsignedByte()
            val methods = ByteArray(methodCount)
            input.readFully(methods)
            if (!methods.contains(0.toByte())) {
                out.write(byteArrayOf(5, 0xFF.toByte()))
                out.flush()
                return
            }
            out.write(byteArrayOf(5, 0))
            out.flush()

            // Request.
            if (input.readUnsignedByte() != 5) return
            val command = input.readUnsignedByte()
            input.readUnsignedByte() // reserved
            val target = readAddress(input, out) ?: return
            val targetPort = input.readUnsignedShort()

            when (command) {
                1 -> {
                    val (socket, used) = connectTcp(client, out, target, targetPort)
                    remote = socket
                    link = used
                }
                3 -> {
                    client.soTimeout = 0
                    udpAssociate(client, out)
                }
                else -> reply(out, 7) // command not supported
            }
        } catch (_: Exception) {
            // Ordinary network errors end the connection quietly.
        } finally {
            link?.let { networks.onClose(it.kind) }
            runCatching { remote?.close() }
            runCatching { client.close() }
            openTcp.remove(client)
            remote?.let { openTcp.remove(it) }
        }
    }

    private class Target(val host: String, val literal: InetAddress?)

    /** Reads the destination address; replies "address type not supported" and returns null for anything else. */
    private fun readAddress(input: DataInputStream, out: OutputStream): Target? {
        return when (input.readUnsignedByte()) {
            1 -> {
                val bytes = ByteArray(4)
                input.readFully(bytes)
                InetAddress.getByAddress(bytes).let { Target(it.hostAddress, it) }
            }
            3 -> {
                val length = input.readUnsignedByte()
                val bytes = ByteArray(length)
                input.readFully(bytes)
                Target(String(bytes, Charsets.UTF_8), null)
            }
            4 -> {
                val bytes = ByteArray(16)
                input.readFully(bytes)
                InetAddress.getByAddress(bytes).let { Target(it.hostAddress, it) }
            }
            else -> {
                reply(out, 8)
                null
            }
        }
    }

    /**
     * CONNECT: dials the target on every usable network at once and keeps the first socket that
     * connects. A slow or blocked network therefore costs nothing when the other one works.
     */
    private fun connectTcp(
        client: Socket,
        out: OutputStream,
        target: Target,
        port: Int
    ): Pair<Socket?, MixNetLink?> {
        val (socket, link) = raceConnect(target, port) ?: run {
            val names = networks.available().joinToString { it.kind.name }.ifEmpty { "no usable network" }
            VpnLogBus.info("MIXNET", "CONNECT ${target.host}:$port failed ($names)")
            reply(out, 4) // host unreachable
            return null to null
        }
        networks.onOpen(link.kind)
        openTcp.add(socket)
        reply(out, 0)
        client.soTimeout = 0
        relay(client, socket, link.kind)
        return socket to link
    }

    /** Races the connect over all usable networks. Returns the winner, or null when every one failed. */
    private fun raceConnect(target: Target, port: Int): Pair<Socket, MixNetLink>? {
        val links = networks.available().filter { only == null || it.kind == only }
        if (links.isEmpty()) return null
        val winner = AtomicReference<Pair<Socket, MixNetLink>?>(null)
        val signals = LinkedBlockingQueue<Boolean>()
        for (link in links) {
            pool.execute {
                // The pool is shut down with interrupts when the server stops, so this body must
                // never throw: an exception here would crash the whole app. offer() never blocks,
                // which is why it is used instead of put().
                val socket = runCatching { connectOn(link, target, port) }.getOrNull()
                val won = socket != null && winner.compareAndSet(null, socket to link)
                // A late success after a winner exists is closed here, so nothing leaks.
                if (!won) socket?.let { runCatching { it.close() } }
                signals.offer(won)
            }
        }
        var failures = 0
        while (true) {
            if (signals.take()) return winner.get()
            failures++
            if (failures == links.size) return null
        }
    }

    private fun connectOn(link: MixNetLink, target: Target, port: Int): Socket? {
        val addresses: List<InetAddress> = try {
            target.literal?.let { listOf(it) } ?: link.network.getAllByName(target.host).toList()
        } catch (_: Exception) {
            return null
        }
        // IPv4 first, at most four addresses.
        for (address in addresses.sortedBy { it is Inet6Address }.take(4)) {
            val socket = Socket()
            try {
                link.network.bindSocket(socket)
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                return socket
            } catch (error: Exception) {
                VpnLogBus.info(
                    "MIXNET",
                    "${link.kind.name} to $address:$port: ${error.javaClass.simpleName}: ${error.message}"
                )
                runCatching { socket.close() }
            }
        }
        return null
    }

    private fun reply(out: OutputStream, code: Int) {
        out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun relay(client: Socket, remote: Socket, kind: MixNetKind) {
        val upload = Thread {
            pipe(client.getInputStream(), remote.getOutputStream(), kind)
            runCatching { remote.shutdownOutput() }
        }
        upload.isDaemon = true
        upload.start()
        pipe(remote.getInputStream(), client.getOutputStream(), kind)
        runCatching { client.shutdownOutput() }
        runCatching { upload.join(30000) }
    }

    private fun pipe(input: InputStream, output: OutputStream, kind: MixNetKind) {
        val buffer = ByteArray(16384)
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                networks.addBytes(kind, count.toLong())
                output.write(buffer, 0, count)
                output.flush()
            }
        } catch (_: IOException) {
        }
    }

    // ---------- UDP ASSOCIATE ----------

    /**
     * Opens a UDP relay for this client. The association lives as long as the TCP control
     * connection, as RFC 1928 requires.
     */
    private fun udpAssociate(control: Socket, out: OutputStream) {
        val local = control.localAddress
        if (local !is Inet4Address) {
            reply(out, 8)
            return
        }
        val relay = DatagramSocket(InetSocketAddress(local, 0))
        val association = MixNetUdpAssociation(relay, networks, control.inetAddress)
        try {
            val bound = relay.localPort
            out.write(byteArrayOf(5, 0, 0, 1) + local.address +
                byteArrayOf((bound shr 8).toByte(), bound.toByte()))
            out.flush()
            association.start()
            // The association ends when the client closes the control connection.
            val input = control.getInputStream()
            while (input.read() >= 0) {
                // Control data is not used.
            }
        } finally {
            association.close()
        }
    }
}

/**
 * One UDP ASSOCIATE. Every destination gets its own socket, bound to a network chosen when the
 * flow starts. Replies travel back to the client with the same SOCKS UDP header.
 */
internal class MixNetUdpAssociation(
    private val relay: DatagramSocket,
    private val networks: MixNetNetworks,
    private val clientAddress: InetAddress
) {
    private class Flow(
        val link: MixNetLink,
        val socket: DatagramSocket,
        val target: InetSocketAddress,
        val header: ByteArray,
        @Volatile var lastUsed: Long,
        @Volatile var alive: Boolean = true
    )

    private val flows = ConcurrentHashMap<String, Flow>()
    @Volatile private var closed = false
    @Volatile private var clientPort = 0

    fun start() {
        relay.soTimeout = 1000
        Thread({ receiveFromClient() }, "mixnet-udp-client").apply { isDaemon = true }.start()
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { relay.close() }
        for (flow in flows.values) {
            flow.alive = false
            runCatching { flow.socket.close() }
        }
    }

    private fun receiveFromClient() {
        val buffer = ByteArray(MAX_DATAGRAM)
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            while (!closed) {
                try {
                    relay.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val from = packet.socketAddress as? InetSocketAddress ?: continue
                if (from.address != clientAddress) continue
                if (clientPort == 0) clientPort = from.port
                if (from.port != clientPort) continue
                forward(buffer, packet.length)
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    /** Parses one SOCKS UDP request (RFC 1928 section 7) and sends its payload to the target. */
    private fun forward(data: ByteArray, length: Int) {
        if (length < 10) return
        if (data[2].toInt() != 0) return // fragmentation is not supported
        var position = 3
        val target: String
        val literal: InetAddress?
        when (data[position].toInt() and 0xFF) {
            1 -> {
                if (length < position + 1 + 4 + 2) return
                literal = InetAddress.getByAddress(data.copyOfRange(position + 1, position + 5))
                target = literal.hostAddress.orEmpty()
                position += 5
            }
            4 -> {
                if (length < position + 1 + 16 + 2) return
                literal = InetAddress.getByAddress(data.copyOfRange(position + 1, position + 17))
                target = literal.hostAddress.orEmpty()
                position += 17
            }
            3 -> {
                val size = data[position + 1].toInt() and 0xFF
                if (length < position + 2 + size + 2) return
                target = String(data, position + 2, size, Charsets.UTF_8)
                literal = null
                position += 2 + size
            }
            else -> return
        }
        val port = ((data[position].toInt() and 0xFF) shl 8) or (data[position + 1].toInt() and 0xFF)
        position += 2
        val header = data.copyOfRange(0, position)
        if (port == MixNetDns.PORT) {
            // DNS never goes to the operator's resolver: it is answered over HTTPS through MixNet.
            MixNetDns.answer(networks, data.copyOfRange(position, length)) { reply ->
                sendReply(header, reply)
            }
            return
        }
        val flow = flowFor(target, literal, port, header) ?: return
        flow.lastUsed = System.currentTimeMillis()
        runCatching {
            flow.socket.send(DatagramPacket(data, position, length - position, flow.target))
            networks.addBytes(flow.link.kind, (length - position).toLong())
        }
    }

    private fun flowFor(
        host: String,
        literal: InetAddress?,
        port: Int,
        header: ByteArray
    ): Flow? {
        val key = "$host:$port"
        flows[key]?.let { return it }
        if (flows.size >= MAX_FLOWS) return null
        synchronized(this) {
            flows[key]?.let { return it }
            val tried = HashSet<MixNetKind>()
            while (true) {
                val link = networks.pick(tried) ?: return null
                tried.add(link.kind)
                val address = try {
                    literal ?: link.network.getAllByName(host).let { all ->
                        all.firstOrNull { it is Inet4Address } ?: all.firstOrNull()
                    }
                } catch (_: Exception) {
                    null
                } ?: continue
                val socket = try {
                    DatagramSocket().also { link.network.bindSocket(it) }
                } catch (_: Exception) {
                    continue
                }
                networks.onOpen(link.kind)
                val flow = Flow(
                    link = link,
                    socket = socket,
                    target = InetSocketAddress(address, port),
                    header = header,
                    lastUsed = System.currentTimeMillis()
                )
                flows[key] = flow
                startReplies(key, flow)
                return flow
            }
            return null
        }
    }

    /** Sends a payload to the client with the SOCKS UDP header of the request it answers. */
    private fun sendReply(header: ByteArray, payload: ByteArray) {
        val port = clientPort
        if (port == 0 || closed) return
        val reply = ByteArray(header.size + payload.size)
        System.arraycopy(header, 0, reply, 0, header.size)
        System.arraycopy(payload, 0, reply, header.size, payload.size)
        runCatching {
            relay.send(DatagramPacket(reply, reply.size, InetSocketAddress(clientAddress, port)))
        }
    }

    /** Relays replies of one flow back to the client until the flow goes idle or fails. */
    private fun startReplies(key: String, flow: Flow) {
        Thread({
            val buffer = ByteArray(MAX_DATAGRAM)
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                flow.socket.soTimeout = 1000
                while (!closed && flow.alive) {
                    try {
                        flow.socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - flow.lastUsed > IDLE_MS) break
                        continue
                    }
                    networks.addBytes(flow.link.kind, packet.length.toLong())
                    val port = clientPort
                    if (port == 0) continue
                    val reply = ByteArray(flow.header.size + packet.length)
                    System.arraycopy(flow.header, 0, reply, 0, flow.header.size)
                    System.arraycopy(buffer, 0, reply, flow.header.size, packet.length)
                    runCatching {
                        relay.send(DatagramPacket(reply, reply.size, InetSocketAddress(clientAddress, port)))
                    }
                    flow.lastUsed = System.currentTimeMillis()
                }
            } catch (_: IOException) {
            } finally {
                flow.alive = false
                flows.remove(key, flow)
                runCatching { flow.socket.close() }
                networks.onClose(flow.link.kind)
            }
        }, "mixnet-udp-flow").apply { isDaemon = true }.start()
    }

    private companion object {
        const val MAX_DATAGRAM = 65535
        const val MAX_FLOWS = 256
        const val IDLE_MS = 60_000L
    }
}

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
    private val port: Int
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

    /** CONNECT: opens the target on a network, falling back to the other one when that fails. */
    private fun connectTcp(
        client: Socket,
        out: OutputStream,
        target: Target,
        port: Int
    ): Pair<Socket?, MixNetLink?> {
        val tried = HashSet<MixNetKind>()
        while (true) {
            val link = networks.pick(tried) ?: break
            tried.add(link.kind)
            networks.onOpen(link.kind)
            val socket = connectOn(link, target, port)
            if (socket != null) {
                openTcp.add(socket)
                reply(out, 0)
                client.soTimeout = 0
                relay(client, socket)
                return socket to link
            }
            networks.onClose(link.kind)
        }
        val triedText = if (tried.isEmpty()) "no usable network" else tried.joinToString { it.name }
        VpnLogBus.info("MIXNET", "CONNECT ${target.host}:$port failed ($triedText)")
        reply(out, 4) // host unreachable
        return null to null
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
                socket.connect(InetSocketAddress(address, port), 10000)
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

    private fun relay(client: Socket, remote: Socket) {
        val upload = Thread {
            pipe(client.getInputStream(), remote.getOutputStream())
            runCatching { remote.shutdownOutput() }
        }
        upload.isDaemon = true
        upload.start()
        pipe(remote.getInputStream(), client.getOutputStream())
        runCatching { client.shutdownOutput() }
        runCatching { upload.join(30000) }
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16384)
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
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
        val flow = flowFor(target, literal, port, header) ?: return
        flow.lastUsed = System.currentTimeMillis()
        runCatching {
            flow.socket.send(DatagramPacket(data, position, length - position, flow.target))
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

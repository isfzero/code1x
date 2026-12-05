package com.lumen.core.vpn.tor

import com.lumen.core.vpn.VpnLogBus
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local SOCKS5 front for several Tor instances. Each new TCP connection goes to the Tor instance
 * with the fewest open connections; each instance is pinned to one network (see [MixNetRuntime]),
 * so the connections of one app are shared between Wi-Fi and the mobile network.
 *
 * Only CONNECT is supported (Tor carries no UDP). The client's request bytes are passed to the
 * chosen Tor unchanged, so the destination name is still resolved by Tor.
 */
object TorBalancer {
    const val PORT = 10894
    private const val TAG = "TOR"
    private const val CONNECT_TIMEOUT_MS = 8000

    @Volatile private var backends: List<Int> = emptyList()
    private val active = ConcurrentHashMap<Int, AtomicInteger>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private var server: ServerSocket? = null

    /** Starts the front if needed and sets the Tor SOCKS ports it balances over. */
    @Synchronized
    fun start(ports: List<Int>) {
        backends = ports
        ports.forEach { active.getOrPut(it) { AtomicInteger() } }
        if (server != null) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 128)
        server = socket
        pool.execute {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    clients.add(client)
                    pool.execute { handle(client) }
                } catch (_: IOException) {
                    break
                }
            }
        }
        VpnLogBus.info(TAG, "balancer on 127.0.0.1:$PORT over Tor ports ${ports.joinToString()}")
    }

    @Synchronized
    fun stop() {
        backends = emptyList()
        runCatching { server?.close() }
        server = null
        for (client in clients) runCatching { client.close() }
        clients.clear()
    }

    /** Backends in order of fewest open connections, so the least loaded instance is tried first. */
    private fun ordered(): List<Int> = backends.sortedBy { active[it]?.get() ?: 0 }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        var chosen = -1
        try {
            client.soTimeout = 10_000
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()
            // Greeting: no authentication.
            val methods = input.readUnsignedByte()
            repeat(methods) { input.readUnsignedByte() }
            out.write(byteArrayOf(5, 0))
            out.flush()
            // Request header, kept as raw bytes to forward to Tor.
            val request = java.io.ByteArrayOutputStream()
            val head = ByteArray(4)
            input.readFully(head)
            request.write(head)
            if (head[1].toInt() != 1) {
                reply(out, 7) // command not supported
                return
            }
            when (head[3].toInt()) {
                1 -> copy(input, request, 4 + 2)
                4 -> copy(input, request, 16 + 2)
                3 -> {
                    val len = input.readUnsignedByte()
                    request.write(len)
                    copy(input, request, len + 2)
                }
                else -> { reply(out, 8); return }
            }
            val bytes = request.toByteArray()
            client.soTimeout = 0
            // Try instances from the least loaded one; a refused instance is skipped.
            for (port in ordered()) {
                val socket = runCatching { connectTor(port, bytes) }.getOrNull() ?: continue
                upstream = socket
                chosen = port
                break
            }
            val tor = upstream
            if (tor == null) {
                reply(out, 1) // general failure: no Tor instance is up
                return
            }
            // Tor's reply goes back to the client unchanged.
            val torIn = tor.getInputStream()
            val first = readReply(torIn)
            out.write(first)
            out.flush()
            if (first[1].toInt() != 0) return
            active[chosen]?.incrementAndGet()
            val back = pool.submit { pipe(torIn, out) }
            pipe(input, tor.getOutputStream())
            runCatching { tor.shutdownOutput() }
            back.get()
        } catch (_: Exception) {
            // Ordinary network errors end the connection quietly.
        } finally {
            if (chosen >= 0) active[chosen]?.decrementAndGet()
            runCatching { upstream?.close() }
            runCatching { client.close() }
            clients.remove(client)
        }
    }

    /** Opens a SOCKS5 session to the Tor instance on [port] and sends the client's request. */
    private fun connectTor(port: Int, request: ByteArray): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), CONNECT_TIMEOUT_MS)
        socket.soTimeout = 0
        val out = socket.getOutputStream()
        out.write(byteArrayOf(5, 1, 0))
        out.flush()
        val input = socket.getInputStream()
        val answer = ByteArray(2)
        DataInputStream(input).readFully(answer)
        if (answer[0].toInt() != 5 || answer[1].toInt() != 0) {
            socket.close()
            throw IOException("Tor refused the greeting")
        }
        out.write(request)
        out.flush()
        return socket
    }

    /** Reads one SOCKS5 reply, including its bound address, and returns the raw bytes. */
    private fun readReply(input: InputStream): ByteArray {
        val data = java.io.ByteArrayOutputStream()
        val din = DataInputStream(input)
        val head = ByteArray(4)
        din.readFully(head)
        data.write(head)
        when (head[3].toInt()) {
            1 -> copy(din, data, 4 + 2)
            4 -> copy(din, data, 16 + 2)
            3 -> {
                val len = din.readUnsignedByte()
                data.write(len)
                copy(din, data, len + 2)
            }
            else -> copy(din, data, 0)
        }
        return data.toByteArray()
    }

    private fun reply(out: OutputStream, code: Int) {
        runCatching {
            out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
        }
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, count: Int) {
        val buffer = ByteArray(count)
        DataInputStream(input).readFully(buffer)
        out.write(buffer)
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
}

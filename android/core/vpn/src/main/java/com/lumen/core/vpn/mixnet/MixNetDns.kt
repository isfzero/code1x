package com.lumen.core.vpn.mixnet

import com.lumen.core.vpn.VpnLogBus
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * DNS for the combined mode. Every query is sent to all of these at once, on each network that is up:
 *  - public resolvers over plain UDP port 53,
 *  - the same resolvers over DNS-over-HTTPS (RFC 8484), with the real host name for TLS (SNI and the
 *    certificate check). An IP-only URL sends no SNI, which these resolvers refuse, so that was the
 *    reason for the timeouts seen in the logs,
 *  - the network's own resolvers, whose answers for blocked names are the operator's block page.
 *
 * The first answer that is not a block page wins. Every other attempt is dropped.
 */
internal object MixNetDns {
    const val PORT = 53
    private const val TIMEOUT_MS = 3_000
    private const val MAX_REPLY = 65_535
    private const val HEADER_SIZE = 12
    private const val HTTPS_PORT = 443

    private val UDP_RESOLVERS = listOf("8.8.8.8", "1.1.1.1", "9.9.9.9")

    /** Host name for TLS, and the IP it is reached at (so no name lookup is needed). */
    private val DOH_RESOLVERS = listOf(
        "dns.google" to "8.8.8.8",
        "cloudflare-dns.com" to "1.1.1.1",
        "dns.quad9.net" to "9.9.9.9",
    )

    /** Addresses the operator's filter answers with for blocked names. Such an answer is never used. */
    private val BLOCK_PAGE_IPS = setOf("10.10.34.34", "10.10.34.35", "10.10.34.36")

    private val workers = Executors.newCachedThreadPool { task ->
        // A worker never lets an exception escape: an uncaught one would close the whole app.
        Thread({ runCatching { task.run() } }, "mixnet-dns").apply { isDaemon = true }
    }

    /**
     * The DNS servers the user set in the app: plain IPs (UDP and DoH on the same address) and
     * host names with a known address for DoH. Read on each query, so a settings change applies at once.
     */
    data class AppDns(val udp: List<String>, val doh: List<Pair<String, String>>)

    /** The address a known DoH host name is reached at, or null for any other name. */
    fun knownDohAddress(host: String): String? = KNOWN_DOH[host.lowercase()]

    @Volatile private var appDnsSource: () -> AppDns = { AppDns(emptyList(), emptyList()) }

    fun setAppDnsSource(source: () -> AppDns) {
        appDnsSource = source
    }

    /** Known DoH host names and the address each one is reached at. */
    private val KNOWN_DOH = mapOf(
        "cloudflare-dns.com" to "1.1.1.1",
        "one.one.one.one" to "1.1.1.1",
        "dns.google" to "8.8.8.8",
        "dns.quad9.net" to "9.9.9.9",
        "dns.adguard-dns.com" to "94.140.14.14",
    )

    /**
     * Answers one query on a worker thread, so the UDP receive loop never waits for a lookup.
     * [onReply] gets the wire-format answer, or SERVFAIL when no resolver gave a usable answer.
     */
    fun answer(networks: MixNetNetworks, query: ByteArray, onReply: (ByteArray) -> Unit) {
        if (query.size < HEADER_SIZE) return
        workers.execute {
            onReply(resolve(networks, query) ?: servfail(query))
        }
    }

    private fun resolve(networks: MixNetNetworks, query: ByteArray): ByteArray? {
        val tasks = mutableListOf<Pair<String, () -> ByteArray?>>()
        val app = runCatching { appDnsSource() }.getOrDefault(AppDns(emptyList(), emptyList()))
        val ipv6 = networks.available().any { networks.hasIpv6(it) }
        for (link in networks.available()) {
            for (resolver in UDP_RESOLVERS + app.udp) {
                tasks += "UDP $resolver on ${link.kind.name}" to { udp(link, resolver, query) }
            }
            for ((host, ip) in DOH_RESOLVERS + app.doh) {
                tasks += "DoH $host on ${link.kind.name}" to { doh(link, host, ip, query) }
            }
            for (ip in networks.resolversOf(link)) {
                tasks += "system DNS $ip on ${link.kind.name}" to { udp(link, ip, query) }
            }
        }
        // Without IPv6 on any network, an AAAA answer only leads to connections that cannot start.
        val adjust: (ByteArray) -> ByteArray = { if (ipv6) it else withoutAaaa(it) }
        if (tasks.isEmpty()) return null
        val results = LinkedBlockingQueue<Pair<String, ByteArray?>>()
        for ((label, task) in tasks) {
            workers.execute {
                val reply = runCatching { task() }.getOrNull()
                results.offer(label to reply)
            }
        }
        // A public resolver's answer wins at once. The network's own resolvers are only a fallback,
        // because they can answer NXDOMAIN or a filter result for names the public ones resolve.
        var fallback: ByteArray? = null
        var failures = 0
        for (received in 0 until tasks.size) {
            val (label, reply) = results.take()
            if (reply == null) {
                failures++
            } else if (label.startsWith("system DNS")) {
                if (fallback == null) fallback = adjust(reply)
            } else {
                return adjust(reply)
            }
        }
        fallback?.let { return it }
        VpnLogBus.warning("MIXNET", "DNS: no resolver answered ($failures tried)")
        return null
    }

    /** True when [reply] answers [query] and carries no block-page address. */
    private fun usable(reply: ByteArray, query: ByteArray): Boolean =
        reply.size >= HEADER_SIZE && reply[0] == query[0] && reply[1] == query[1] && !hasBlockPageAnswer(reply)

    private fun udp(link: MixNetLink, resolver: String, query: ByteArray): ByteArray? {
        DatagramSocket().use { socket ->
            link.network.bindSocket(socket)
            socket.soTimeout = TIMEOUT_MS
            socket.send(DatagramPacket(query, query.size, InetAddress.getByName(resolver), PORT))
            val buffer = ByteArray(MAX_REPLY)
            val packet = DatagramPacket(buffer, buffer.size)
            // Ignore stray datagrams until the matching answer or the timeout.
            while (true) {
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    return null
                }
                val reply = packet.data.copyOf(packet.length)
                if (usable(reply, query)) return reply
            }
        }
    }

    private fun doh(link: MixNetLink, host: String, ip: String, query: ByteArray): ByteArray? {
        val plain = Socket()
        val tls = try {
            link.network.bindSocket(plain)
            plain.connect(InetSocketAddress(ip, HTTPS_PORT), TIMEOUT_MS)
            // Layering TLS with the host name sends that name as SNI and lets the session check the certificate.
            (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(plain, host, HTTPS_PORT, true) as SSLSocket
        } catch (error: Exception) {
            runCatching { plain.close() }
            throw error
        }
        tls.use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.session)) {
                throw IOException("certificate does not match $host")
            }
            val head = "POST /dns-query HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "Content-Type: application/dns-message\r\n" +
                "Accept: application/dns-message\r\n" +
                "Content-Length: ${query.size}\r\n" +
                "Connection: close\r\n\r\n"
            socket.outputStream.apply {
                write(head.toByteArray(Charsets.US_ASCII))
                write(query)
                flush()
            }
            val reply = readHttpBody(BufferedInputStream(socket.inputStream))
            return reply.takeIf { usable(it, query) }
        }
    }

    /** Reads the status and body of an HTTP/1.1 response: Content-Length, chunked, or until close. */
    private fun readHttpBody(input: InputStream): ByteArray {
        val statusLine = readLine(input)
        if (!statusLine.contains(" 200")) throw IOException("DoH HTTP: ${statusLine.take(40)}")
        var length = -1
        var chunked = false
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val name = line.substringBefore(':').trim().lowercase()
            val value = line.substringAfter(':', "").trim()
            if (name == "content-length") length = value.toIntOrNull() ?: -1
            if (name == "transfer-encoding" && value.lowercase().contains("chunked")) chunked = true
        }
        val out = java.io.ByteArrayOutputStream()
        when {
            chunked -> {
                while (true) {
                    val size = readLine(input).substringBefore(';').trim().toIntOrNull(16)
                        ?: throw IOException("bad chunk size")
                    if (size == 0) {
                        while (readLine(input).isNotEmpty()) Unit
                        break
                    }
                    if (out.size() + size > MAX_REPLY) throw IOException("Oversized DNS reply")
                    out.write(readExactly(input, size))
                    readLine(input)
                }
            }
            length >= 0 -> {
                if (length > MAX_REPLY) throw IOException("Oversized DNS reply")
                out.write(readExactly(input, length))
            }
            else -> {
                val buffer = ByteArray(2048)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > MAX_REPLY) throw IOException("Oversized DNS reply")
                    out.write(buffer, 0, read)
                }
            }
        }
        if (out.size() < HEADER_SIZE) throw IOException("DoH reply too short")
        return out.toByteArray()
    }

    private fun readLine(input: InputStream): String {
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("connection closed in HTTP headers")
            if (b == '\n'.code) break
            if (line.size() > 8_192) throw IOException("HTTP line too long")
            line.write(b)
        }
        return line.toString(Charsets.US_ASCII.name()).trimEnd('\r')
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val data = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = input.read(data, done, count - done)
            if (read < 0) throw IOException("connection closed in DNS reply")
            done += read
        }
        return data
    }

    /** True when an A record of [reply] is one of the operator's block-page addresses. Malformed replies count as unusable. */
    private fun hasBlockPageAnswer(reply: ByteArray): Boolean = try {
        val questions = u16(reply, 4)
        val answers = u16(reply, 6)
        var pos = HEADER_SIZE
        repeat(questions) { pos = skipName(reply, pos) + 4 }
        var blocked = false
        repeat(answers) {
            pos = skipName(reply, pos)
            val type = u16(reply, pos)
            val length = u16(reply, pos + 8)
            val data = pos + 10
            if (type == 1 && length == 4) {
                val ip = (0 until 4).joinToString(".") { (reply[data + it].toInt() and 0xFF).toString() }
                if (ip in BLOCK_PAGE_IPS) blocked = true
            }
            pos = data + length
        }
        blocked
    } catch (_: RuntimeException) {
        true
    }

    /** The same reply with its AAAA answers removed. Anything it cannot read is returned unchanged. */
    private fun withoutAaaa(reply: ByteArray): ByteArray = try {
        val questions = u16(reply, 4)
        val answers = u16(reply, 6)
        var pos = HEADER_SIZE
        repeat(questions) { pos = skipName(reply, pos) + 4 }
        val out = java.io.ByteArrayOutputStream()
        out.write(reply, 0, pos)
        var kept = 0
        repeat(answers) {
            val start = pos
            pos = skipName(reply, pos)
            val type = u16(reply, pos)
            val end = pos + 10 + u16(reply, pos + 8)
            if (type != 28) {
                out.write(reply, start, end - start)
                kept++
            }
            pos = end
        }
        out.write(reply, pos, reply.size - pos)
        val bytes = out.toByteArray()
        bytes[6] = (kept shr 8).toByte()
        bytes[7] = kept.toByte()
        bytes
    } catch (_: RuntimeException) {
        reply
    }

    private fun u16(bytes: ByteArray, index: Int): Int =
        ((bytes[index].toInt() and 0xFF) shl 8) or (bytes[index + 1].toInt() and 0xFF)

    /** Position just after a (possibly compressed) domain name starting at [start]. */
    private fun skipName(bytes: ByteArray, start: Int): Int {
        var pos = start
        while (true) {
            val len = bytes[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) return pos + 2
            pos += len + 1
        }
    }

    /** The query with the response bit set and RCODE SERVFAIL, so the app stops waiting at once. */
    private fun servfail(query: ByteArray): ByteArray {
        val reply = query.copyOf()
        reply[2] = (reply[2].toInt() or 0x80).toByte()
        reply[3] = ((reply[3].toInt() and 0xF0) or 2).toByte()
        return reply
    }
}

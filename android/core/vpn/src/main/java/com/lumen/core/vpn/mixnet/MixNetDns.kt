package com.lumen.core.vpn.mixnet

import com.lumen.core.vpn.VpnLogBus
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/**
 * DNS for the no-VPN mode. A plain UDP query goes to the operator's resolver, which answers
 * blocked names with its filter page. Here the same wire-format query is sent as DNS-over-HTTPS
 * (RFC 8484) through a MixNet network, so the answer comes from a public resolver instead.
 *
 * The resolvers are addressed by IP so no name lookup is needed, and TLS still checks the
 * certificate against that address.
 */
internal object MixNetDns {
    const val PORT = 53
    private const val TIMEOUT_MS = 3_000
    private const val MAX_REPLY = 65_535
    private val RESOLVERS = listOf("8.8.8.8", "1.1.1.1")
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "mixnet-dns").apply { isDaemon = true }
    }

    /**
     * Answers one query on a worker thread, so the UDP receive loop never waits for a lookup.
     * [onReply] gets the wire-format answer, or SERVFAIL when no network and resolver answered.
     */
    fun answer(networks: MixNetNetworks, query: ByteArray, onReply: (ByteArray) -> Unit) {
        if (query.size < HEADER_SIZE) return
        workers.execute {
            onReply(resolve(networks, query) ?: servfail(query))
        }
    }

    private fun resolve(networks: MixNetNetworks, query: ByteArray): ByteArray? {
        val tried = HashSet<MixNetKind>()
        while (true) {
            val link = networks.pick(tried) ?: return null
            tried.add(link.kind)
            for (resolver in RESOLVERS) {
                try {
                    return post(link, resolver, query)
                } catch (error: Exception) {
                    VpnLogBus.info(
                        "MIXNET",
                        "DNS via $resolver on ${link.kind.name}: ${error.javaClass.simpleName}: ${error.message}"
                    )
                }
            }
        }
    }

    private fun post(link: MixNetLink, resolver: String, query: ByteArray): ByteArray {
        // Network.openConnection binds the HTTPS socket to this network, so it never enters the VPN.
        val connection = link.network.openConnection(URL("https://$resolver/dns-query")) as HttpsURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(query.size)
            connection.setRequestProperty("Content-Type", "application/dns-message")
            connection.setRequestProperty("Accept", "application/dns-message")
            connection.outputStream.use { it.write(query) }
            if (connection.responseCode != 200) throw IOException("DoH HTTP ${connection.responseCode}")
            val reply = connection.inputStream.use { readBounded(it) }
            if (reply.size < HEADER_SIZE) throw IOException("DoH reply too short")
            return reply
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(2048)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > MAX_REPLY) throw IOException("Oversized DNS reply")
            out.write(buffer, 0, read)
        }
    }

    /** The query with the response bit set and RCODE SERVFAIL, so the app stops waiting at once. */
    private fun servfail(query: ByteArray): ByteArray {
        val reply = query.copyOf()
        reply[2] = (reply[2].toInt() or 0x80).toByte()
        reply[3] = ((reply[3].toInt() and 0xF0) or 2).toByte()
        return reply
    }

    private const val HEADER_SIZE = 12
}

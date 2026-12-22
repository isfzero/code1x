package com.lumen.core.config.mixnet

import org.json.JSONObject

/**
 * Wires the combined SIM + Wi-Fi mode ("MixNet") into a sing-box config.
 *
 * The app runs a local SOCKS5 server on [PORT] that spreads connections over the Wi-Fi and
 * the mobile network. When the mode is on, every dialing outbound of the config gets a
 * `detour` to a SOCKS outbound that points at that server, so each connection the core
 * opens to its VPN server goes through it. Outbounds that already have a detour keep it.
 */
object MixNetDetour {
    /** Tag of the SOCKS outbound that leads into the MixNet server. */
    const val TAG = "mixnet"

    /** Loopback port of the MixNet SOCKS5 server. Shared by the config and the service. */
    const val PORT = 10891

    /** Preference that turns the mode on. Read by the app and by the VPN service. */
    const val PREF_KEY = "mixnet_enabled"

    /** Marker of the no-VPN mode: the TUN feeds the MixNet server directly, with no core. */
    const val DIRECT_MARKER = "_lumen_mixnet_direct"

    /**
     * Set in a start config when combined mode is on but this protocol must not use it. The
     * service removes it before the config reaches a core.
     */
    const val OFF_MARKER = "_lumen_mixnet_off"

    /**
     * Protocols that keep one long connection (the WireGuard family, OpenVPN, Tor, Psiphon, SSTP,
     * OpenConnect). One TCP or UDP connection cannot be split across two networks, so combined
     * mode stays off for them. Everything else, including the sing-box protocols and any protocol
     * that comes in through a subscription, keeps it.
     */
    private val SINGLE_CONNECTION_SCHEMES = setOf(
        "awg", "amneziawg", "amnezia-wg", "wireguard", "wg", "warp",
        "openvpn", "ovpn", "openvpn-client", "proton", "bear", "zoog",
        "tor", "psiphon", "sstp", "openconnect", "ocserv",
    )

    /** True when combined mode may be used for a node with this scheme. */
    fun allowedFor(scheme: String): Boolean = scheme.trim().lowercase() !in SINGLE_CONNECTION_SCHEMES

    /** Outbounds that dial nothing, so a detour would be meaningless or invalid. */
    private val NON_DIAL_TYPES = setOf("direct", "block", "dns", "selector", "urltest")

    /**
     * Config of the no-VPN mode. The core is never started for it, but the service still checks
     * that a start carries an outbound list, so an empty one is included.
     */
    fun directConfig(): String = JSONObject()
        .put(DIRECT_MARKER, true)
        .put("outbounds", org.json.JSONArray())
        .toString()

    fun isDirect(configJson: String): Boolean =
        runCatching { JSONObject(configJson).optBoolean(DIRECT_MARKER, false) }.getOrDefault(false)

    /** True when the config already routes through the MixNet outbound. */
    fun hasDetour(configJson: String): Boolean = runCatching {
        val outbounds = JSONObject(configJson).optJSONArray("outbounds") ?: return@runCatching false
        (0 until outbounds.length()).any { outbounds.optJSONObject(it)?.optString("tag") == TAG }
    }.getOrDefault(false)

    /**
     * Returns [configJson] with the MixNet detour added. Configs without an outbound list
     * (OpenConnect, SSTP-only and other non-sing-box shapes) come back unchanged.
     */
    fun apply(configJson: String): String {
        val root = try { JSONObject(configJson) } catch (_: Exception) { return configJson }
        val outbounds = root.optJSONArray("outbounds") ?: return configJson
        if (hasDetour(configJson)) return configJson
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            if (!isDialing(outbound)) continue
            if (!outbound.has("detour")) outbound.put("detour", TAG)
        }
        root.optJSONArray("endpoints")?.let { endpoints ->
            for (i in 0 until endpoints.length()) {
                val endpoint = endpoints.optJSONObject(i) ?: continue
                if (!endpoint.has("detour")) endpoint.put("detour", TAG)
            }
        }
        outbounds.put(
            JSONObject()
                .put("type", "socks")
                .put("tag", TAG)
                .put("server", "127.0.0.1")
                .put("server_port", PORT)
                .put("version", "5")
        )
        return root.toString()
    }

    private fun isDialing(outbound: JSONObject): Boolean {
        val type = outbound.optString("type")
        return type.isNotEmpty() && type !in NON_DIAL_TYPES && !isLoopback(outbound)
    }

    /**
     * Tor, Psiphon and SSTP are local SOCKS servers that the app runs on loopback. Their outbound
     * dials 127.0.0.1, which must stay local: a detour would send it into MixNet, which binds
     * to the physical networks and cannot reach loopback. Those sidecars get MixNet on their own
     * upstream instead (see TorrcBuilder and PsiphonSidecar).
     */
    private fun isLoopback(outbound: JSONObject): Boolean =
        outbound.optString("server").lowercase() in setOf("127.0.0.1", "localhost", "::1")
}

package com.lumen.core.database.model

import org.json.JSONObject

/**
 * Values that are derived from a node's config and stored on its row, so the server list can
 * be read without loading every `link` and `outboundJson` blob. Every write path must call
 * [withDerived]; [PROTECTED_LINK_PREFIX] must match ProtectedProfileCodec.PREFIX in core/config.
 */
const val PROTECTED_LINK_PREFIX = "lumen-locked://"

/** Copy of this node with its derived columns recomputed from the current config. */
fun NodeEntity.withDerived(): NodeEntity = copy(
    displayProtocol = deriveDisplayProtocol(protocol.ifBlank { "vless" }, outboundJson, link),
    isProtected = link.startsWith(PROTECTED_LINK_PREFIX),
    isWarp = deriveIsWarp(name, outboundJson),
    membershipKey = groupKey()
)

fun deriveIsWarp(name: String, outboundJson: String): Boolean =
    runCatching { JSONObject(outboundJson).optBoolean("warp", false) }.getOrDefault(false) ||
        name.contains("warp", true) ||
        outboundJson.contains("cloudflare", true) ||
        outboundJson.contains("2606:4700:110:", true)

/** Public protocol label shown in the server list, e.g. "VLESS/REALITY", "MASQUE/WARP". */
fun deriveDisplayProtocol(rawProtocol: String, outboundJson: String?, link: String?): String {
    val outboundObject = outboundJson?.takeIf { it.isNotBlank() }?.let { json ->
        runCatching { JSONObject(json) }.getOrNull()
    }
    val preferred = outboundObject?.optString("display_protocol").orEmpty().trim()
    if (preferred.isNotEmpty()) return preferred

    val jsonUpper = outboundJson?.uppercase() ?: ""
    val linkUpper = link?.uppercase() ?: ""
    val rootWarp = outboundObject?.optBoolean("warp", false) == true
    val isAutoPool = rawProtocol.equals("auto", ignoreCase = true)

    val isWarp = rootWarp || rawProtocol.equals("warp", ignoreCase = true) ||
        (!isAutoPool && (
            jsonUpper.contains("\"TYPE\":\"WARP\"") ||
                jsonUpper.contains("\"TYPE\": \"WARP\"") ||
                jsonUpper.contains("\"WARP\":TRUE") ||
                jsonUpper.contains("\"WARP\": TRUE") ||
                jsonUpper.contains("CLOUDFLARECLIENT.COM") ||
                jsonUpper.contains("162.159.192.") ||
                jsonUpper.contains("162.159.193.") ||
                jsonUpper.contains("162.159.198.") ||
                jsonUpper.contains("188.114.") ||
                jsonUpper.contains("2606:4700:110:") ||
                jsonUpper.contains("2606:4700:D0:") ||
                jsonUpper.contains("2606:4700:D1:") ||
                linkUpper.startsWith("WARP://") ||
                linkUpper.contains("CLOUDFLARECLIENT.COM")
            ))
    if (isWarp) {
        val isMasque = rawProtocol.equals("masque", ignoreCase = true) ||
            jsonUpper.contains("\"TYPE\":\"MASQUE\"") ||
            jsonUpper.contains("\"TYPE\": \"MASQUE\"") ||
            linkUpper.startsWith("MASQUE://")
        return if (isMasque) "MASQUE/WARP" else "AWG/WARP"
    }

    val isAwg = rawProtocol.equals("awg", ignoreCase = true) ||
            rawProtocol.equals("amneziawg", ignoreCase = true) ||
            jsonUpper.contains("\"AMNEZIA\"") ||
            jsonUpper.contains("\"JC\"") ||
            jsonUpper.contains("\"JMIN\"") ||
            jsonUpper.contains("\"H1\"") ||
            jsonUpper.contains("\"S1\"") ||
            linkUpper.contains("AWG://") ||
            linkUpper.contains("AMNEZIA-WG") ||
            linkUpper.contains("JC=") ||
            linkUpper.contains("H1=") ||
            linkUpper.contains("S1=")

    val proto = when {
        isAwg -> "AWG"
        rawProtocol.equals("wireguard", ignoreCase = true) || rawProtocol.equals("wg", ignoreCase = true) -> "WireGuard"
        rawProtocol.equals("openvpn", ignoreCase = true) -> "OpenVPN"
        rawProtocol.equals("proton", ignoreCase = true) -> "Proton"
        rawProtocol.equals("bear", ignoreCase = true) -> "Bear"
        rawProtocol.equals("zoog", ignoreCase = true) -> "Zoog"
        rawProtocol.equals("hysteria2", ignoreCase = true) || rawProtocol.equals("hy2", ignoreCase = true) -> "Hysteria2"
        rawProtocol.equals("tuic", ignoreCase = true) -> "TUIC"
        rawProtocol.equals("shadowsocks", ignoreCase = true) || rawProtocol.equals("ss", ignoreCase = true) -> "Shadowsocks"
        else -> rawProtocol.trim().uppercase()
    }

    if (proto == "AWG" || proto == "WireGuard" || proto == "OpenVPN" || proto == "Hysteria2" || proto == "TUIC" || proto == "Shadowsocks") {
        return proto
    }

    val security = when {
        jsonUpper.contains("\"REALITY\"") || linkUpper.contains("SECURITY=REALITY") || linkUpper.contains("PBK=") -> "REALITY"
        jsonUpper.contains("\"TLS\"") || linkUpper.contains("SECURITY=TLS") -> "TLS"
        else -> ""
    }

    val network = when {
        jsonUpper.contains("\"XHTTP\"") || linkUpper.contains("TYPE=XHTTP") || linkUpper.contains("HEADER=XHTTP") -> "XHTTP"
        jsonUpper.contains("\"HTTPUPGRADE\"") || linkUpper.contains("TYPE=HTTPUPGRADE") -> "HTTPUpgrade"
        jsonUpper.contains("\"GRPC\"") || linkUpper.contains("TYPE=GRPC") -> "gRPC"
        jsonUpper.contains("\"WS\"") || linkUpper.contains("TYPE=WS") -> "WS"
        jsonUpper.contains("\"H2\"") || linkUpper.contains("TYPE=H2") -> "H2"
        else -> ""
    }

    val subType = when {
        security == "REALITY" -> "REALITY"
        network.isNotEmpty() && security.isNotEmpty() -> "$security/$network"
        network.isNotEmpty() -> network
        security.isNotEmpty() -> security
        else -> ""
    }

    return if (subType.isNotEmpty()) "$proto/$subType" else proto
}

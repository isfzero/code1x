package com.lumen.ui.screens

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Pseudo protocol key of the personal section: manual configs and configs of user-added subscriptions. */
internal const val PERSONAL_PROTOCOL = "personal"

/** Section that groups the Xray protocols of built-in (non-personal) servers. */
internal const val XRAY_SECTION = "xray"

private val XRAY_PROTOCOL_KEYS = setOf("vless", "vmess", "trojan", "shadowsocks", "ss", "hysteria2", "hy2", "hysteria")

/**
 * Protocol section of a server. Built-in servers of Xray protocols share the Xray section; personal
 * configs keep their own protocol key, so the personal section is unchanged.
 */
internal fun sectionKeyOf(node: NodeUiModel, personalSubIds: Set<String>): String {
    val key = protocolKey(node)
    return if (key in XRAY_PROTOCOL_KEYS && !isPersonalNode(node, personalSubIds)) XRAY_SECTION else key
}

/** Preference: comma-separated ids of personal subscriptions hidden from the list. */
internal const val PERSONAL_HIDDEN_SUBS_PREF = "personal_hidden_subs"

internal data class ServerListQuery(
    val group: String, val text: String = "", val protocol: String = "",
    val onlyReachable: Boolean = false, val sort: ServerSort = ServerSort.PING,
    val maxPing: Int = 0, val groupByCountry: Boolean = false,
    val disabledProtocols: Set<String> = emptySet(),
    val personalSubIds: Set<String> = emptySet(),
    val hiddenSubIds: Set<String> = emptySet()
)

internal data class PreparedServerList(
    val source: List<NodeUiModel>, val query: ServerListQuery,
    val visible: List<NodeUiModel>, val protocols: List<String> = emptyList(),
    val subscribedCount: Int = 0, val manualCount: Int = 0, val personalCount: Int = 0
)

/**
 * Manual configs and configs of user-added subscriptions. Virtual Tor country rows are never personal.
 */
internal fun isPersonalNode(node: NodeUiModel, personalSubIds: Set<String>): Boolean =
    node.torCountry == null && (node.subscriptionId == null || node.subscriptionId in personalSubIds)

/**
 * Which rows a protocol view shows. The personal section shows only personal configs; a protocol
 * section shows only the non-personal configs of that protocol; All shows everything.
 */
internal fun inProtocolView(node: NodeUiModel, protocol: String, personalSubIds: Set<String>): Boolean = when {
    protocol.isBlank() -> true
    protocol == PERSONAL_PROTOCOL -> isPersonalNode(node, personalSubIds)
    else -> !isPersonalNode(node, personalSubIds) && sectionKeyOf(node, personalSubIds) == protocol
}

/**
 * Protocol checkboxes and personal visibility. Favourites always show. A personal config shows only when the
 * personal checkbox is on (its own section ignores that checkbox) and its subscription is not hidden.
 */
internal fun passesToggles(node: NodeUiModel, protocol: String, disabled: Set<String>,
    personalSubIds: Set<String>, hiddenSubIds: Set<String>): Boolean = when {
    node.isFavorite -> true
    isPersonalNode(node, personalSubIds) -> {
        // A hidden subscription only leaves the All view; its own profile still shows its configs.
        val subHidden = protocol.isBlank() && node.subscriptionId != null && node.subscriptionId in hiddenSubIds
        val personalOff = protocol != PERSONAL_PROTOCOL && PERSONAL_PROTOCOL in disabled
        !subHidden && !personalOff
    }
    // Inside a protocol section the checkboxes do not apply; the All view honours them.
    else -> protocol.isNotBlank() || sectionKeyOf(node, personalSubIds) !in disabled
}

/** CPU work lives off Main. Cancelling the producer prevents an older query publishing later. */
@Composable
internal fun rememberPreparedServerList(nodes: List<NodeUiModel>, query: ServerListQuery): State<PreparedServerList> =
    produceState(PreparedServerList(emptyList(), query, emptyList()), nodes, query) {
        val previous = value
        value = withContext(Dispatchers.Default) {
            if (previous.query == query && selectionOnlyUpdate(previous.source, nodes)) {
                val byId = nodes.associateBy { it.id }
                previous.copy(source = nodes, visible = previous.visible.mapNotNull { byId[it.id] })
            } else prepareServerList(nodes, query)
        }
    }

internal fun selectionOnlyUpdate(previous: List<NodeUiModel>, next: List<NodeUiModel>): Boolean =
    previous.size == next.size && previous.indices.all { i ->
        val a = previous[i]; val b = next[i]
        a === b || a.copy(isSelected = b.isSelected) == b
    }

internal fun prepareServerList(nodes: List<NodeUiModel>, query: ServerListQuery): PreparedServerList {
    val protocols = sortedSetOf<String>()
    var subscribed = 0
    var manual = 0
    var personal = 0
    nodes.forEach { node ->
        if (node.subscriptionId != null) subscribed++
        if (nodeInGroup(node, GROUP_MANUAL)) manual++
        if (isPersonalNode(node, query.personalSubIds)) {
            personal++
        } else {
            // Personal configs never add their protocol to the protocol menu; they have their own entry.
            sectionKeyOf(node, query.personalSubIds).takeIf { it.isNotBlank() }?.let(protocols::add)
        }
    }
    val search = query.text
    val searchEmpty = search.isBlank()
    val candidates = nodesForServerFilter(nodes, query.group).filter { node ->
        (searchEmpty || node.name.contains(search, true) || node.server.contains(search, true) || node.protocol.contains(search, true)) &&
            inProtocolView(node, query.protocol, query.personalSubIds) &&
            // All-protocols view hides unchecked protocols, but favourites always stay visible.
            passesToggles(node, query.protocol, query.disabledProtocols, query.personalSubIds, query.hiddenSubIds) &&
            (!query.onlyReachable || (node.pingMs ?: 0) > 0) &&
            (query.maxPing <= 0 || (node.pingMs?.let { it in 1..query.maxPing } == true))
    }
    // Country detection can parse names/endpoints. Resolve it once per node, never per comparison.
    val withinGroup = if (query.sort == ServerSort.PROTOCOL) {
        val keys = candidates.associate { it.id to sectionKeyOf(it, query.personalSubIds) }
        compareBy<NodeUiModel> { protocolRank(keys[it.id].orEmpty()) }
            .thenBy { keys[it.id] }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    } else if (query.sort == ServerSort.PING) {
        serverSortComparator(ServerSort.PING)
    } else {
        // Name and country orders keep the protocol groups in their fixed display order.
        compareBy<NodeUiModel> { protocolRank(sectionKeyOf(it, query.personalSubIds)) }
            .then(serverSortComparator(if (query.sort == ServerSort.COUNTRY) ServerSort.NAME else query.sort))
    }
    val comparator = if (query.sort == ServerSort.COUNTRY || query.groupByCountry) {
        val countries = candidates.associate { it.id to countryCodeOf(it).ifEmpty { "zzz" } }
        compareBy<NodeUiModel> { countries[it.id] }.then(withinGroup)
    } else withinGroup
    val protocolOrder = protocols.sortedWith(compareBy<String> { protocolRank(it) }.thenBy { it })
    // Favourites always lead the list; the chosen sort orders everything beneath them.
    val favoritesFirst = compareByDescending<NodeUiModel> { it.isFavorite }.then(comparator)
    return PreparedServerList(nodes, query, candidates.sortedWith(favoritesFirst), protocolOrder, subscribed, manual, personal)
}

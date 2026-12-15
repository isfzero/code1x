package com.lumen.core.database.model

/** Columns the server list needs, read without the config blobs. See NodeDao.getNodeRows. */
data class NodeListRow(
    val id: String,
    val name: String,
    val protocol: String,
    val server: String,
    val port: Int,
    val pingMs: Int?,
    val isAutoNode: Boolean,
    val subscriptionId: String?,
    val favorite: Boolean,
    val displayProtocol: String,
    val isProtected: Boolean,
    val isWarp: Boolean,
    val membershipKey: String,
    val torLink: String
)

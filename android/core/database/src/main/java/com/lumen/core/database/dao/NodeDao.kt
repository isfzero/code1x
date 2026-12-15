package com.lumen.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.lumen.core.database.model.NodeEntity
import com.lumen.core.database.model.NodeListRow
import kotlinx.coroutines.flow.Flow

@Dao
interface NodeDao {
    @Query("SELECT * FROM nodes")
    fun getNodes(): Flow<List<NodeEntity>>

    /** Lightweight projection for the server list: no config blobs except a Tor bridge line. */
    @Query(
        "SELECT id, name, protocol, server, port, pingMs, isAutoNode, subscriptionId, favorite, " +
            "displayProtocol, isProtected, isWarp, membershipKey, " +
            "CASE WHEN protocol = 'tor' THEN link ELSE '' END AS torLink FROM nodes"
    )
    fun getNodeRows(): Flow<List<NodeListRow>>

    @Query("SELECT * FROM nodes WHERE membershipKey = ''")
    suspend fun getNodesMissingDerived(): List<NodeEntity>

    @Query("SELECT * FROM nodes WHERE id = :id")
    fun getNodeById(id: String): Flow<NodeEntity?>

    @Query("SELECT * FROM nodes WHERE id IN (:ids)")
    suspend fun getNodesByIds(ids: List<String>): List<NodeEntity>

    @Query("SELECT * FROM nodes WHERE subscriptionId = :subscriptionId")
    fun getNodesForSubscription(subscriptionId: String): Flow<List<NodeEntity>>

    @Query("SELECT * FROM nodes WHERE subscriptionId = :subscriptionId")
    suspend fun getSubscriptionNodesSnapshot(subscriptionId: String): List<NodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNode(node: NodeEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNodes(nodes: List<NodeEntity>)

    @Update
    suspend fun updateNode(node: NodeEntity)

    @Query(
        "UPDATE nodes SET link = :link, outboundJson = :outboundJson, displayProtocol = :displayProtocol, " +
            "isProtected = :isProtected, isWarp = :isWarp, membershipKey = :membershipKey WHERE id = :id"
    )
    suspend fun updateConfiguration(
        id: String,
        link: String,
        outboundJson: String,
        displayProtocol: String,
        isProtected: Boolean,
        isWarp: Boolean,
        membershipKey: String
    ): Int

    @Query("UPDATE nodes SET pingMs = :pingMs WHERE id = :id")
    suspend fun updatePing(id: String, pingMs: Int?)

    @androidx.room.Transaction
    suspend fun updatePingsBatch(pings: List<Pair<String, Int?>>) {
        for ((id, pingMs) in pings) {
            updatePing(id, pingMs)
        }
    }

    @Delete
    suspend fun deleteNode(node: NodeEntity)

    @Query("DELETE FROM nodes WHERE id = :id")
    suspend fun deleteNodeById(id: String)

    @Query("DELETE FROM nodes WHERE subscriptionId = :subscriptionId")
    suspend fun deleteNodesBySubscription(subscriptionId: String)

    @Query("UPDATE nodes SET favorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)

    @Query("SELECT * FROM nodes WHERE subscriptionId = :subscriptionId AND favorite = 1")
    suspend fun getFavoriteNodesForSubscription(subscriptionId: String): List<NodeEntity>

    // Favourites stay in place: a refresh replaces only the unfavourited rows.
    @Query("DELETE FROM nodes WHERE subscriptionId = :subscriptionId AND favorite = 0")
    suspend fun deleteUnfavoriteNodesBySubscription(subscriptionId: String)

    @Query("UPDATE nodes SET subscriptionId = NULL WHERE subscriptionId = :subscriptionId AND favorite = 1")
    suspend fun detachFavoriteNodesFromSubscription(subscriptionId: String)

    @Query("DELETE FROM nodes WHERE subscriptionId IS NULL AND favorite = 0")
    suspend fun deleteManualNodes()

    // Favourites are never removed, not even by "delete all".
    @Query("DELETE FROM nodes WHERE favorite = 0")
    suspend fun clearAllNodes()
}

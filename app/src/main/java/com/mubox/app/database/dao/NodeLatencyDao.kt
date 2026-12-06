package com.mubox.app.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.mubox.app.database.entity.NodeLatencyEntity

@Dao
interface NodeLatencyDao {

    @Query("SELECT * FROM node_latencies")
    suspend fun getAll(): List<NodeLatencyEntity>

    @Query("SELECT * FROM node_latencies WHERE nodeId = :nodeId LIMIT 1")
    suspend fun getById(nodeId: String): NodeLatencyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(latencies: List<NodeLatencyEntity>)

    @Query("DELETE FROM node_latencies")
    suspend fun deleteAll()

    @Query("DELETE FROM node_latencies WHERE nodeId IN (:nodeIds)")
    suspend fun deleteByNodeIds(nodeIds: List<String>)

    @Query("INSERT OR REPLACE INTO node_latencies (nodeId, latencyMs, testedAt, testMethod) VALUES (:nodeId, :latencyMs, :testedAt, :testMethod)")
    suspend fun upsert(
        nodeId: String,
        latencyMs: Long,
        testedAt: Long = System.currentTimeMillis(),
        testMethod: String? = null
    )
}

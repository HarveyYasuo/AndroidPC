package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface EngineVersionDao {

    @Query("SELECT * FROM engine_versions ORDER BY kind, installedAt DESC")
    fun observeAll(): Flow<List<EngineVersionEntity>>

    @Query("SELECT * FROM engine_versions WHERE kind = :kind")
    fun observeKind(kind: String): Flow<List<EngineVersionEntity>>

    @Query("SELECT * FROM engine_versions WHERE kind = :kind ORDER BY installedAt DESC")
    suspend fun all(kind: String): List<EngineVersionEntity>

    @Query("SELECT COUNT(*) FROM engine_versions WHERE kind = :kind AND isActive = 1")
    suspend fun activeCount(kind: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: EngineVersionEntity)

    @Query("DELETE FROM engine_versions WHERE kind = :kind AND version = :version")
    suspend fun delete(kind: String, version: String)

    @Query("UPDATE engine_versions SET isActive = 0 WHERE kind = :kind")
    suspend fun deactivateAll(kind: String)

    @Query("UPDATE engine_versions SET isActive = 1 WHERE kind = :kind AND version = :version")
    suspend fun activate(kind: String, version: String)

    @Query("UPDATE engine_versions SET verifiedAt = :verifiedAt WHERE kind = :kind AND version = :version")
    suspend fun markVerified(kind: String, version: String, verifiedAt: Long)

    @Query("UPDATE engine_versions SET sizeBytes = :sizeBytes WHERE kind = :kind AND version = :version")
    suspend fun updateSize(kind: String, version: String, sizeBytes: Long)
}
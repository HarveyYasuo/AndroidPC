package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CompatibilityDao {

    @Query("SELECT * FROM compatibility_reports ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<CompatibilityReportEntity>>

    @Query("SELECT * FROM compatibility_reports WHERE id = :id")
    suspend fun getById(id: Long): CompatibilityReportEntity?

    @Query("SELECT COUNT(*) FROM compatibility_reports")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(report: CompatibilityReportEntity): Long

    @Query("DELETE FROM compatibility_reports WHERE id = :id")
    suspend fun deleteById(id: Long)
}
package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ControlProfileDao {

    @Query("SELECT * FROM control_profiles WHERE gameId = :gameId ORDER BY createdAt ASC")
    fun observeForGame(gameId: String): Flow<List<ControlProfileEntity>>

    @Query("SELECT * FROM control_profiles WHERE gameId = :gameId ORDER BY createdAt ASC")
    suspend fun getForGame(gameId: String): List<ControlProfileEntity>

    @Query("SELECT * FROM control_profiles WHERE id = :id")
    suspend fun getById(id: Long): ControlProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: ControlProfileEntity): Long

    @Update
    suspend fun update(profile: ControlProfileEntity)

    @Delete
    suspend fun delete(profile: ControlProfileEntity)

    @Query("SELECT COUNT(*) FROM control_profiles WHERE gameId = :gameId")
    suspend fun countForGame(gameId: String): Int
}
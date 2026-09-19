package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface GameProfileDao {

    @Query("SELECT * FROM game_profiles WHERE gameId = :gameId ORDER BY createdAt ASC")
    fun observeForGame(gameId: String): Flow<List<GameProfileEntity>>

    @Query("SELECT * FROM game_profiles ORDER BY gameId, createdAt ASC")
    fun observeAll(): Flow<List<GameProfileEntity>>

    @Query("SELECT * FROM game_profiles WHERE gameId = :gameId ORDER BY createdAt ASC")
    suspend fun getForGame(gameId: String): List<GameProfileEntity>

    @Query("SELECT * FROM game_profiles WHERE id = :id")
    suspend fun getById(id: Long): GameProfileEntity?

    @Query("SELECT COUNT(*) FROM game_profiles")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: GameProfileEntity): Long

    @Update
    suspend fun update(profile: GameProfileEntity)

    @Delete
    suspend fun delete(profile: GameProfileEntity)

    @Query("SELECT COUNT(*) FROM game_profiles WHERE gameId = :gameId")
    suspend fun countForGame(gameId: String): Int
}
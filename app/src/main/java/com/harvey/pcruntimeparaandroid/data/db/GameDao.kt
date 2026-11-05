package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface GameDao {

    @Query("SELECT * FROM games ORDER BY isFavorite DESC, addedAt DESC")
    fun observeAll(): Flow<List<GameEntity>>

    @Query("SELECT * FROM games WHERE isFavorite = 1 ORDER BY lastModified DESC")
    fun observeFavorites(): Flow<List<GameEntity>>

    @Query("SELECT * FROM games ORDER BY addedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<GameEntity>>

    @Query("SELECT * FROM games WHERE id = :id")
    fun observeById(id: String): Flow<GameEntity?>

    @Query("SELECT * FROM games WHERE id = :id")
    suspend fun getById(id: String): GameEntity?

    @Query("SELECT * FROM games WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<GameEntity>

    @Query("SELECT * FROM games")
    suspend fun getAll(): List<GameEntity>

    @Query("SELECT COUNT(*) FROM games")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(game: GameEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(games: List<GameEntity>)

    @Update
    suspend fun update(game: GameEntity)

    @Query("UPDATE games SET isFavorite = :favorite WHERE id = :gameId")
    suspend fun setFavorite(gameId: String, favorite: Boolean)

    @Delete
    suspend fun delete(game: GameEntity)

    @Query("UPDATE games SET iconPath = :iconPath WHERE id = :gameId")
    suspend fun setIcon(gameId: String, iconPath: String?)

    @Query(
        "UPDATE games SET uri = :uri, fileName = :fileName, sizeBytes = :sizeBytes, " +
            "is64Bit = :is64Bit, iconPath = :iconPath, customExecutable = 1 WHERE id = :id"
    )
    suspend fun setExecutable(
        id: String,
        uri: String,
        fileName: String,
        sizeBytes: Long,
        is64Bit: Boolean,
        iconPath: String?,
    )

    @Query("UPDATE games SET onlineStatus = :status, networkNotes = :notes WHERE id = :id")
    suspend fun setNetworkInfo(id: String, status: OnlineStatus, notes: String?)

    @Query("UPDATE games SET activeProfileId = :profileId WHERE id = :gameId")
    suspend fun setActiveProfile(gameId: String, profileId: Long?)

    @Query("UPDATE games SET activeControlProfileId = :profileId WHERE id = :gameId")
    suspend fun setActiveControlProfile(gameId: String, profileId: Long?)

    @Query("UPDATE games SET alias = :alias WHERE id = :gameId")
    suspend fun setAlias(gameId: String, alias: String?)
}
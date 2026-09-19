package com.harvey.pcruntimeparaandroid.data.repo

import com.harvey.pcruntimeparaandroid.data.db.ControlProfileDao
import com.harvey.pcruntimeparaandroid.data.db.ControlProfileEntity
import com.harvey.pcruntimeparaandroid.data.db.GameDao
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.GameProfileDao
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import kotlinx.coroutines.flow.Flow

class GameRepository(
    private val gameDao: GameDao,
    private val profileDao: GameProfileDao,
    private val controlDao: ControlProfileDao,
) {

    fun observeAllGames(): Flow<List<GameEntity>> = gameDao.observeAll()

    fun observeFavorites(): Flow<List<GameEntity>> = gameDao.observeFavorites()

    fun observeRecent(limit: Int): Flow<List<GameEntity>> = gameDao.observeRecent(limit)

    fun observeGame(id: String): Flow<GameEntity?> = gameDao.observeById(id)

    fun observeGameCount(): Flow<Int> = gameDao.observeCount()

    fun observeProfileCount(): Flow<Int> = profileDao.observeCount()

    fun observeProfilesForGame(gameId: String): Flow<List<GameProfileEntity>> =
        profileDao.observeForGame(gameId)

    fun observeAllProfiles(): Flow<List<GameProfileEntity>> = profileDao.observeAll()

    suspend fun getGame(id: String): GameEntity? = gameDao.getById(id)

    suspend fun upsertGames(games: List<GameEntity>) = gameDao.upsertAll(games)

    suspend fun upsertProfile(profile: GameProfileEntity): Long = profileDao.upsert(profile)

    suspend fun deleteProfile(profile: GameProfileEntity) = profileDao.delete(profile)

    suspend fun setActiveProfile(gameId: String, profileId: Long?) =
        gameDao.setActiveProfile(gameId, profileId)

    /** Activa un perfil la primera vez si el juego aún no tiene ninguno. */
    suspend fun activateFirstProfile(gameId: String, profileId: Long) {
        if (getGame(gameId)?.activeProfileId == null) gameDao.setActiveProfile(gameId, profileId)
    }

    suspend fun setFavorite(gameId: String, favorite: Boolean) =
        gameDao.setFavorite(gameId, favorite)

    suspend fun deleteGame(game: GameEntity) = gameDao.delete(game)

    suspend fun setIcon(gameId: String, iconPath: String?) =
        gameDao.setIcon(gameId, iconPath)

    suspend fun profilesForGame(gameId: String): List<GameProfileEntity> =
        profileDao.getForGame(gameId)

    suspend fun profileCountForGame(gameId: String): Int =
        profileDao.countForGame(gameId)

    // ------------------------------------------------------------------
    //  Perfiles de controles
    // ------------------------------------------------------------------

    fun observeControlProfiles(gameId: String): Flow<List<ControlProfileEntity>> =
        controlDao.observeForGame(gameId)

    suspend fun upsertControlProfile(profile: ControlProfileEntity): Long =
        controlDao.upsert(profile)

    suspend fun getControlProfile(id: Long): ControlProfileEntity? =
        controlDao.getById(id)

    suspend fun controlProfilesForGame(gameId: String): List<ControlProfileEntity> =
        controlDao.getForGame(gameId)

    suspend fun deleteControlProfile(profile: ControlProfileEntity) =
        controlDao.delete(profile)

    suspend fun setActiveControlProfile(gameId: String, profileId: Long?) =
        gameDao.setActiveControlProfile(gameId, profileId)

    suspend fun setAlias(gameId: String, alias: String?) = gameDao.setAlias(gameId, alias)
}
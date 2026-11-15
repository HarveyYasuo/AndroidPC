package com.harvey.pcruntimeparaandroid.data.repo

import com.harvey.pcruntimeparaandroid.data.db.ControlProfileDao
import com.harvey.pcruntimeparaandroid.data.db.ControlProfileEntity
import com.harvey.pcruntimeparaandroid.data.db.GameDao
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.GameProfileDao
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import com.harvey.pcruntimeparaandroid.data.db.OnlineStatus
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

    suspend fun allGamesOnce(): List<GameEntity> = gameDao.getAll()

    /**
     * Limpia entradas internas que ya no existen o que eran ejecutables
     * secundarios de una carpeta cuyo juego principal sí se detectó (la
     * biblioteca anterior creaba una entrada por cada .exe). Nunca toca
     * juegos SAF ni carpetas cuyo escaneo no produjo ningún resultado.
     */
    suspend fun pruneStaleInternalGames(detected: List<GameEntity>) {
        val detectedIds = detected.map { it.id }.toSet()
        val detectedFolders = detected
            .asSequence()
            .filter { !it.isContentUri }
            .mapNotNull { game ->
                val path = runCatching { android.net.Uri.parse(game.uri).path }.getOrNull()
                path?.let { java.io.File(it).parentFile?.absolutePath }
            }
            .toSet()
        if (detectedFolders.isEmpty()) return
        allGamesOnce().forEach { game ->
            // Steam Lite owns these installations independently of games/.
            // A missing file during a Steam update must not cascade-delete
            // the user's existing Room profiles and control layouts.
            if (game.location == "Steam Lite" && game.id.startsWith("steam-lite-")) {
                return@forEach
            }
            if (game.isContentUri || game.id in detectedIds) return@forEach
            val path = runCatching { android.net.Uri.parse(game.uri).path }.getOrNull() ?: return@forEach
            val file = java.io.File(path)
            val isDuplicateOfDetected = file.parentFile?.absolutePath in detectedFolders
            if (!file.exists() || isDuplicateOfDetected) {
                runCatching { deleteGame(game) }
            }
        }
    }

    suspend fun upsertGames(games: List<GameEntity>) {
        if (games.isEmpty()) return
        // Room REPLACE borra las columnas que no vengan en el objeto nuevo:
        // conservamos favoritos, alias, perfiles activos, icono y fecha de alta
        // para que un reescaneo no resetee la biblioteca del usuario.
        val existing = gameDao.getByIds(games.map { it.id }).associateBy { it.id }
        val merged = games.map { fresh ->
            val old = existing[fresh.id] ?: return@map fresh
            // Si el usuario eligió el ejecutable a mano, el reescaneo no lo pisa.
            val base = if (old.customExecutable) {
                fresh.copy(
                    uri = old.uri,
                    fileName = old.fileName,
                    sizeBytes = old.sizeBytes,
                    is64Bit = old.is64Bit,
                )
            } else {
                fresh
            }
            base.copy(
                alias = old.alias,
                iconPath = if (old.customExecutable) old.iconPath else base.iconPath ?: old.iconPath,
                isFavorite = old.isFavorite,
                activeProfileId = old.activeProfileId,
                activeControlProfileId = old.activeControlProfileId,
                customExecutable = old.customExecutable,
                onlineStatus = if (old.onlineStatus != OnlineStatus.UNKNOWN) {
                    old.onlineStatus
                } else {
                    fresh.onlineStatus
                },
                networkNotes = old.networkNotes ?: fresh.networkNotes,
                addedAt = old.addedAt,
            )
        }
        gameDao.upsertAll(merged)
    }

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

    suspend fun setExecutable(game: GameEntity) =
        gameDao.setExecutable(
            id = game.id,
            uri = game.uri,
            fileName = game.fileName,
            sizeBytes = game.sizeBytes,
            is64Bit = game.is64Bit,
            iconPath = game.iconPath,
        )

    suspend fun setNetworkInfo(gameId: String, status: OnlineStatus, notes: String?) =
        gameDao.setNetworkInfo(gameId, status, notes)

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
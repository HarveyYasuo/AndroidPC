package com.harvey.pcruntimeparaandroid.data.cache

import android.content.Context
import android.os.StatFs
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Precarga (Fase 10 — Optimización).
 *
 * En segundo plano y con baja prioridad, en el arranque de la app:
 *  1. Garantiza la existencia de la caché de shaders.
 *  2. Copia previamente a `fetch/` los ejecutables de los juegos favoritos y
 *     recientes accesibles vía SAF, eliminando la espera de copia al lanzar.
 *  3. Poda copias de lanzamiento huérfanas y aplica el presupuesto de caché.
 */
class Preloader(
    private val context: Context,
    private val gameRepository: GameRepository,
    private val settingsRepository: SettingsRepository,
    private val gameScanner: GameScanner,
    private val appCacheManager: AppCacheManager,
    private val shaderCacheManager: ShaderCacheManager,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch(Dispatchers.IO) {
            try {
                if (storageTooLow()) return@launch
                shaderCacheManager.ensure()
                val enablePreload = settingsRepository.settings.first().preloadOnStart
                if (!enablePreload) {
                    appCacheManager.trimFetchCopies(emptySet())
                    return@launch
                }
                val games = gameRepository.observeAllGames().first()
                val keep = games.filter { it.isContentUri }
                    .sortedWith(compareByDescending<GameEntity> { it.isFavorite }.thenByDescending { it.addedAt })
                    .take(MAX_PREFETCH)
                keep.forEach { game ->
                    runCatching { gameScanner.exeForLaunch(game) }
                }
                appCacheManager.trimFetchCopies(
                    keepIds = keep.map { "${it.id}.exe" }.toSet(),
                )
            } catch (e: Exception) {
                // La precarga es best-effort: nunca debe romper el arranque.
            }
        }
    }

    private fun storageTooLow(): Boolean {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBytes < MIN_FREE_BYTES
    }

    companion object {
        /** Nº máximo de ejecutables a precargar (favoritos + más recientes). */
        private const val MAX_PREFETCH = 4
        /** No precargar si quedan menos de 512 MB libres. */
        private const val MIN_FREE_BYTES = 536_870_912L
    }
}
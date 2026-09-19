package com.harvey.pcruntimeparaandroid.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.cache.Preloader
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.runtime.WineManager
import com.harvey.pcruntimeparaandroid.data.runtime.WineStatus
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val recent: List<GameEntity> = emptyList(),
    val favorites: List<GameEntity> = emptyList(),
    val gameCount: Int = 0,
    val profileCount: Int = 0,
    val isScanning: Boolean = false,
    val lastScanMessage: String? = null,
    val wineStatus: WineStatus? = null,
    val runtimeBusy: Boolean = false,
    val runtimeLog: List<String> = emptyList(),
    val runtimeMessage: String? = null,
)

class HomeViewModel(
    private val gameRepository: GameRepository,
    private val settingsRepository: SettingsRepository,
    private val gameScanner: GameScanner,
    private val wineManager: WineManager,
    private val preloader: Preloader,
) : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                gameRepository.observeRecent(8),
                gameRepository.observeFavorites(),
                gameRepository.observeGameCount(),
                gameRepository.observeProfileCount(),
            ) { recent, favorites, gameCount, profileCount ->
                HomeUiState(
                    recent = recent,
                    favorites = favorites,
                    gameCount = gameCount,
                    profileCount = profileCount,
                    isScanning = _state.value.isScanning,
                    lastScanMessage = _state.value.lastScanMessage,
                )
            }.collect { _state.value = it }
        }
        refreshRuntime()
    }

    fun scan() {
        if (_state.value.isScanning) return
        viewModelScope.launch {
            _state.update { it.copy(isScanning = true, lastScanMessage = null) }
            val roots = settingsRepository.settings.first().gameRoots
            val result = gameScanner.scanAll(roots)
            gameRepository.upsertGames(result.games)
            preloader.start()
            _state.update {
                it.copy(
                    isScanning = false,
                    lastScanMessage = "Escaneo terminado: ${result.games.size} juegos encontrados" +
                        if (result.errors > 0) " (${result.errors} errores)" else "",
                )
            }
        }
    }

    suspend fun addGameRoot(uri: String) = settingsRepository.addGameRoot(uri)

    /** Añade una carpeta SAF al catálogo y lanza un escaneo incrementando. */
    fun addRootAndScan(uri: String) {
        viewModelScope.launch {
            settingsRepository.addGameRoot(uri)
            scan()
        }
    }

    fun refreshRuntime() {
        viewModelScope.launch {
            runCatching { wineManager.status() }
                .onSuccess { _state.update { s -> s.copy(wineStatus = it) } }
                .onFailure { e -> _state.update { s -> s.copy(runtimeMessage = "Error: ${e.message}") } }
        }
    }

    /** Crea el prefijo de prueba "demo" si falta y muestra el log de wineboot. */
    fun createTestPrefix() {
        if (_state.value.runtimeBusy) return
        viewModelScope.launch {
            _state.update { it.copy(runtimeBusy = true, runtimeLog = emptyList(), runtimeMessage = null) }
            val result = runCatching {
                wineManager.createPrefix("demo") { line ->
                    _state.update { s -> s.copy(runtimeLog = (s.runtimeLog + line).takeLast(120)) }
                }
            }
            _state.update { s ->
                s.copy(
                    runtimeBusy = false,
                    runtimeMessage = result.fold(
                        onSuccess = { if (it == 0) "Prefijo 'demo' listo." else "wineboot terminó con código $it." },
                        onFailure = { "Error al crear el prefijo: ${it.message}" },
                    ),
                )
            }
            refreshRuntime()
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                HomeViewModel(
                    gameRepository = app.container.gameRepository,
                    settingsRepository = app.container.settingsRepository,
                    gameScanner = app.container.gameScanner,
                    wineManager = app.container.wineManager,
                    preloader = app.container.preloader,
                )
            }
        }
    }
}
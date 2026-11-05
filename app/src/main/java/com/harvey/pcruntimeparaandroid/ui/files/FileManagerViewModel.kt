package com.harvey.pcruntimeparaandroid.ui.files

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.files.GameFilesManager
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FileManagerUiState(
    val games: List<GameEntity> = emptyList(),
    val entries: List<GameFilesManager.FileEntry> = emptyList(),
    val usedBytes: Long = 0,
    val freeBytes: Long = 0,
    val roots: List<String> = emptyList(),
    val busy: Boolean = false,
    val status: String? = null,
    /** Progreso 0..1 de la operación en curso (solo importar/mover), o null. */
    val progress: Float? = null,
    /** Archivos detectados durante la fase de análisis (sin total aún). */
    val scanned: Int = 0,
)

class FileManagerViewModel(
    private val gameRepository: GameRepository,
    private val settingsRepository: SettingsRepository,
    private val gameScanner: GameScanner,
    private val filesManager: GameFilesManager,
) : ViewModel() {

    private val _state = MutableStateFlow(FileManagerUiState())
    val state: StateFlow<FileManagerUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                gameRepository.observeAllGames(),
                settingsRepository.settings,
            ) { games, settings ->
                FileManagerUiState(
                    games = games,
                    roots = settings.gameRoots.toList(),
                    busy = _state.value.busy,
                    status = _state.value.status,
                    progress = _state.value.progress,
                    scanned = _state.value.scanned,
                )
            }.collect { _state.value = it }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val (used, free) = filesManager.usage()
            val entries = filesManager.internalEntries()
            _state.update {
                it.copy(usedBytes = used, freeBytes = free, entries = entries)
            }
        }
    }

    fun install(uri: Uri, displayName: String?) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runBusy("Instalando...") {
                val copied = filesManager.installExe(uri, displayName)
                if (copied == null && uri.toString().lowercase().endsWith(".zip")) {
                    "Archivo ZIP extraído en el almacén interno."
                } else {
                    "Instalado: ${copied?.name ?: uri.lastPathSegment}"
                }
            }
        }
    }

    fun import(uri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runBusy("Importando carpeta...") {
                val n = filesManager.importFolder(uri) { done, total ->
                    _state.update {
                        if (total > 0) it.copy(progress = done.toFloat() / total)
                        else it.copy(progress = null, scanned = done)
                    }
                }
                "Importados $n archivos."
            }
        }
    }

    fun moveToInternal(uri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runBusy("Moviendo carpeta...") {
                val n = filesManager.moveToInternal(uri) { done, total ->
                    _state.update {
                        if (total > 0) it.copy(progress = done.toFloat() / total)
                        else it.copy(progress = null, scanned = done)
                    }
                }
                "Movidos $n archivos a interno."
            }
        }
    }

    fun export(game: GameEntity, destUri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runBusy("Exportando ${game.name}...") {
                if (filesManager.exportGame(game, destUri)) "Exportado: ${game.name}" else "Error al exportar."
            }
        }
    }

    fun exportFolder(name: String, destUri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runBusy("Comprimiendo $name...") {
                if (filesManager.exportZip(name, destUri)) "Exportada la carpeta $name en formato ZIP." else "Error al exportar."
            }
        }
    }

    fun uninstall(game: GameEntity, deleteFiles: Boolean) {
        viewModelScope.launch {
            if (deleteFiles) filesManager.deleteGameFiles(game)
            gameRepository.deleteGame(game)
            refresh()
            _state.update { it.copy(status = "Juego eliminado de la biblioteca.") }
        }
    }

    fun deleteFolder(name: String) {
        viewModelScope.launch {
            val removed = filesManager.deleteFolder(name)
            gameRepository.observeAllGames().first()
                .filter { !it.isContentUri && it.folderPath == name }
                .forEach { gameRepository.deleteGame(it) }
            refresh()
            _state.update { it.copy(status = if (removed) "Carpeta '$name' eliminada." else "No se pudo eliminar.") }
        }
    }

    fun addAccess(uri: Uri) {
        viewModelScope.launch {
            settingsRepository.addGameRoot(uri.toString())
            _state.update { it.copy(status = "Acceso guardado. Escanea para añadir juegos.") }
        }
    }

    fun removeAccess(uri: String) {
        viewModelScope.launch {
            settingsRepository.removeGameRoot(uri)
            _state.update { it.copy(status = "Acceso eliminado.") }
        }
    }

    private suspend fun runBusy(progressMessage: String, block: suspend () -> String) {
        _state.update { it.copy(busy = true, status = progressMessage, progress = null, scanned = 0) }
        runCatching { block() }
            .onSuccess { msg ->
                _state.update { s -> s.copy(busy = false, status = msg, progress = null, scanned = 0) }
                rescan()
                refresh()
            }
            .onFailure { e ->
                _state.update { s -> s.copy(busy = false, status = "Error: ${e.message}", progress = null, scanned = 0) }
            }
    }

    private suspend fun rescan() {
        runCatching {
            val roots = settingsRepository.settings.first().gameRoots
            val result = gameScanner.scanAll(roots)
            gameRepository.upsertGames(result.games)
            // La importación puede dejar atrás entradas de ejecutables
            // secundarios o de carpetas que ya no existen.
            gameRepository.pruneStaleInternalGames(result.games)
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                FileManagerViewModel(
                    gameRepository = app.container.gameRepository,
                    settingsRepository = app.container.settingsRepository,
                    gameScanner = app.container.gameScanner,
                    filesManager = app.container.gameFilesManager,
                )
            }
        }
    }
}
package com.harvey.pcruntimeparaandroid.ui.plugins

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.ai.AiClient
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityReportEntity
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityStatus
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.mods.ModsManager
import com.harvey.pcruntimeparaandroid.data.plugins.PluginController
import com.harvey.pcruntimeparaandroid.data.plugins.PluginRuntime
import com.harvey.pcruntimeparaandroid.data.record.RecorderController
import com.harvey.pcruntimeparaandroid.data.repo.CompatibilityRepository
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PluginsUiState(
    val plugins: List<PluginRuntime> = emptyList(),
    val games: List<GameEntity> = emptyList(),
    /** Carpetas internas de juegos disponibles para mods. */
    val gameFolders: List<String> = emptyList(),
    val mods: List<ModsManager.ModInfo> = emptyList(),
    val internalGames: List<GameEntity> = emptyList(),
    val recordingFile: String? = null,
    val activeRecording: Boolean = false,
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val aiBusy: Boolean = false,
    val aiResult: String? = null,
)

class PluginsViewModel(
    private val pluginController: PluginController,
    private val gameRepository: GameRepository,
    private val compatibilityRepository: CompatibilityRepository,
    private val modsManager: ModsManager,
    val recorderController: RecorderController,
    private val aiClient: AiClient,
) : ViewModel() {

    private val _state = MutableStateFlow(PluginsUiState())
    val state: StateFlow<PluginsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                pluginController.plugins,
                gameRepository.observeAllGames(),
                recorderController.recordingFile,
                recorderController.recording,
            ) { plugins, games, recordingFile, activeRecording ->
                PluginsUiState(
                    plugins = plugins,
                    games = games,
                    gameFolders = games.filter { !it.isContentUri && it.folderPath.isNotEmpty() }
                        .map { it.folderPath }.distinct().sorted(),
                    internalGames = games.filter { !it.isContentUri },
                    recordingFile = recordingFile,
                    activeRecording = activeRecording,
                    busy = _state.value.busy,
                    statusMessage = _state.value.statusMessage,
                    aiBusy = _state.value.aiBusy,
                    aiResult = _state.value.aiResult,
                )
            }.collect { _state.value = it }
        }
        refreshMods()
    }

    fun toggle(plugin: PluginRuntime, enabled: Boolean) {
        viewModelScope.launch { pluginController.setEnabled(plugin.manifest.id, enabled) }
    }

    fun saveConfig(plugin: PluginRuntime, config: Map<String, String>) {
        viewModelScope.launch {
            pluginController.setConfig(plugin.manifest.id, config)
            _state.update { it.copy(statusMessage = "Configuración de ${plugin.manifest.name} guardada.") }
        }
    }

    /** Traductor: fija el alias traducido de un juego de la biblioteca. */
    fun setGameAlias(gameId: String, alias: String?) {
        viewModelScope.launch {
            gameRepository.setAlias(gameId, alias?.trim()?.ifBlank { null })
            _state.update { it.copy(statusMessage = if (alias.isNullOrBlank()) "Alias eliminado." else "Alias aplicado.") }
        }
    }

    fun importMod(uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, statusMessage = "Importando mod…") }
            val name = modsManager.importFromUri(uri)
            refreshMods()
            _state.update {
                it.copy(
                    busy = false,
                    statusMessage = if (name != null) "Mod '$name' importado." else "No se pudo importar.",
                )
            }
        }
    }

    fun applyMod(modName: String, gameFolder: String) {
        viewModelScope.launch {
            val ok = modsManager.applyToGame(modName, gameFolder)
            _state.update { it.copy(statusMessage = if (ok) "Mod '$modName' aplicado a '$gameFolder'." else "Error al aplicar el mod.") }
        }
    }

    fun restoreMods(gameFolder: String) {
        viewModelScope.launch {
            val ok = modsManager.restore(gameFolder)
            _state.update { it.copy(statusMessage = if (ok) "'$gameFolder' restaurado a su copia original." else "No hay copia de seguridad.") }
        }
    }

    fun deleteMod(modName: String) {
        viewModelScope.launch {
            modsManager.deleteMod(modName)
            refreshMods()
            _state.update { it.copy(statusMessage = "Mod '$modName' eliminado.") }
        }
    }

    private fun refreshMods() {
        viewModelScope.launch {
            val mods = modsManager.mods()
            _state.update { it.copy(mods = mods) }
        }
    }

    /** Asistente IA: genera una solución propuesta para un juego. */
    fun aiSuggest(
        endpoint: String,
        apiKey: String,
        model: String,
        gameName: String,
    ) {
        if (_state.value.aiBusy) return
        viewModelScope.launch {
            _state.update { it.copy(aiBusy = true, aiResult = null) }
            val prompt = buildString {
                appendLine("Eres un experto ejecutando juegos de Windows en Android con Wine + Box64 + DXVK/Mesa bajo PRoot.")
                appendLine("El usuario tiene el juego '$gameName'. Sugiere la mejor configuración: renderizador, uso de DXVK/VKD3D, variables de entorno claves y solución a los fallos típicos.")
            }
            val result = runCatching {
                aiClient.complete(
                    endpoint = endpoint,
                    apiKey = apiKey,
                    model = model,
                    messages = listOf(
                        AiClient.ChatMessage("system", "Responde en español, conciso y útil."),
                        AiClient.ChatMessage("user", prompt),
                    ),
                )
            }
            _state.update {
                it.copy(
                    aiBusy = false,
                    aiResult = result.fold(
                        onSuccess = { it },
                        onFailure = { "Error: ${it.message}" },
                    ),
                )
            }
        }
    }

    /** Guarda el ínforme sugerido por IA en la base de compatibilidad. */
    fun saveAiReport(gameName: String, text: String) {
        if (gameName.isBlank()) return
        viewModelScope.launch {
            compatibilityRepository.upsert(
                CompatibilityReportEntity(
                    gameName = gameName.trim(),
                    version = "IA",
                    status = CompatibilityStatus.UNKNOWN.name,
                    solution = text.trim(),
                    updatedAt = System.currentTimeMillis(),
                )
            )
            _state.update { it.copy(statusMessage = "Informe de '$gameName' guardado.") }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                PluginsViewModel(
                    pluginController = app.container.pluginController,
                    gameRepository = app.container.gameRepository,
                    compatibilityRepository = app.container.compatibilityRepository,
                    modsManager = app.container.modsManager,
                    recorderController = app.container.recorderController,
                    aiClient = app.container.aiClient,
                )
            }
        }
    }
}
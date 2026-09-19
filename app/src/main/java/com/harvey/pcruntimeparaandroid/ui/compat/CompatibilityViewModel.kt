package com.harvey.pcruntimeparaandroid.ui.compat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityReportEntity
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityStatus
import com.harvey.pcruntimeparaandroid.data.repo.CompatibilityRepository
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CompatUiState(
    val reports: List<CompatibilityReportEntity> = emptyList(),
    val gameCount: Int = 0,
    val reportCount: Int = 0,
    /** Informe editando (null = pestaña nueva). */
    val editing: CompatibilityReportEntity? = null,
    val showEditor: Boolean = false,
    val libraryNames: List<String> = emptyList(),
)

class CompatibilityViewModel(
    private val compatibilityRepository: CompatibilityRepository,
    gameRepository: GameRepository,
    private val telemetry: com.harvey.pcruntimeparaandroid.data.telemetry.TelemetryController,
) : ViewModel() {

    private val _state = MutableStateFlow(CompatUiState())
    val state: StateFlow<CompatUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                compatibilityRepository.observeAll(),
                compatibilityRepository.observeCount(),
                gameRepository.observeAllGames(),
            ) { reports, count, games ->
                CompatUiState(
                    reports = reports,
                    reportCount = count,
                    libraryNames = games.map { it.name }.distinct().sorted(),
                    editing = _state.value.editing,
                    showEditor = _state.value.showEditor,
                )
            }.collect { _state.value = it }
        }
    }

    fun openNewEditor() = _state.update { it.copy(showEditor = true, editing = null) }

    fun openEditor(report: CompatibilityReportEntity) =
        _state.update { it.copy(showEditor = true, editing = report) }

    fun closeEditor() = _state.update { it.copy(showEditor = false, editing = null) }

    /** Guarda el borrador actual (nuevo o edición). Devuelve true si es válido. */
    fun save(
        gameName: String?,
        version: String?,
        status: CompatibilityStatus,
        fpsText: String?,
        problems: String?,
        solution: String?,
    ): Boolean {
        val name = gameName?.trim()
        if (name.isNullOrEmpty()) return false
        val fps = fpsText?.trim()?.toIntOrNull()
        viewModelScope.launch {
            val editing = _state.value.editing
            val report = CompatibilityReportEntity(
                id = editing?.id ?: 0L,
                gameName = name,
                version = version?.trim()?.ifBlank { null },
                status = status.name,
                fps = fps,
                problems = problems?.trim()?.ifBlank { null },
                solution = solution?.trim()?.ifBlank { null },
                updatedAt = System.currentTimeMillis(),
            )
            compatibilityRepository.upsert(report)
            // Fase 15 — publica el informe en la lista pública (si hay consentimiento).
            telemetry.publishCompatReport(
                gameLabel = report.gameName,
                version = report.version ?: "",
                status = report.status,
                fps = report.fps?.toString() ?: "",
                solution = report.solution ?: "",
            )
            _state.update { it.copy(showEditor = false, editing = null) }
        }
        return true
    }

    fun delete(report: CompatibilityReportEntity) {
        viewModelScope.launch {
            compatibilityRepository.delete(report.id)
            if (_state.value.editing?.id == report.id) closeEditor()
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                CompatibilityViewModel(
                    compatibilityRepository = app.container.compatibilityRepository,
                    gameRepository = app.container.gameRepository,
                    telemetry = app.container.telemetryController,
                )
            }
        }
    }
}
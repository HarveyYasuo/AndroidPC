package com.harvey.pcruntimeparaandroid.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.cache.AppCacheManager
import com.harvey.pcruntimeparaandroid.data.repo.BandsAspect
import com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle
import com.harvey.pcruntimeparaandroid.data.repo.LauncherSettings
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.repo.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val settings: LauncherSettings = LauncherSettings(emptySet(), ThemeMode.SYSTEM, true, false, true, true, false),
    val categories: List<AppCacheManager.CacheCategory> = emptyList(),
    val diagnosticClearResult: String? = null,
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val cacheManager: AppCacheManager,
) : ViewModel() {

    val settings: StateFlow<LauncherSettings> = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LauncherSettings(emptySet(), ThemeMode.SYSTEM, true, false, true, true, false))

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        refreshCacheStats()
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setDynamicColor(enabled) }
    }

    fun setVibration(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setVibration(enabled) }
    }

    fun setFavoritesFirst(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setFavoritesFirst(enabled) }
    }

    fun setAutoScan(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoScan(enabled) }
    }

    fun setPreloadOnStart(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setPreloadOnStart(enabled) }
    }

    fun setGlesRenderer(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setGlesRenderer(enabled) }
    }

    fun setControlsStyle(style: ControlsStyle) {
        viewModelScope.launch { settingsRepository.setControlsStyle(style) }
    }

    fun setBandsAspect(aspect: BandsAspect) {
        viewModelScope.launch { settingsRepository.setBandsAspect(aspect) }
    }

    fun setCameraSensitivity(value: Float) {
        viewModelScope.launch { settingsRepository.setCameraSensitivity(value) }
    }

    fun clearCategory(key: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { cacheManager.clearCategory(key) }
            refreshCacheStats()
        }
    }

    fun clearDiagnosticLogs() {
        viewModelScope.launch {
            val cleared = withContext(Dispatchers.IO) { cacheManager.clearDiagnosticLogs() }
            _state.value = _state.value.copy(
                diagnosticClearResult = if (cleared) {
                    "Registros eliminados. Los juegos en ejecución pueden crear registros nuevos."
                } else {
                    "No se pudieron eliminar todos los registros."
                },
            )
        }
    }

    fun clearAllCaches() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { cacheManager.clearAll() }
            refreshCacheStats()
        }
    }

    fun refreshCacheStats() {
        viewModelScope.launch {
            val categories = withContext(Dispatchers.IO) { cacheManager.categories() }
            _state.value = _state.value.copy(categories = categories)
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                SettingsViewModel(
                    settingsRepository = app.container.settingsRepository,
                    cacheManager = app.container.appCacheManager,
                )
            }
        }
    }
}
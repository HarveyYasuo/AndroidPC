package com.harvey.pcruntimeparaandroid.ui.config

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.repo.LauncherSettings
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ConfigUiState(
    val settings: LauncherSettings = LauncherSettings(emptySet(), com.harvey.pcruntimeparaandroid.data.repo.ThemeMode.SYSTEM, true, false, true, true, false),
    val internalGamesDir: String = "",
)

class ConfigViewModel(
    private val settingsRepository: SettingsRepository,
    private val gameScanner: GameScanner,
) : ViewModel() {

    val state: StateFlow<ConfigUiState> = settingsRepository.settings
        .map { ConfigUiState(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConfigUiState())

    fun addGameRoot(uri: String) {
        viewModelScope.launch { settingsRepository.addGameRoot(uri) }
    }

    fun removeGameRoot(uri: String) {
        viewModelScope.launch { settingsRepository.removeGameRoot(uri) }
    }

    fun setAutoScan(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoScan(enabled) }
    }

    fun internalGamesDir(): String = gameScanner.gamesDir().absolutePath

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                ConfigViewModel(
                    settingsRepository = app.container.settingsRepository,
                    gameScanner = app.container.gameScanner,
                )
            }
        }
    }
}
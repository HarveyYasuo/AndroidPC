package com.harvey.pcruntimeparaandroid.ui.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.device.DeviceDetector
import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.update.AppUpdater
import com.harvey.pcruntimeparaandroid.data.update.UpdateReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class UpdatesViewModel(
    private val updater: AppUpdater,
    private val deviceDetector: DeviceDetector,
) : ViewModel() {

    private val _report = MutableStateFlow<UpdateReport?>(null)
    val report: StateFlow<UpdateReport?> = _report.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val _engineBusy = MutableStateFlow<UpdateBusyUi?>(null)
    val engineBusy: StateFlow<UpdateBusyUi?> = _engineBusy.asStateFlow()

    private val _pluginsBusy = MutableStateFlow(false)
    val pluginsBusy: StateFlow<Boolean> = _pluginsBusy.asStateFlow()

    private val _busyAll = MutableStateFlow(false)
    val busyAll: StateFlow<Boolean> = _busyAll.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var profile: DeviceProfile? = null

    init {
        refresh()
    }

    fun refresh() {
        if (_checking.value) return
        _checking.value = true
        viewModelScope.launch {
            try {
                if (profile == null) profile = deviceDetector.detect()
                _report.value = updater.check(profile ?: DeviceProfile.EMPTY)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _report.value = null
                _message.value = "Error al comprobar: ${e.message}"
            } finally {
                _checking.value = false
            }
        }
    }

    fun updateEngine(kind: EngineKind) {
        if (_engineBusy.value != null) return
        viewModelScope.launch {
            _engineBusy.value = UpdateBusyUi(kind)
            try {
                if (profile == null) profile = deviceDetector.detect()
                val ok = updater.updateEngine(kind, profile ?: DeviceProfile.EMPTY) { p ->
                    _engineBusy.value = UpdateBusyUi(
                        kind = kind,
                        stage = p.stage,
                        fraction = p.fraction,
                    )
                }
                _message.value = if (ok) "Motore ${kind.displayName} actualizado" else "Sin actualización disponible"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = "Falló la actualización: ${e.message}"
            } finally {
                _engineBusy.value = null
                refresh()
            }
        }
    }

    fun updatePlugins() {
        if (_pluginsBusy.value) return
        viewModelScope.launch {
            _pluginsBusy.value = true
            try {
                if (profile == null) profile = deviceDetector.detect()
                val n = updater.updatePlugins(profile ?: DeviceProfile.EMPTY)
                _message.value = if (n > 0) "$n plugins actualizados" else "Sin actualizaciones de plugins"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = "Fallo al actualizar plugins: ${e.message}"
            } finally {
                _pluginsBusy.value = false
                refresh()
            }
        }
    }

    fun updateAll() {
        if (_busyAll.value) return
        viewModelScope.launch {
            _busyAll.value = true
            try {
                if (profile == null) profile = deviceDetector.detect()
                val summary = updater.updateAll(profile ?: DeviceProfile.EMPTY) { kind, p ->
                    _engineBusy.value = UpdateBusyUi(kind = kind, stage = p.stage, fraction = p.fraction)
                }
                _message.value = "Motores: ${summary.enginesUpdated}, plugins: ${summary.pluginsUpdated}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = "Fallo al actualizar: ${e.message}"
            } finally {
                _busyAll.value = false
                _engineBusy.value = null
                refresh()
            }
        }
    }

    fun dismissMessage() {
        _message.value = null
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                UpdatesViewModel(
                    app.container.appUpdater,
                    app.container.deviceDetector,
                )
            }
        }
    }
}

data class UpdateBusyUi(
    val kind: EngineKind,
    val stage: String = "",
    val fraction: Float? = null,
)
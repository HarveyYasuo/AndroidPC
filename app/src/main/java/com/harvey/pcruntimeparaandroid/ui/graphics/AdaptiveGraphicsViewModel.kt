package com.harvey.pcruntimeparaandroid.ui.graphics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.graphics.AdaptiveGraphicsPlan
import com.harvey.pcruntimeparaandroid.data.graphics.AdaptiveGraphicsRepository
import com.harvey.pcruntimeparaandroid.data.graphics.GpuCapabilityProfile
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsRoute
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsRouteKind
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AdaptiveGraphicsUi(
    val profile: GpuCapabilityProfile? = null,
    val plan: AdaptiveGraphicsPlan? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val staleReasons: List<String>? = null,
    val selectedRoute: GraphicsRouteKind? = null,
    val testConfirmed: Boolean? = null,
)

class AdaptiveGraphicsViewModel(
    private val repository: AdaptiveGraphicsRepository,
    private val appContext: android.content.Context,
) : ViewModel() {

    private val _ui = MutableStateFlow(AdaptiveGraphicsUi())
    val ui: StateFlow<AdaptiveGraphicsUi> = _ui.asStateFlow()

    init {
        refresh()
    }

    private fun refresh() {
        val profile = repository.cachedProfile()
        val stale = if (profile == null) repository.staleProfile() else null
        val staleReasons = stale?.let { repository.invalidation(it) }
        _ui.update {
            it.copy(
                profile = profile,
                plan = repository.plan(profile),
                staleReasons = staleReasons,
                selectedRoute = profile?.let { p -> repository.selectedRoute(p) },
                busy = false,
            )
        }
    }

    fun calibrate() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, message = null) }
            try {
                val profile = repository.calibrate()
                android.util.Log.i(
                    "AndroidPC-AGB",
                    "[AGB] perfil ${profile.status}: ${profile.device.name} Vulkan ${profile.device.apiVersion} " +
                        "ext=${profile.extensions.size} feat=${profile.features.size} bytes=${profile.rawBytes}",
                )
                _ui.update {
                    it.copy(
                        profile = profile,
                        plan = repository.plan(profile),
                        staleReasons = null,
                        selectedRoute = repository.selectedRoute(profile),
                        busy = false,
                        message = if (profile.profiled) {
                            "Perfil guardado (${profile.extensions.size} extensiones, ${profile.features.size} capacidades)."
                        } else {
                            "El sondeo no confirmó la GPU: ${profile.status.lowercase()}."
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, message = "Error al calibrar: ${error.message ?: error.javaClass.simpleName}") }
            }
        }
    }

    /** Accepts the deterministic recommendation and snapshots it as the stable config. */
    fun autoConfigure() {
        val state = _ui.value
        val profile = state.profile ?: return
        val route = state.plan?.recommended ?: return
        repository.rememberSelection(profile, route)
        repository.promoteToStable(profile)
        _ui.update {
            it.copy(
                selectedRoute = route,
                message = "Configuración automática: ${route.label}. Guardada como referencia estable.",
            )
        }
    }

    fun selectRoute(route: GraphicsRoute) {
        val profile = _ui.value.profile ?: return
        if (route.readiness == com.harvey.pcruntimeparaandroid.data.graphics.RouteReadiness.BLOCKED) {
            _ui.update { it.copy(message = "${route.kind.label}: ${route.blockers.firstOrNull() ?: "bloqueada"}") }
            return
        }
        repository.rememberSelection(profile, route.kind)
        _ui.update { it.copy(selectedRoute = route.kind, message = "Ruta candidata: ${route.kind.label}") }
    }

    /** Re-runs the simple native confirmation (instance + logical device creation). */
    fun testAcceleration() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, message = null) }
            try {
                val result = withContext(Dispatchers.IO) { AndroidVulkanProbe.probe() }
                android.util.Log.i("AndroidPC-AGB", "[AGB] prueba nativa: ${result.diagnostic}")
                _ui.update {
                    it.copy(
                        busy = false,
                        testConfirmed = result.hardwareConfirmed,
                        message = if (result.hardwareConfirmed) {
                            "Aceleración confirmada: ${result.deviceName} (Vulkan ${result.apiVersion})."
                        } else {
                            "Sin confirmación de hardware: ${result.status}."
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, message = "Prueba fallida: ${error.javaClass.simpleName}") }
            }
        }
    }

    /** Starts the AGB host and renders one frame through the real wire protocol. */
    fun testBridge() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, message = null) }
            try {
                val result = withContext(Dispatchers.IO) {
                    com.harvey.pcruntimeparaandroid.data.graphics.AgbTestRunner.run(appContext)
                }
                android.util.Log.i("AndroidPC-AGB", "[AGB] puente: $result")
                _ui.update { it.copy(busy = false, message = result) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, message = "Puente fallido: ${error.javaClass.simpleName}") }
            }
        }
    }

    fun restoreStable() {
        val state = _ui.value
        if (state.profile == null && state.staleReasons == null) {
            _ui.update { it.copy(message = "No hay perfil guardado que restaurar.") }
            return
        }
        val restored = repository.restoreStable()
        if (!restored) repository.forget()
        val profile = repository.cachedProfile()
        _ui.update {
            it.copy(
                profile = profile,
                plan = repository.plan(profile),
                staleReasons = null,
                selectedRoute = profile?.let { p -> repository.selectedRoute(p) },
                testConfirmed = null,
                message = if (restored) {
                    "Perfil restaurado desde la referencia estable."
                } else {
                    "Perfil borrado: la próxima calibración parte de cero."
                },
            )
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                AdaptiveGraphicsViewModel(app.container.adaptiveGraphicsRepository, app)
            }
        }
    }
}

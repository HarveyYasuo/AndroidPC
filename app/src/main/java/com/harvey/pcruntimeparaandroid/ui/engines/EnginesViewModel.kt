package com.harvey.pcruntimeparaandroid.ui.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.db.EngineVersionEntity
import com.harvey.pcruntimeparaandroid.data.device.DeviceDetector
import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.engine.EngineCancelledException
import com.harvey.pcruntimeparaandroid.data.ai.EngineAdvice
import com.harvey.pcruntimeparaandroid.data.engine.EngineCompatibility
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.engine.EngineRelease
import com.harvey.pcruntimeparaandroid.data.engine.EngineRepository
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanResult
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitCatalog
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitCancelledException
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitInstaller
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitRelease
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import com.harvey.pcruntimeparaandroid.data.runtime.WineStatus
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class InstallUi(
    val version: String,
    val stage: String,
    val fraction: Float?,
    val error: String? = null,
)

/** Estado de la descarga/instalación de un componente del kit de ejecución. */
data class RuntimeKitInstallUi(
    val version: String,
    val stage: String,
    val fraction: Float?,
    val error: String? = null,
)

/** Reparación específica de las utilidades para verificar GPU, sin reinstalar Wine. */
data class GpuToolsUi(
    val busy: Boolean = false,
    val ready: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

/** Result of the stock Android Vulkan NDK probe; not a Wine GPU verdict. */
internal data class NativeGpuUi(
    val busy: Boolean = false,
    val result: AndroidVulkanResult? = null,
)

/** Experimental PanVK glibc driver is isolated until manually tested. */
data class PanvkUi(
    val busy: Boolean = false,
    val staged: String? = null,
    val active: String? = null,
    val message: String? = null,
    val error: String? = null,
)

/** Estado del plan automático del kit de ejecución (RootFS + PRoot + binarios). */
data class RuntimeAutoUi(
    val total: Int,
    val done: Int,
    val current: String?,
    val log: List<String> = emptyList(),
    val isDone: Boolean = false,
    /** El plan se detuvo en un paso: se puede reintentar y retoma lo ya instalado. */
    val failed: Boolean = false,
    /** El dispositivo no puede ejecutar el runtime (p. ej. x86_64 con traducción arm64). */
    val unsupported: Boolean = false,
    /**
     * El kit de ejecución ya está completo: **con esto ya se puede jugar**. Lo que
     * queda (motores DXVK/Mesa/VKD3D) es opcional y puede tardar mucho según la red,
     * así que la UI lo marca como tal y permite saltarlo ("Instalar luego").
     */
    val kitReady: Boolean = false,
    /** Avance de la pieza en curso (0..1) y sus bytes: evita que la barra parezca congelada. */
    val fraction: Float? = null,
    val writtenBytes: Long? = null,
    val totalBytes: Long? = null,
) {
    val isRunning: Boolean get() = total > 0 && (done < total || current != null || isDone)
}

/** Estado del plan de descargas inteligentes (Fase 13). */
data class AutoPlanUi(
    val total: Int,
    val done: Int,
    val currentKind: EngineKind?,
) {
    val isRunning: Boolean get() = currentKind != null
}

data class EngineUi(
    val kind: EngineKind,
    val activeVersion: String?,
    val installed: List<EngineVersionEntity>,
    val releases: List<EngineRelease>,
    val compat: EngineCompatibility,
) {
    val latest: EngineRelease? get() = releases.firstOrNull()
    val hasUpdate: Boolean
        get() {
            val latestRelease = latest
            return latestRelease != null && installed.none { it.version == latestRelease.version }
        }
}

class EnginesViewModel(
    private val repository: EngineRepository,
    private val deviceDetector: DeviceDetector,
    private val runtimeResolver: RuntimeResolver,
    private val runtimeKitInstaller: RuntimeKitInstaller,
    private val wineManager: com.harvey.pcruntimeparaandroid.data.runtime.WineManager,
    private val xServerManager: com.harvey.pcruntimeparaandroid.data.display.XServerManager,
    private val engineAdvisor: com.harvey.pcruntimeparaandroid.data.ai.EngineAdvisor,
) : ViewModel() {

    private val _installs = MutableStateFlow<Map<String, InstallUi>>(emptyMap())
    val installs: StateFlow<Map<String, InstallUi>> = _installs.asStateFlow()

    private val _profile = MutableStateFlow<DeviceProfile?>(null)
    val profile: StateFlow<DeviceProfile?> = _profile.asStateFlow()

    private val _detecting = MutableStateFlow(false)
    val detecting: StateFlow<Boolean> = _detecting.asStateFlow()

    private val _plan = MutableStateFlow<AutoPlanUi?>(null)
    val plan: StateFlow<AutoPlanUi?> = _plan.asStateFlow()
    private var planJob: Job? = null

    private val _runtime = MutableStateFlow<WineStatus?>(null)
    val runtime: StateFlow<WineStatus?> = _runtime.asStateFlow()

    private val _runtimeKitVersion = MutableStateFlow<String?>(null)
    val runtimeKitVersion: StateFlow<String?> = _runtimeKitVersion.asStateFlow()

    private val _runtimeBusy = MutableStateFlow(false)
    val runtimeBusy: StateFlow<Boolean> = _runtimeBusy.asStateFlow()

    private val _runtimeKitInstall = MutableStateFlow<RuntimeKitInstallUi?>(null)
    val runtimeKitInstall: StateFlow<RuntimeKitInstallUi?> = _runtimeKitInstall.asStateFlow()

    private val _runtimeAuto = MutableStateFlow<RuntimeAutoUi?>(null)
    val runtimeAuto: StateFlow<RuntimeAutoUi?> = _runtimeAuto.asStateFlow()
    private var runtimeAutoJob: Job? = null

    private val _gpuTools = MutableStateFlow(
        GpuToolsUi(ready = wineManager.gpuProbeToolsInstalled())
    )
    val gpuTools: StateFlow<GpuToolsUi> = _gpuTools.asStateFlow()
    private var gpuToolsJob: Job? = null

    private val _nativeGpu = MutableStateFlow(NativeGpuUi())
    internal val nativeGpu: StateFlow<NativeGpuUi> = _nativeGpu.asStateFlow()
    private var nativeGpuJob: Job? = null

    private val _panvk = MutableStateFlow(
        PanvkUi(staged = wineManager.stagedPanvkId(), active = wineManager.activePanvkId())
    )
    val panvk: StateFlow<PanvkUi> = _panvk.asStateFlow()
    private var panvkJob: Job? = null

    /** Recomendación de motores por IA (null = plan local). */
    private val _advice = MutableStateFlow<EngineAdvice?>(null)
    val advice: StateFlow<EngineAdvice?> = _advice.asStateFlow()
    private var adviceJob: Job? = null

    /** Modelo del asesor ("deepseek-chat") o null si no hay clave configurada. */
    val advisorLabel: String? get() = engineAdvisor.label

    val ui: StateFlow<List<EngineUi>> = combine(
        repository.observeInstalled(),
        _installs,
        _profile,
        _advice,
    ) { installed, _, profile, advice ->
        val engines = EngineKind.entries.map { kind ->
            EngineUi(
                kind = kind,
                activeVersion = installed.firstOrNull { it.kind == kind.id && it.isActive }?.version,
                installed = installed.filter { it.kind == kind.id }.sortedByDescending { it.installedAt },
                releases = repository.releasesFor(kind, profile ?: DeviceProfile.EMPTY),
                compat = repository.compatibility(kind, profile ?: DeviceProfile.EMPTY),
            )
        }
        // La IA solo reordena: la compatibilidad la fija el detector local.
        val order = advice?.order.orEmpty()
        if (order.isEmpty()) {
            engines
        } else {
            engines.sortedWith(
                compareBy(
                    { order.indexOf(it.kind.id).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE },
                    { EngineKind.entries.indexOf(it.kind) },
                ),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        refreshDevice()
        refreshRuntime()
    }

    /** (Re)lanza la detección de arquitectura, GPU, CPU, memoria y Android. */
    fun refreshDevice() {
        if (_detecting.value) return
        _detecting.value = true
        viewModelScope.launch {
            val profile = deviceDetector.detect()
            _profile.value = profile
            _detecting.value = false
            loadAdvice(profile)
        }
    }

    /**
     * Pide (o recupera de la caché) la recomendación de motores. Es **una sola
     * llamada por dispositivo**: si ya hay una guardada para esta huella, no se
     * gasta ninguna llamada.
     */
    private fun loadAdvice(profile: DeviceProfile, force: Boolean = false) {
        if (adviceJob?.isActive == true) return
        if (!engineAdvisor.configured) return
        adviceJob = viewModelScope.launch {
            val compat = com.harvey.pcruntimeparaandroid.data.engine.EngineCompatibilityEvaluator
                .evaluate(profile)
            val advice = runCatching {
                if (force) engineAdvisor.reanalyze(profile, compat)
                else engineAdvisor.advise(profile, compat)
            }.getOrNull()
            _advice.value = advice
        }
    }

    /** Botón «Re-analizar»: fuerza una llamada nueva a la IA. */
    fun reanalyzeAdvice() {
        val profile = _profile.value ?: return
        _advice.value = null
        loadAdvice(profile, force = true)
    }

    /** (Re)comprueba el estado del kit de ejecución (PRoot/rootfs/binarios). */
    fun refreshRuntime() {
        if (_runtimeBusy.value) return
        _runtimeBusy.value = true
        viewModelScope.launch {
            _runtime.value = runCatching { runtimeResolver.status() }.getOrNull()
            _runtimeKitVersion.value = installedRuntimeKit()
            _runtimeBusy.value = false
        }
    }

    /** Versión del kit de binarios instalada (null si no hay). */
    private fun installedRuntimeKit(): String? =
        RuntimeKitCatalog.component(RuntimeSetupComponent.KIT)
            ?.let { runtimeKitInstaller.installedVersion(it) }

    /** Último binario Wine+Box64 publicado. */
    fun latestRuntimeKit(): RuntimeKitRelease? = RuntimeKitCatalog.latest()

    /** Componente publicado de un tipo (null si no existe). */
    fun runtimeComponent(kind: RuntimeSetupComponent): RuntimeKitRelease? =
        RuntimeKitCatalog.component(kind)

    /** Versión instalada real de un componente (del marcador del kit). */
    fun installedComponentVersion(release: RuntimeKitRelease): String? =
        runtimeKitInstaller.installedVersion(release)

    /** Componentes que faltan en el kit de ejecución, en orden de instalación.
     *  Solo se incluyen los que tienen artefacto publicado (url no vacía). */
    private fun missingRuntimeComponents(): List<RuntimeKitRelease> {
        val s = _runtime.value
        return RuntimeKitCatalog.plan().filter { release ->
            release.url.isNotBlank() && when (release.kind) {
                RuntimeSetupComponent.ROOTFS -> s == null || !s.rootfsReady
                RuntimeSetupComponent.PROOT -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    s == null || !s.prootReady || installed != release.version
                }
                RuntimeSetupComponent.KIT -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    s == null || s.box64Version == null || s.wineVersion == null || installed != release.version
                }
                RuntimeSetupComponent.BOX86 -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    s == null || !File(runtimeResolver.rootfsDir, "usr/bin/box86").exists() || installed != release.version
                }
                RuntimeSetupComponent.WINE_BIN -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.wineBinUsable() || installed != release.version
                }
                RuntimeSetupComponent.WINE_LIB -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.wineLibUsable() || installed != release.version
                }
                RuntimeSetupComponent.WINE_I386 -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.wineI386Usable() || installed != release.version
                }
                RuntimeSetupComponent.HANGOVER -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.hangoverWineUsable() || installed != release.version
                }
                RuntimeSetupComponent.HANGOVER_FEX -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.hangoverFexUsable() || installed != release.version
                }
                RuntimeSetupComponent.FEX -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.fexUsable() || installed != release.version
                }
                RuntimeSetupComponent.FEXROOTFS -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.fexRootfsUsable() || installed != release.version
                }
                RuntimeSetupComponent.BOX64_WINLATOR -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.box64WinlatorUsable() || installed != release.version
                }
                RuntimeSetupComponent.WL_ROOTFS -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.wlRootfsUsable() || installed != release.version
                }
                RuntimeSetupComponent.WINE_ANDROID -> {
                    val installed = runtimeKitInstaller.installedVersion(release)
                    !runtimeResolver.wineAndroidUsable() || installed != release.version
                }
            }
        }
    }

    /** Descarga e instala un componente del kit. */
    fun installRuntimeComponent(release: RuntimeKitRelease) {
        if (_runtimeKitInstall.value != null) return
        if (runtimeKitInstaller.isInstalled(release)) {
            refreshRuntime()
            return
        }
        _runtimeKitInstall.value = RuntimeKitInstallUi(release.version, "Preparando", null)
        viewModelScope.launch {
            try {
                runtimeKitInstaller.install(release) { progress ->
                    _runtimeKitInstall.value = RuntimeKitInstallUi(
                        version = progress.version,
                        stage = progress.stage,
                        fraction = progress.fraction,
                    )
                }
                _runtimeKitInstall.value = null
                refreshRuntime()
            } catch (e: RuntimeKitCancelledException) {
                _runtimeKitInstall.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _runtimeKitInstall.value = RuntimeKitInstallUi(
                    version = release.version,
                    stage = "",
                    fraction = null,
                    error = e.message ?: "Error al instalar ${release.kind.label}",
                )
            }
        }
    }

    fun cancelRuntimeComponent(release: RuntimeKitRelease) {
        _runtimeKitInstall.update { it?.copy(stage = "Cancelando…") }
        viewModelScope.launch { runtimeKitInstaller.cancel(release) }
    }

    fun dismissRuntimeComponentError() {
        _runtimeKitInstall.value = null
    }

    /**
     * Configura automáticamente el kit de ejecución: instala por orden los
     * componentes que faltan (RootFS → PRoot → binarios Wine+Box64).
     */
    fun configureRuntimeAutomatically() = configureRuntimeAutomatically(isolatedGpuProbe = false)

    internal fun prepareRuntimeForIsolatedGpuProbe() {
        check(BuildConfig.BUILD_TYPE == "qa")
        configureRuntimeAutomatically(isolatedGpuProbe = true)
    }

    private fun configureRuntimeAutomatically(isolatedGpuProbe: Boolean) {
        // En curso: no relanzar. Si el plan falló, volver a pulsar equivale a reintentar.
        _runtimeAuto.value?.let { if (it.isRunning && !it.failed) return }
        runtimeAutoJob = viewModelScope.launch {
            // Guarda de arquitectura: el runtime son binarios arm64 nativos (PRoot arm64
            // + box64 + Wine + rootfs arm64). En x86_64 —aunque el sistema anuncie
            // arm64-v8a por traducción— los pasos que ejecutan binarios arm64 (el apt y
            // todos los siguientes) fallan y el plan se quedaba a medias sin explicación.
            val detected = _profile.value ?: deviceDetector.detect().also { _profile.value = it }
            if (!detected.isArm64) {
                _runtimeAuto.value = RuntimeAutoUi(
                    total = 1,
                    done = 0,
                    current = "Arquitectura ${detected.primaryAbi}: no soportada",
                    log = listOf(
                        "Arquitectura principal detectada: ${detected.primaryAbi}",
                        "ABIs del sistema: ${detected.abis.joinToString(", ")}",
                        "",
                        "Esta aplicación ejecuta su runtime con binarios arm64 nativos",
                        "(PRoot arm64 + box64 + Wine + rootfs arm64).",
                        "",
                        "En un dispositivo x86_64 —aunque anuncie arm64-v8a por traducción—",
                        "el 'apt' y el resto de pasos que ejecutan binarios arm64 no funcionan.",
                        "Usa un dispositivo con chip arm64 real (móvil o tablet).",
                    ),
                    isDone = true,
                    unsupported = true,
                )
                return@launch
            }
            // Refresca el estado real ANTES de planificar: si no, con `_runtime`
            // nulo se reinstalaría todo aunque ya estuviera listo.
            _runtime.value = runCatching { runtimeResolver.status() }.getOrNull()
            _runtimeKitVersion.value = installedRuntimeKit()
            val plan = missingRuntimeComponents()
            // El kit (Wine 11 x86_64) se instala DESPUÉS de apt: si no, el
            // paquete wine de Ubuntu (arm64) sobrescribe sus binarios y box64
            // no puede emularlo.
            // KIT y WineHQ van DESPUÉS de apt. Orden: KIT (box64) → WineHQ.
            val postSetup = setOf(
                RuntimeSetupComponent.KIT,
                RuntimeSetupComponent.WINE_BIN,
                RuntimeSetupComponent.WINE_LIB,
                RuntimeSetupComponent.WINE_I386,
                RuntimeSetupComponent.HANGOVER,
                RuntimeSetupComponent.HANGOVER_FEX,
                RuntimeSetupComponent.FEX,
                RuntimeSetupComponent.FEXROOTFS,
                RuntimeSetupComponent.BOX64_WINLATOR,
                RuntimeSetupComponent.WL_ROOTFS,
                RuntimeSetupComponent.WINE_ANDROID,
            )
            val kitComponents = plan.filter { it.kind in postSetup }
            val beforeSetup = plan.filter { it.kind !in postSetup }
            // The isolated probe runs its own wineboot with its own X server.
            val setupSteps = if (isolatedGpuProbe) "APT" else "APT + Wine"
            val total = plan.size + if (isolatedGpuProbe) 1 else 2
            _runtimeAuto.value = RuntimeAutoUi(
                total = total,
                done = 0,
                current = null,
                log = listOf(
                    "Pasos del plan: $total (${plan.size} piezas pendientes + $setupSteps).",
                    if (plan.isEmpty()) {
                        "No falta ninguna pieza del kit; solo se refresca el entorno."
                    } else {
                        "Pendientes: " + plan.joinToString { it.kind.label }
                    },
                    "",
                ),
            )
            var done = 0
            // Paso en curso, para poder decir exactamente dónde se detuvo el plan.
            var step = "Preparación del plan"
            try {
                beforeSetup.forEach { release ->
                    step = release.kind.label
                    _runtimeAuto.update { it?.copy(current = release.kind.label, fraction = null, writtenBytes = null, totalBytes = null) }
                    installRuntimeAutomatically(release)
                    done++
                    _runtimeAuto.update { it?.copy(done = done) }
                }

                // Entorno x86_64 (apt): libc6/libvulkan/X11. No instala Wine.
                step = "Entorno (apt)"
                _runtimeAuto.update { it?.copy(current = "Preparando entorno x86_64...", fraction = null, writtenBytes = null, totalBytes = null) }
                val aptCode = wineManager.setupRootfs { line ->
                    _runtimeAuto.update { it?.copy(
                        current = line,
                        log = (it.log + line).takeLast(400)
                    ) }
                }
                // Si apt falla, se detiene aquí: antes se ignoraba y seguía como
                // si todo hubiera ido bien.
                if (aptCode != 0) {
                    throw IllegalStateException("Entorno x86_64 falló (código $aptCode)")
                }
                done++
                _runtimeAuto.update { it?.copy(done = done) }

                // Kit Wine + Box64 al final, para que sus binarios manden.
                kitComponents.forEach { release ->
                    step = release.kind.label
                    _runtimeAuto.update { it?.copy(current = release.kind.label, fraction = null, writtenBytes = null, totalBytes = null) }
                    installRuntimeAutomatically(release)
                    done++
                    _runtimeAuto.update { it?.copy(done = done) }
                }

                if (isolatedGpuProbe) {
                    step = "Verificando kit para el sondeo aislado"
                    val missing = withContext(Dispatchers.IO) { plan.filterNot(runtimeKitInstaller::isInstalled) }
                    check(missing.isEmpty()) { "Piezas sin instalar: ${missing.joinToString { it.kind.label }}" }
                    _runtimeAuto.update { it?.copy(
                        current = "Kit listo para el sondeo aislado", kitReady = true, isDone = true,
                    ) }
                    return@launch
                }

                // Warm-up: realizar el lento wineboot durante la primera instalación,
                // no cuando el usuario pulse por primera vez «Jugar».
                // Xvfb se usa de forma temporal; nunca mostramos el escritorio de Wine.
                step = "Preparando Wine por primera vez"
                _runtimeAuto.update { it?.copy(
                    current = "Inicializando Wine (primera vez)…",
                    fraction = null, writtenBytes = null, totalBytes = null,
                ) }
                val alreadyPrepared = wineManager.isSharedPrefixInitialized()
                val skipWarmup = wineManager.hasOtherSharedPrefixBackend() || xServerManager.isRunning()
                if (!alreadyPrepared && !skipWarmup) {
                    val warmConfig = com.harvey.pcruntimeparaandroid.data.display.DisplayConfig(
                        width = 960, height = 540,
                    )
                    if (!withContext(Dispatchers.IO) { xServerManager.start(warmConfig) }) {
                        throw IllegalStateException("No se pudo iniciar Xvfb para preparar Wine")
                    }
                    try {
                        val warmStartedAt = android.os.SystemClock.elapsedRealtime()
                        val wineCode = wineManager.createPrefix(
                            RuntimeResolver.SHARED_PREFIX_NAME,
                            is64Bit = true,
                        ) { line ->
                            _runtimeAuto.update { it?.copy(
                                log = (it.log + line).takeLast(400),
                            ) }
                        }
                        if (wineCode != 0 || !wineManager.isSharedPrefixInitialized()) {
                            throw IllegalStateException("wineboot no terminó correctamente (código $wineCode)")
                        }
                        val warmElapsedMs = android.os.SystemClock.elapsedRealtime() - warmStartedAt
                        _runtimeAuto.update { it?.copy(
                            log = (it.log + "[WARMUP] wineboot inicial completado en ${warmElapsedMs} ms").takeLast(400),
                        ) }
                    } finally {
                        xServerManager.stop()
                        // stop() cierra Xvfb de forma asíncrona; dejar que libere
                        // el socket :0 antes de permitir iniciar una partida.
                        kotlinx.coroutines.delay(700)
                    }
                }
                val warmReady = wineManager.isSharedPrefixInitialized()
                if (warmReady) {
                    step = "Optimizando lanzamiento rápido"
                    _runtimeAuto.update { it?.copy(current = step) }
                    val fast = wineManager.prepareFastLaunch { line ->
                        _runtimeAuto.update { it?.copy(log = (it.log + line).takeLast(400)) }
                    }
                    _runtimeAuto.update { it?.copy(
                        log = (it.log + if (fast) {
                            "[FAST] Wine directo comprobado; resultado guardado para próximos inicios."
                        } else {
                            "[FAST] Se conserva el modo compatible con PRoot; sin pruebas repetidas al jugar."
                        }).takeLast(400),
                    ) }
                }
                val warmNote = when {
                    warmReady -> "[✓] Prefijo Wine inicializado y reutilizable."
                    wineManager.hasOtherSharedPrefixBackend() ->
                        "[i] Prefijo de otro backend conservado; no se modificó."
                    else -> "[i] Xvfb ocupado: Wine se preparará al iniciar el juego."
                }
                done++
                _runtimeAuto.update { it?.copy(
                    done = done,
                    log = (it.log + warmNote).takeLast(400),
                ) }

                // Los motores gráficos son opcionales; Wine ya quedó preparado.
                runCatching { refreshRuntime() }
                _runtimeAuto.update {
                    it?.copy(
                        current = "Kit listo: ya puedes jugar",
                        kitReady = true,
                        fraction = null,
                        writtenBytes = null,
                        totalBytes = null,
                        log = it.log + "\n\n[✓] Kit de ejecución instalado." +
                            "\n[i] Motores gráficos recomendados: instalación opcional.",
                    )
                }

                // Fase final: Instalar motores recomendados (DXVK, VKD3D...) automáticamente
                step = "Motores gráficos"
                _runtimeAuto.update { it?.copy(current = "Instalando motores gráficos recomendados...", fraction = null, writtenBytes = null, totalBytes = null) }
                val p = _profile.value ?: deviceDetector.detect()
                val installed = repository.observeInstalled().first()
                val queue = repository.plan(p).mapNotNull { compat ->
                    val release = repository.releasesFor(compat.kind, p).firstOrNull()
                    val alreadyInstalled = release != null &&
                        installed.any { it.kind == compat.kind.id && it.version == release.version }
                    if (release != null && !alreadyInstalled) compat.kind to release else null
                }

                queue.forEach { (kind, release) ->
                    _runtimeAuto.update { it?.copy(current = "${kind.displayName}: descargando (opcional)", fraction = null, writtenBytes = null, totalBytes = null) }
                    repository.install(release) { progress ->
                        val logLine = "${kind.displayName}: ${progress.stage}"
                        _runtimeAuto.update { it?.copy(
                            log = if (it.log.lastOrNull() == logLine) it.log else (it.log + logLine).takeLast(400),
                            fraction = progress.fraction,
                            writtenBytes = progress.writtenBytes,
                            totalBytes = progress.totalBytes,
                        ) }
                    }
                    awaitDone(kind.id)
                }

                // Si acabamos de instalar DXVK/VKD3D, copiarlos al prefijo
                // una vez, sin esperar al lanzamiento del primer juego.
                if (wineManager.isSharedPrefixInitialized() && !xServerManager.isRunning()) {
                    step = "Preparando motores en Wine"
                    _runtimeAuto.update { it?.copy(current = step) }
                    withContext(Dispatchers.IO) {
                        wineManager.ensureOverlays(RuntimeResolver.SHARED_PREFIX_NAME) { line ->
                            _runtimeAuto.update { it?.copy(log = (it.log + line).takeLast(400)) }
                        }
                    }
                }
                _runtimeAuto.update { it?.copy(current = "Instalación completa", log = it.log + "\n\n[✓] TODO EL SISTEMA ESTÁ LISTO", isDone = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _runtimeAuto.update {
                    it?.copy(
                        current = "Fallo en: $step",
                        log = it.log + "\n\n[!] ERROR en $step: ${e.message}" +
                            "\n[!] Pulsa «Reintentar»: se retoma desde el primer paso pendiente.",
                        isDone = true,
                        failed = true,
                    )
                }
            } finally {
                if (coroutineContext[Job]?.isActive == true && _runtimeAuto.value?.isDone != true) {
                    _runtimeAuto.value = null
                }
            }
            refreshRuntime()
        }
    }

    private suspend fun installRuntimeAutomatically(release: RuntimeKitRelease) {
        if (runtimeKitInstaller.isInstalled(release)) return
        try {
            runtimeKitInstaller.install(release) { progress ->
                _runtimeAuto.update { it?.copy(
                    current = "${release.kind.label}: ${progress.stage}",
                    log = if (it.log.lastOrNull() == progress.stage) it.log else (it.log + progress.stage).takeLast(100),
                    fraction = progress.fraction,
                    writtenBytes = progress.writtenBytes,
                    totalBytes = progress.totalBytes,
                ) }
            }
        } catch (e: RuntimeKitCancelledException) {
            // Cancelado por el usuario.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _runtimeAuto.update { it?.copy(log = it.log + "Error: ${e.message}") }
            // Detiene el plan (el catch de arriba marca el paso): continuar dejaría
            // un runtime a medias y un "TODO LISTO" falso. «Reintentar» retoma aquí.
            throw e
        }
    }

    fun cancelRuntimeAuto() {
        runtimeAutoJob?.cancel()
        _runtimeAuto.value = null
    }

    /** Cierra el panel de progreso (tras terminar o cancelar). */
    fun dismissRuntimeAuto() {
        _runtimeAuto.value = null
    }

    /** Import only; an unknown driver is never executed by this method. */
    fun importPanvk(uri: android.net.Uri) {
        if (panvkJob?.isActive == true) return
        panvkJob = viewModelScope.launch {
            _panvk.update { it.copy(busy = true, error = null, message = "Inspeccionando ELF glibc…") }
            try {
                val id = wineManager.importPanvkCandidate(uri)
                _panvk.value = PanvkUi(
                    staged = id, active = wineManager.activePanvkId(),
                    message = "PanVK aislado (SHA $id). NO está habilitado. " +
                        "Para probarlo, confirma el riesgo experimental."
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _panvk.value = PanvkUi(
                    staged = wineManager.stagedPanvkId(),
                    active = wineManager.activePanvkId(),
                    error = error.message ?: "Paquete PanVK incompatible."
                )
            } finally {
                _panvk.update { it.copy(busy = false) }
            }
        }
    }

    /** Runs untrusted experimental GPU code only after explicit UI consent. */
    fun testPanvk(withDxvk: Boolean = false) {
        if (panvkJob?.isActive == true || xServerManager.isRunning() ||
            runtimeAutoJob?.isActive == true
        ) return
        panvkJob = viewModelScope.launch {
            val busyMessage = if (withDxvk) "Probando Direct3D 11/DXVK…" else "Probando GPU en PRoot…"
            _panvk.update { it.copy(busy = true, error = null, message = busyMessage) }
            try {
                val notes = mutableListOf<String>()
                val valid = wineManager.testStagedPanvk(withDxvk) { line ->
                    if (line.contains("[PANVK]")) {
                        notes.add(line.take(180))
                        android.util.Log.i("AndroidPC-GPU", line)
                    }
                }
                _panvk.value = PanvkUi(
                    staged = wineManager.stagedPanvkId(),
                    active = wineManager.activePanvkId(),
                    message = if (valid && withDxvk) {
                        "DXVK presentó los dos colores de la prueba Direct3D 11 en X11."
                    } else if (valid) {
                        "PanVK ejecutó vkcube en X11 y cambió el framebuffer."
                    } else {
                        notes.firstOrNull { it.contains("RECHAZADO") } ?:
                            notes.lastOrNull() ?: "PanVK no pasó el sondeo; sigue desactivado."
                    }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _panvk.value = PanvkUi(
                    staged = wineManager.stagedPanvkId(),
                    active = wineManager.activePanvkId(),
                    error = error.message ?: "La prueba de PanVK falló."
                )
            } finally {
                _panvk.update { it.copy(busy = false) }
            }
        }
    }

    fun disablePanvk() {
        if (panvkJob?.isActive == true) return
        wineManager.disablePanvkCandidate()
        _panvk.value = PanvkUi(
            staged = wineManager.stagedPanvkId(), active = null,
            message = "PanVK desactivado; controlador Android/RootFS intacto."
        )
    }

    /** Explicit NDK Vulkan test on the host; never authorizes guest launches. */
    fun probeNativeGpu() {
        if (nativeGpuJob?.isActive == true) return
        nativeGpuJob = viewModelScope.launch {
            _nativeGpu.value = NativeGpuUi(busy = true)
            try {
                val result = withContext(Dispatchers.IO) {
                    AndroidVulkanProbe.probe().also {
                        android.util.Log.i("AndroidPC-GPU", "[GPU] Vulkan Android JNI: ${it.diagnostic}")
                    }
                }
                _nativeGpu.value = NativeGpuUi(result = result)
                try {
                    wineManager.inspectGuestGpuPaths { android.util.Log.i("AndroidPC-GPU", it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.w("AndroidPC-GPU", "[GPU-PATH] PRoot: ${error.javaClass.simpleName}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _nativeGpu.value = NativeGpuUi(
                    result = AndroidVulkanProbe.parse(
                        "ERROR|probe_exception=" + error.javaClass.simpleName
                    )
                )
            } finally {
                _nativeGpu.update { it.copy(busy = false) }
            }
        }
    }

    /** Una acción reparadora para instalaciones existentes: no descargar RootFS. */
    fun prepareGpuTools() {
        if (gpuToolsJob?.isActive == true || runtimeAutoJob?.isActive == true) return
        if (xServerManager.isRunning()) {
            _gpuTools.value = GpuToolsUi(
                ready = wineManager.gpuProbeToolsInstalled(),
                error = "Cierra primero el juego o el escritorio Wine antes de preparar GPU.",
            )
            return
        }
        gpuToolsJob = viewModelScope.launch {
            _gpuTools.value = GpuToolsUi(
                busy = true,
                ready = false,
                message = "Comprobando vulkaninfo y glxinfo…",
            )
            try {
                val ok = wineManager.prepareGpuProbeTools { line ->
                    val safeLine = line.take(200)
                    if (safeLine.contains("[GPU]") ||
                        safeLine.contains("error", ignoreCase = true)
                    ) {
                        _gpuTools.update { it.copy(message = safeLine) }
                    }
                }
                _gpuTools.value = if (ok) GpuToolsUi(
                    ready = true,
                    message = "Verificadores listos. La aceleración real se comprueba al iniciar el juego.",
                ) else GpuToolsUi(
                    ready = false,
                    error = "No se pudieron instalar las herramientas. " +
                        "Comprueba Internet y los repositorios APT de tu runtime.",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _gpuTools.value = GpuToolsUi(
                    ready = false,
                    error = "Error preparando GPU: ${error.message}",
                )
            } finally {
                if (_gpuTools.value.busy) {
                    _gpuTools.update { it.copy(busy = false) }
                }
            }
        }
    }

    fun install(kind: EngineKind, release: EngineRelease) {
        val key = kind.id
        // Fase 13: bloquea la descarga de componentes no compatibles.
        _profile.value?.let { profile ->
            val compat = repository.compatibility(kind, profile)
            if (!compat.isSupported) {
                _installs.update { current ->
                    current + (key to InstallUi(
                        version = release.version,
                        stage = "",
                        fraction = null,
                        error = compat.summary,
                    ))
                }
                return
            }
        }
        _installs.update { it + (key to InstallUi(release.version, "Preparando", null)) }
        viewModelScope.launch {
            try {
                repository.install(release) { progress ->
                    _installs.update { current ->
                        current + (key to InstallUi(
                            version = progress.version,
                            stage = progress.stage,
                            fraction = progress.fraction,
                        ))
                    }
                }
                _installs.update { it - key }
            } catch (e: EngineCancelledException) {
                _installs.update { it - key }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _installs.update { current ->
                    current + (key to InstallUi(
                        version = release.version,
                        stage = "",
                        fraction = null,
                        error = e.message ?: "Error de instalación",
                    ))
                }
            }
        }
    }

    fun cancel(kind: EngineKind) {
        val active = installs.value[kind.id] ?: return
        _installs.update { it + (kind.id to active.copy(stage = "Cancelando…")) }
        viewModelScope.launch { repository.cancel(kind.id, active.version) }
    }

    fun cancelPlan() {
        planJob?.cancel()
        _plan.value = null
    }

    /**
     * Descarga secuencialmente todos los motores compatibles con el terminal
     * detectado (Fase 13). Convierte [EngineRepository.plan] en una cola de
     * instalaciones con progreso global.
     */
    fun installRecommended() {
        val p = _profile.value ?: run { refreshDevice(); return }
        if (_plan.value?.isRunning == true) return
        planJob = viewModelScope.launch {
            val installed = repository.observeInstalled().first()
            val queue = repository.plan(p).mapNotNull { compat ->
                val release = repository.releasesFor(compat.kind, p).firstOrNull()
                val alreadyInstalled = release != null &&
                    installed.any { it.kind == compat.kind.id && it.version == release.version }
                if (release != null && !alreadyInstalled) compat.kind to release else null
            }
            val total = queue.size
            _plan.value = AutoPlanUi(total, 0, null)
            var done = 0
            try {
                queue.forEach { (kind, release) ->
                    _plan.value = AutoPlanUi(total, done, kind)
                    install(kind, release)
                    awaitDone(kind.id)
                    done++
                    _plan.value = AutoPlanUi(total, done, null)
                }
            } finally {
                if (coroutineContext[Job]?.isActive == true) {
                    _plan.value = AutoPlanUi(total, done, null)
                }
            }
        }
    }

    private suspend fun awaitDone(kindId: String) {
        while (installs.value.containsKey(kindId)) {
            if (installs.value[kindId]?.error != null) return
            kotlinx.coroutines.delay(250)
        }
    }

    fun activate(kind: EngineKind, version: String) {
        viewModelScope.launch { repository.activate(kind.id, version) }
    }

    fun uninstall(kind: EngineKind, version: String) {
        viewModelScope.launch { repository.uninstall(kind.id, version) }
    }

    fun verify(kind: EngineKind, version: String) {
        viewModelScope.launch { repository.verify(kind.id, version) }
    }

    fun dismissError(kind: EngineKind) {
        _installs.update { it - kind.id }
    }

    /**
     * Ejecuta la preparación del RootFS: multiarch + libc6:amd64 + wine64.
     */
    fun prepareRootfs() {
        if (_runtimeBusy.value) return
        _runtimeBusy.value = true
        viewModelScope.launch {
            _runtimeAuto.value = RuntimeAutoUi(1, 0, "Preparando sistema x86_64")
            try {
                val code = wineManager.setupRootfs { line ->
                    _runtimeAuto.update { it?.copy(
                        current = line,
                        log = (it.log + line).takeLast(400)
                    ) }
                }
                if (code == 0) {
                    _runtimeAuto.update { it?.copy(current = "Finalizado", isDone = true) }
                } else {
                    _runtimeAuto.update { it?.copy(current = null, log = it.log + "Fallo crítico (código $code)", isDone = true) }
                }
            } catch (e: Exception) {
                _runtimeAuto.update { it?.copy(current = null, log = it.log + "Error: ${e.message}", isDone = true) }
            } finally {
                _runtimeBusy.value = false
                refreshRuntime()
            }
        }
    }

    /**
     * Compila Box86 desde fuente.
     */
    fun buildBox86() {
        if (_runtimeBusy.value) return
        _runtimeBusy.value = true
        viewModelScope.launch {
            _runtimeAuto.value = RuntimeAutoUi(1, 0, "Compilando Box86 desde fuente", emptyList())
            try {
                val code = wineManager.compileBox86 { line ->
                    _runtimeAuto.update { it?.copy(
                        current = line,
                        log = (it.log + line).takeLast(400)
                    ) }
                }
                if (code == 0) {
                    _runtimeAuto.update { it?.copy(current = "Finalizado", isDone = true) }
                } else {
                    _runtimeAuto.update { it?.copy(current = null, log = it.log + "Error en compilación (código $code)", isDone = true) }
                }
            } catch (e: Exception) {
                _runtimeAuto.update { it?.copy(current = null, log = it.log + "Error: ${e.message}", isDone = true) }
            } finally {
                _runtimeBusy.value = false
                refreshRuntime()
            }
        }
    }

    /** Compila Box64 desde `main` (para x64; el v0.4.4 del kit revienta). */
    fun buildBox64() {
        if (_runtimeBusy.value) return
        _runtimeBusy.value = true
        viewModelScope.launch {
            _runtimeAuto.value = RuntimeAutoUi(1, 0, "Compilando Box64 (main)", emptyList())
            try {
                val code = wineManager.compileBox64 { line ->
                    _runtimeAuto.update { it?.copy(
                        current = line,
                        log = (it.log + line).takeLast(400)
                    ) }
                }
                if (code == 0) {
                    _runtimeAuto.update { it?.copy(current = "Finalizado", isDone = true) }
                } else {
                    _runtimeAuto.update { it?.copy(current = null, log = it.log + "Error en compilación (código $code)", isDone = true) }
                }
            } catch (e: Exception) {
                _runtimeAuto.update { it?.copy(current = null, log = it.log + "Error: ${e.message}", isDone = true) }
            } finally {
                _runtimeBusy.value = false
                refreshRuntime()
            }
        }
    }

    /**
     * Prueba de humo de Wine (`wine --version` y `wine cmd /c ver`) sobre un
     * prefijo de test. El resultado se muestra en el panel de log del kit.
     */
    fun testWine() {
        if (_runtimeAuto.value?.isRunning == true) return
        runtimeAutoJob = viewModelScope.launch {
            _runtimeAuto.value = RuntimeAutoUi(1, 0, "Probando Wine…", emptyList())
            try {
                // `wine cmd` abre una ventana de consola: hace falta un display.
                _runtimeAuto.update { it?.copy(log = it.log + "[display] Iniciando servidor X…") }
                val displayReady = withContext(Dispatchers.IO) {
                    xServerManager.start(com.harvey.pcruntimeparaandroid.data.display.DisplayConfig())
                }
                _runtimeAuto.update {
                    it?.copy(
                        log = it.log + if (displayReady) "[display] Xvfb listo"
                        else "[display] Xvfb no disponible (el test puede fallar al crear ventanas)",
                    )
                }
                val code = wineManager.testWine { line ->
                    _runtimeAuto.update {
                        it?.copy(current = line.take(120), log = (it.log + line).takeLast(600))
                    }
                }
                _runtimeAuto.update {
                    it?.copy(
                        current = null,
                        done = 1,
                        log = it.log + if (code == 0) "\n[✓] Wine funciona" else "\n[!] Wine falló (código $code)",
                        isDone = true,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _runtimeAuto.update {
                    it?.copy(current = null, done = 1, log = it.log + "\n[!] Error: ${e.message}", isDone = true)
                }
            } finally {
                withContext(Dispatchers.IO) { xServerManager.stop() }
            }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                EnginesViewModel(
                    app.container.engineRepository,
                    app.container.deviceDetector,
                    app.container.runtimeResolver,
                    app.container.runtimeKitInstaller,
                    app.container.wineManager,
                    app.container.xServerManager,
                    app.container.engineAdvisor,
                )
            }
        }
    }
}

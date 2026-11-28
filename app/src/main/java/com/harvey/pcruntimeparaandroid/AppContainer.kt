package com.harvey.pcruntimeparaandroid

import android.content.Context
import com.harvey.pcruntimeparaandroid.data.ai.AiClient
import com.harvey.pcruntimeparaandroid.data.ai.EngineAdvisor
import com.harvey.pcruntimeparaandroid.data.cache.AppCacheManager
import com.harvey.pcruntimeparaandroid.data.cache.Preloader
import com.harvey.pcruntimeparaandroid.data.cache.ShaderCacheManager
import com.harvey.pcruntimeparaandroid.data.db.AppDatabase
import com.harvey.pcruntimeparaandroid.data.device.DeviceDetector
import com.harvey.pcruntimeparaandroid.data.display.XServerManager
import com.harvey.pcruntimeparaandroid.data.engine.EngineInstaller
import com.harvey.pcruntimeparaandroid.data.engine.EngineRepository
import com.harvey.pcruntimeparaandroid.data.files.GameFilesManager
import com.harvey.pcruntimeparaandroid.data.mods.ModsManager
import com.harvey.pcruntimeparaandroid.data.plugins.PluginController
import com.harvey.pcruntimeparaandroid.data.record.RecorderController
import com.harvey.pcruntimeparaandroid.data.repo.CompatibilityRepository
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitInstaller
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import com.harvey.pcruntimeparaandroid.data.runtime.WineManager
import com.harvey.pcruntimeparaandroid.data.runtime.WineRunner
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import com.harvey.pcruntimeparaandroid.data.telemetry.TelemetryController
import com.harvey.pcruntimeparaandroid.data.update.AppUpdater

/**
 * Contenedor de dependencias simple (patrón Manual DI de la guía de Android).
 * Se crea una única vez en [PCLauncherApplication].
 */
class AppContainer(context: Context) {

    private val database = AppDatabase.getInstance(context)

    val gameRepository: GameRepository by lazy {
        GameRepository(database.gameDao(), database.gameProfileDao(), database.controlProfileDao())
    }

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(context)
    }

    /** AGB - perfiles persistentes de capacidades graficas y rutas candidatas. */
    val adaptiveGraphicsRepository: com.harvey.pcruntimeparaandroid.data.graphics.AdaptiveGraphicsRepository by lazy {
        com.harvey.pcruntimeparaandroid.data.graphics.AdaptiveGraphicsRepository(
            com.harvey.pcruntimeparaandroid.data.graphics.GraphicsCapabilityStore(
                context,
                runtimeId = "prort+wine+box64:" + BuildConfig.VERSION_NAME,
                backendId = "android-vulkan-native",
            ),
        )
    }

    val compatibilityRepository: CompatibilityRepository by lazy {
        CompatibilityRepository(database.compatibilityDao())
    }

    val gameScanner: GameScanner by lazy {
        GameScanner(context)
    }

    val engineRepository: EngineRepository by lazy {
        EngineRepository(database.engineVersionDao(), EngineInstaller(context))
    }

    /** Fase 13 — Descargas Inteligentes. Detección de arquitectura, GPU, CPU, memoria y Android. */
    val deviceDetector: DeviceDetector by lazy {
        DeviceDetector(context)
    }

    // ------------------------------------------------------------------
    //  Fase 14 — Actualizador (motores + plugins sin reinstalar)
    // ------------------------------------------------------------------

    val appUpdater: AppUpdater by lazy {
        AppUpdater(engineRepository, pluginController)
    }

    // ------------------------------------------------------------------
    //  Fase 15 — Telemetría opcional (consentimiento en Ajustes)
    // ------------------------------------------------------------------

    val telemetryController: TelemetryController by lazy {
        TelemetryController(context, settingsRepository)
    }

    val runtimeResolver: RuntimeResolver by lazy {
        RuntimeResolver(context, engineRepository)
    }

    val runtimeKitInstaller: RuntimeKitInstaller by lazy {
        RuntimeKitInstaller(context, runtimeResolver)
    }

    val wineManager: WineManager by lazy {
        WineManager(runtimeResolver, WineRunner(), runtimeKitInstaller, pluginEnvProvider = { pluginController.environment() })
    }

    /** Servidor X embebido (Xvfb bajo PRoot) con presentación en `SurfaceView`. */
    val xServerManager: XServerManager by lazy {
        XServerManager(context, runtimeResolver, wineManager)
    }

    // ------------------------------------------------------------------
    //  Fase 12 — Plugins (FPS, Overlay, Traductor, Grabador, Mods, IA)
    // ------------------------------------------------------------------

    val pluginController: PluginController by lazy {
        PluginController(context)
    }

    val recorderController: RecorderController by lazy {
        RecorderController(context)
    }

    val modsManager: ModsManager by lazy {
        ModsManager(context)
    }

    val aiClient: AiClient by lazy {
        AiClient()
    }

    /** Recomendador de motores con IA (DeepSeek): una llamada por dispositivo. */
    val engineAdvisor: EngineAdvisor by lazy {
        EngineAdvisor(aiClient, settingsRepository)
    }

    val gameFilesManager: GameFilesManager by lazy {
        GameFilesManager(context)
    }

    // ------------------------------------------------------------------
    //  Fase 10 — Optimización (caché, precarga, shaders, memoria, compresión)
    // ------------------------------------------------------------------

    val appCacheManager: AppCacheManager by lazy {
        AppCacheManager(context)
    }

    val shaderCacheManager: ShaderCacheManager by lazy {
        ShaderCacheManager(context)
    }

    val preloader: Preloader by lazy {
        Preloader(context, gameRepository, settingsRepository, gameScanner, appCacheManager, shaderCacheManager)
    }
}
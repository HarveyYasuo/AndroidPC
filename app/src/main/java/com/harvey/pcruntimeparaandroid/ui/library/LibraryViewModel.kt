package com.harvey.pcruntimeparaandroid.ui.library

import android.content.Context

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.db.ControlProfileEntity
import com.harvey.pcruntimeparaandroid.data.db.EngineVersionEntity
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import com.harvey.pcruntimeparaandroid.data.controls.ControlCodec
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.ControlZone
import com.harvey.pcruntimeparaandroid.data.controls.DefaultBandsLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultFramedLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultNeonLayout
import com.harvey.pcruntimeparaandroid.data.repo.BandsAspect
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.display.XServerManager
import com.harvey.pcruntimeparaandroid.data.display.XServerState
import com.harvey.pcruntimeparaandroid.data.engine.EngineRepository
import com.harvey.pcruntimeparaandroid.data.repo.GameRepository
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import com.harvey.pcruntimeparaandroid.data.runtime.WineManager
import com.harvey.pcruntimeparaandroid.data.runtime.SoftwareRendererDeclinedException
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeLog
import com.harvey.pcruntimeparaandroid.data.scan.GameScanner
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteEngine
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteLibraryPolicy
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteQuickInstall
import com.harvey.pcruntimeparaandroid.data.telemetry.TelemetryController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

enum class LibraryFilter(val label: String) {
    ALL("Todos"),
    FAVORITES("Favoritos"),
    BIT64("64 bits"),
    BIT32("32 bits"),
}

data class SoftwareFallbackPrompt(
    val gameName: String,
    val hardwareReason: String,
)

data class LibraryUiState(
    val games: List<GameEntity> = emptyList(),
    val query: String = "",
    val filter: LibraryFilter = LibraryFilter.ALL,
    val favoritesFirst: Boolean = false,
    val isScanning: Boolean = false,
    /** gameId -> nombre del perfil activo. */
    val activeProfiles: Map<String, String> = emptyMap(),
    /** Todos los perfiles (para resolver el activo al lanzar). */
    val profiles: List<GameProfileEntity> = emptyList(),
    /** Juego abierto en la ventana de ejecución/log. */
    val runTarget: GameEntity? = null,
    /** Nombre de una sesión sin juego (Wine de prueba). */
    val runLabel: String? = null,
    val runBusy: Boolean = false,
    val runLog: List<String> = emptyList(),
    val runMessage: String? = null,
    /** Awaiting user approval before falling back to software OpenGL. */
    val softwareFallbackPrompt: SoftwareFallbackPrompt? = null,
    /** Servidor X embebido operativo para esta sesión. */
    val displayConfig: DisplayConfig? = null,
    /** Controles virtuales (overlay) del perfil activo. */
    val controlLayout: ControlLayout? = null,
    /** Presentación acelerada GLES obligatoria en sesiones de juego. */
    val glesRenderer: Boolean = true,
    /** Estilo visual de los controles virtuales en sesión. */
    val controlsStyle: com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle =
        com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON,
    /** Proporción del área de juego con el estilo «Bandas» (4:3 o 16:9). */
    val bandsAspect: BandsAspect = BandsAspect.RATIO_4_3,
    /** Multiplicador de sensibilidad de cámara (táctil + joystick derecho). */
    val cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar los controles en pantalla. */
    val vibration: Boolean = true,
    /** Framebuffer publicado por Xvfb (ruta host) mientras hay display. */
    val framebufferPath: String? = null,
    /** Sesión minimizada: el juego corre en segundo plano. */
    val sessionHidden: Boolean = false,
    /** Juego cuyo editor de controles está abierto. */
    val controlsGame: GameEntity? = null,
) {
    val filtered: List<GameEntity>
        get() {
            val base = when (filter) {
                LibraryFilter.ALL -> games
                LibraryFilter.FAVORITES -> games.filter { it.isFavorite }
                LibraryFilter.BIT64 -> games.filter { it.is64Bit }
                LibraryFilter.BIT32 -> games.filter { !it.is64Bit }
            }
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) base else base.filter { it.name.lowercase().contains(q) }
            return if (favoritesFirst) filtered.sortedByDescending { it.isFavorite } else filtered
        }
}

class LibraryViewModel(
    private val appContext: Context,
    private val gameRepository: GameRepository,
    private val settingsRepository: SettingsRepository,
    private val gameScanner: GameScanner,
    private val engineRepository: EngineRepository,
    private val wineManager: WineManager,
    private val xServerManager: XServerManager,
    private val telemetry: TelemetryController,
) : ViewModel() {

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()
    private var gameLaunchJob: Job? = null
    private var verifyingSteamLaunch = false
    private var pendingSoftwareFallbackDecision: CompletableDeferred<Boolean>? = null

    /** Versiones de motores instaladas, para fijarlas en los perfiles. */
    val installedEngines: StateFlow<List<EngineVersionEntity>> =
        engineRepository.observeInstalled()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            combine(
                gameRepository.observeAllGames(),
                settingsRepository.settings,
                gameRepository.observeAllProfiles(),
            ) { games, settings, profiles ->
                val activeProfiles = games.mapNotNull { game ->
                    val profileId = game.activeProfileId ?: return@mapNotNull null
                    profiles.firstOrNull { it.id == profileId }
                        ?.let { game.id to it.name }
                }.toMap()
                // Se parte del estado actual y solo se sustituyen los campos
                // derivados: antes se creaba un LibraryUiState nuevo y se
                // perdían estilo de controles, sensibilidad, GLES, etc. en cada
                // emisión de la base de datos.
                _state.value.copy(
                    games = games,
                    profiles = profiles,
                    activeProfiles = activeProfiles,
                    favoritesFirst = settings.favoritesFirst,
                    glesRenderer = true, // No reactivar Canvas desde ajustes antiguos.
                    controlsStyle = settings.controlsStyle,
                    bandsAspect = settings.bandsAspect,
                    cameraSensitivity = settings.cameraSensitivity,
                    vibration = settings.vibrationEnabled,
                )
            }.collect { _state.value = it }
        }
        // Escaneo automático al abrir la app (el ajuste existía pero no se usaba).
        viewModelScope.launch {
            val settings = runCatching { settingsRepository.settings.first() }.getOrNull() ?: return@launch
            if (settings.autoScanOnStart) scan()
        }
    }

    fun setQuery(query: String) = _state.update { it.copy(query = query) }

    fun setFilter(filter: LibraryFilter) = _state.update { it.copy(filter = filter) }

    fun toggleFavorite(gameId: String) {
        viewModelScope.launch {
            val target = _state.value.games.firstOrNull { it.id == gameId } ?: return@launch
            gameRepository.setFavorite(gameId, !target.isFavorite)
        }
    }

    // ------------------------------------------------------------------
    //  Ejecutable principal y compatibilidad online
    // ------------------------------------------------------------------

    /** Ejecutables disponibles en la carpeta del juego. */
    suspend fun executableOptions(game: GameEntity): List<com.harvey.pcruntimeparaandroid.data.db.GameExecutable> =
        gameScanner.executablesFor(game)

    /** Cambia el .exe principal y extrae su icono/arquitectura. */
    fun setGameExecutable(
        game: GameEntity,
        option: com.harvey.pcruntimeparaandroid.data.db.GameExecutable,
    ) {
        viewModelScope.launch {
            gameScanner.applyExecutable(game, option)?.let { updated ->
                gameRepository.setExecutable(updated)
            }
        }
    }

    /** Guarda el estado online y la nota de red del juego. */
    fun setGameNetworkInfo(
        gameId: String,
        status: com.harvey.pcruntimeparaandroid.data.db.OnlineStatus,
        notes: String?,
    ) {
        viewModelScope.launch {
            gameRepository.setNetworkInfo(gameId, status, notes?.takeIf { it.isNotBlank() })
        }
    }

    fun deleteGame(gameId: String) {
        viewModelScope.launch {
            gameRepository.getGame(gameId)?.let { gameRepository.deleteGame(it) }
        }
    }

    fun scan() {
        if (_state.value.isScanning) return
        viewModelScope.launch {
            _state.update { it.copy(isScanning = true) }
            val roots = settingsRepository.settings.first().gameRoots
            val result = gameScanner.scanAll(roots)
            gameRepository.upsertGames(result.games)
            gameRepository.pruneStaleInternalGames(result.games)
            _state.update { it.copy(isScanning = false) }
        }
    }

    /**
     * User-initiated promotion of a freshly revalidated Steam Lite installation
     * into the existing Room library. No second Wine engine or file copy.
     */
    suspend fun registerSteamVerifiedGame(appId: Long, title: String): String =
        withContext(Dispatchers.IO) {
            val before = SteamLiteEngine.installationSnapshot()
            if (!SteamLiteLibraryPolicy.isFresh(appId, before)) {
                return@withContext "La instalación Steam Lite requiere verificación actual."
            }
            val entry = runCatching {
                gameScanner.verifiedSteamLiteGame(appId, title, before)
            }.getOrNull() ?: return@withContext "No se identificó un ejecutable Windows verificado y seguro."
            val after = SteamLiteEngine.installationSnapshot()
            if (!SteamLiteLibraryPolicy.isFresh(appId, after) ||
                after.executables != before.executables ||
                after.bytesTotal != before.bytesTotal
            ) {
                return@withContext "Cambió la validación. Vuelve a verificar la instalación."
            }
            // Protect an existing row with the same synthetic AppID as well
            // as Room's unique URI index. Never hijack unrelated game entries.
            val sameId = gameRepository.getGame(entry.id)
            if (sameId != null && sameId.location != "Steam Lite") {
                return@withContext "El identificador ya pertenece a otro juego. " +
                    "No se modificó su entrada."
            }
            // Room has a unique URI index. Never REPLACE another game's row:
            // that would cascade-delete its profiles and control layouts.
            val conflict = gameRepository.allGamesOnce().firstOrNull {
                it.uri == entry.uri && it.id != entry.id
            }
            if (conflict != null) {
                return@withContext "Esta ruta ya pertenece a ${conflict.displayName}. " +
                    "No se modificó su entrada ni sus perfiles."
            }
            gameRepository.upsertGames(listOf(entry))
            "Juego registrado en la biblioteca: ${entry.name}. No se ha ejecutado."
        }

    // ------------------------------------------------------------------
    //  Perfiles de ejecución
    // ------------------------------------------------------------------

    fun observeProfiles(gameId: String): Flow<List<GameProfileEntity>> =
        gameRepository.observeProfilesForGame(gameId)

    fun saveProfile(
        gameId: String,
        existing: GameProfileEntity?,
        name: String,
        resolutionWidth: Int,
        resolutionHeight: Int,
        fpsLimit: Int,
        virtualRamGb: Int,
        renderer: String,
        wineVersion: String?,
        box64Version: String?,
        dxvkVersion: String?,
        vkd3dVersion: String?,
        envVarsJson: String,
        box64Cache: Boolean,
        box64LogLevel: Int,
        box64EnvJson: String,
    ) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val profile = existing?.copy(
                name = name,
                resolutionWidth = resolutionWidth,
                resolutionHeight = resolutionHeight,
                fpsLimit = fpsLimit,
                virtualRamGb = virtualRamGb,
                renderer = renderer,
                wineVersion = wineVersion,
                box64Version = box64Version,
                dxvkVersion = dxvkVersion,
                vkd3dVersion = vkd3dVersion,
                envVarsJson = envVarsJson,
                box64Cache = box64Cache,
                box64LogLevel = box64LogLevel,
                box64EnvJson = box64EnvJson,
            ) ?: GameProfileEntity(
                gameId = gameId,
                name = name,
                resolutionWidth = resolutionWidth,
                resolutionHeight = resolutionHeight,
                fpsLimit = fpsLimit,
                virtualRamGb = virtualRamGb,
                renderer = renderer,
                wineVersion = wineVersion,
                box64Version = box64Version,
                dxvkVersion = dxvkVersion,
                vkd3dVersion = vkd3dVersion,
                envVarsJson = envVarsJson,
                box64Cache = box64Cache,
                box64LogLevel = box64LogLevel,
                box64EnvJson = box64EnvJson,
                createdAt = now,
            )
            val id = gameRepository.upsertProfile(profile)
            if (existing == null) gameRepository.activateFirstProfile(gameId, id)
        }
    }

    fun duplicateProfile(profile: GameProfileEntity) {
        viewModelScope.launch {
            val existing = gameRepository.profilesForGame(profile.gameId).map { it.name }.toSet()
            val base = "${profile.name} (copia)"
            var candidate = base
            var counter = 2
            while (candidate in existing) {
                candidate = "${profile.name} (copia $counter)"
                counter++
            }
            val now = System.currentTimeMillis()
            gameRepository.upsertProfile(
                profile.copy(
                    id = 0L,
                    name = candidate,
                    createdAt = now,
                )
            )
        }
    }

    fun setActiveProfile(gameId: String, profileId: Long) {
        viewModelScope.launch { gameRepository.setActiveProfile(gameId, profileId) }
    }

    fun deleteProfile(profile: GameProfileEntity) {
        viewModelScope.launch {
            gameRepository.deleteProfile(profile)
            val game = gameRepository.getGame(profile.gameId) ?: return@launch
            if (game.activeProfileId == profile.id) {
                val remaining = gameRepository.profilesForGame(profile.gameId)
                gameRepository.setActiveProfile(profile.gameId, remaining.firstOrNull()?.id)
            }
        }
    }

    // ------------------------------------------------------------------
    // Ejecución con Box64 (Fase 6)
    // ------------------------------------------------------------------

    fun activeProfileFor(game: GameEntity): GameProfileEntity? =
        _state.value.profiles.firstOrNull { it.id == game.activeProfileId }

    /** Lanza un juego con su perfil activo bajo `box64 wine64`. */
    /**
     * Arranca **solo Wine** (escritorio vacío, sin juego) para depurar el
     * ratón/teclado y los controles virtuales.
     */
    fun launchWineTest() {
        if (_state.value.runBusy) return
        viewModelScope.launch {
            val launchSettings = runCatching { settingsRepository.settings.first() }.getOrNull()
            val gles = true // El renderizador Canvas por CPU no es una opción de juego.
            val style = launchSettings?.controlsStyle
                ?: com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON
            val camSens = launchSettings?.cameraSensitivity
                ?: com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY
            val haptics = launchSettings?.vibrationEnabled ?: true
            val bandsAspect = launchSettings?.bandsAspect ?: BandsAspect.RATIO_4_3
            _state.update {
                it.copy(
                    runTarget = null,
                    runLabel = "Wine (escritorio de prueba)",
                    runBusy = true,
                    runLog = emptyList(),
                    runMessage = null,
                    displayConfig = null,
                    controlLayout = when {
                        style.isFramed -> DefaultFramedLayout
                        style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS -> DefaultBandsLayout
                        style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON -> DefaultNeonLayout
                        else -> DefaultControlLayout
                    },
                    glesRenderer = gles,
                    controlsStyle = style,
                    bandsAspect = bandsAspect,
                    cameraSensitivity = camSens,
                    vibration = haptics,
                    framebufferPath = null,
                    sessionHidden = false,
                )
            }
            val displayConfig = xServerManager.autoDisplayConfig(
                when {
                    style.isFramed -> 16f / 9f
                    style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS -> bandsAspect.value
                    else -> null
                },
            )
            val ready = withContext(Dispatchers.IO) { xServerManager.start(displayConfig) }
            if (ready) {
                val fb = xServerManager.framebufferFile(displayConfig).absolutePath
                _state.update { it.copy(displayConfig = displayConfig, framebufferPath = fb) }
            }
            try {
                val code = wineManager.runWineDesktop(displayConfig) { line ->
                    _state.update { s -> s.copy(runLog = (s.runLog + line).takeLast(300)) }
                }
                _state.update { it.copy(runMessage = "Wine terminó (código $code)") }
            } catch (e: Exception) {
                _state.update { it.copy(runMessage = e.message ?: "Error") }
            } finally {
                _state.update { it.copy(runBusy = false, runLabel = null) }
            }
        }
    }

    /**
     * Cambia el estilo de controles **en plena partida**: se aplica al momento y
     * queda guardado para las siguientes.
     */
    fun setControlsStyle(style: com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle) {
        _state.update { it.copy(controlsStyle = style) }
        viewModelScope.launch { runCatching { settingsRepository.setControlsStyle(style) } }
    }

    /** Cambia la proporción del área de juego (se aplica al reiniciar la partida). */
    fun setBandsAspect(aspect: BandsAspect) {
        _state.update { it.copy(bandsAspect = aspect) }
        viewModelScope.launch { runCatching { settingsRepository.setBandsAspect(aspect) } }
    }

    /** Vibración al pulsar los controles, también desde la partida. */
    fun setVibration(enabled: Boolean) {
        _state.update { it.copy(vibration = enabled) }
        viewModelScope.launch { runCatching { settingsRepository.setVibration(enabled) } }
    }

    /**
     * Permite iniciar un .exe local de un proveedor externo (Steam) usando la
     * misma sesión X11/Wine que los juegos, sin insertarlo en la base Room.
     *
     * El instalador SteamSetup.exe es habitualmente de 32 bits, pero se fuerza
     * el backend Wine x64/Box64 WoW64 para NO cambiar el backend del prefijo
     * compartido ni recrear sus datos al pasar entre Steam y juegos.
     */
    fun launchExternalWindowsExecutable(
        executable: java.io.File,
        label: String,
        args: List<String> = emptyList(),
    ) {
        if (!executable.isFile || _state.value.runBusy) return
        val entry = GameEntity(
            id = "external-steam-${executable.name.lowercase()}",
            name = label,
            fileName = executable.name,
            folderPath = executable.parentFile?.name ?: "",
            location = "Steam",
            uri = executable.toURI().toString(),
            isContentUri = false,
            sizeBytes = executable.length(),
            lastModified = executable.lastModified(),
            iconPath = null,
            is64Bit = true,
            addedAt = System.currentTimeMillis(),
        )
        launchGame(entry, args)
    }

    fun launchGame(game: GameEntity, launchArgs: List<String> = emptyList(), testPanvk: Boolean = false) {
        startGame(game, launchArgs, testPanvk)
    }

    fun answerSoftwareFallback(accept: Boolean) {
        pendingSoftwareFallbackDecision?.complete(accept)
    }

    private suspend fun requestSoftwareFallback(game: GameEntity, reason: String): Boolean {
        val decision = CompletableDeferred<Boolean>()
        pendingSoftwareFallbackDecision = decision
        _state.update {
            it.copy(softwareFallbackPrompt = SoftwareFallbackPrompt(game.displayName, reason))
        }
        return try {
            decision.await()
        } finally {
            if (pendingSoftwareFallbackDecision === decision) pendingSoftwareFallbackDecision = null
            _state.update { it.copy(softwareFallbackPrompt = null) }
        }
    }

    internal fun launchQaDoom64(game: GameEntity, openTurnipAsset: (String) -> InputStream): Job =
        checkNotNull(startGame(game, emptyList(), false, openTurnipAsset))

    private fun startGame(
        game: GameEntity,
        launchArgs: List<String>,
        testPanvk: Boolean,
        openTurnipAsset: ((String) -> InputStream)? = null,
    ): Job? {
        if (_state.value.runBusy || gameLaunchJob?.isActive == true) return null
        gameLaunchJob = viewModelScope.launch {
            if (game.location == "Steam Lite" && game.id.startsWith("steam-lite-")) {
                val appId = game.id.removePrefix("steam-lite-").toLongOrNull()
                val uri = android.net.Uri.parse(game.uri)
                val source = uri.path?.takeIf { uri.scheme == "file" && it.isNotBlank() }?.let { java.io.File(it) }
                verifyingSteamLaunch = true
                _state.update {
                    it.copy(runTarget = game, runLog = emptyList(), runBusy = true,
                        runMessage = "Comprobando instalación de Steam Lite…",
                        displayConfig = null, framebufferPath = null, sessionHidden = false)
                }
                try {
                    if (appId == null || source == null) error("La entrada de Steam Lite no es válida.")
                    SteamLiteQuickInstall.verifyForLaunch(appContext, appId, source) { message ->
                        _state.update { it.copy(runMessage = message) }
                    }
                    android.util.Log.i("SteamLiteLaunch", "Instalación verificada para iniciar AppID $appId")
                } catch (cancelled: CancellationException) {
                    _state.update { it.copy(runTarget = null, runBusy = false, runMessage = null) }
                    throw cancelled
                } catch (failure: Exception) {
                    _state.update {
                        it.copy(
                            runBusy = false,
                            runMessage = "Steam Lite: ${failure.message ?: "no se pudo verificar la instalación"}",
                        )
                    }
                    return@launch
                } finally {
                    verifyingSteamLaunch = false
                }
            }
            // Layout de controles: el del perfil activo o el de por defecto del estilo.
            val launchSettings = runCatching { settingsRepository.settings.first() }.getOrNull()
            val gles = true // El renderizador Canvas por CPU no es una opción de juego.
            val style = launchSettings?.controlsStyle
                ?: com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON
            val storedLayout = runCatching {
                val profiles = gameRepository.controlProfilesForGame(game.id)
                val active = profiles.firstOrNull { it.id == game.activeControlProfileId }
                    ?: profiles.firstOrNull()
                active?.layoutJson?.let { ControlCodec.decode(it) }
                    ?.takeIf { it.controls.isNotEmpty() && it.version >= 3 }
            }.getOrNull()
            // Un layout con zonas pertenece al estilo «Bandas»; si no declara zonas,
            // se usa el preset de bandas para que los controles caigan en ellas.
            val hasZones = storedLayout?.controls?.any { it.zone != ControlZone.SCREEN } == true
            val isBands = style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS
            val isNeon = style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON
            val controlLayout = when {
                style.isFramed && !hasZones -> DefaultFramedLayout
                isBands && !hasZones -> DefaultBandsLayout
                storedLayout != null -> storedLayout
                isBands -> DefaultBandsLayout
                isNeon -> DefaultNeonLayout
                else -> DefaultControlLayout
            }
            val bandsAspect = launchSettings?.bandsAspect ?: BandsAspect.RATIO_4_3
            val camSens = launchSettings?.cameraSensitivity
                ?: com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY
            val haptics = launchSettings?.vibrationEnabled ?: true
            _state.update {
                it.copy(
                    runTarget = game,
                    runBusy = true,
                    runLog = emptyList(),
                    runMessage = null,
                    displayConfig = null,
                    controlLayout = controlLayout,
                    glesRenderer = gles,
                    controlsStyle = style,
                    cameraSensitivity = camSens,
                    vibration = haptics,
                    framebufferPath = null,
                    sessionHidden = false,
                )
            }
            val profile = activeProfileFor(game)
            val prefix = prefixNameFor(game, profile)

            // Resolución: la del perfil (720p…4K/custom) o, si no se fijó, la
            // pantalla real del dispositivo (adaptativo a cada móvil).
            val displayConfig = if (testPanvk || openTurnipAsset != null) {
                DisplayConfig(width = 960, height = 540)
            } else if ((profile?.resolutionWidth ?: 0) > 0 && (profile?.resolutionHeight ?: 0) > 0) {
                DisplayConfig(width = profile!!.resolutionWidth, height = profile.resolutionHeight)
            } else if (wineManager.prefersDefaultPanvk(game.is64Bit, profile?.renderer)) {
                DisplayConfig(width = 960, height = 540)
            } else {
                xServerManager.autoDisplayConfig(
                    when {
                        style.isFramed -> 16f / 9f
                        style == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS -> bandsAspect.value
                        else -> null
                    },
                )
            }
            val displayReady = withContext(Dispatchers.IO) { xServerManager.start(displayConfig) }
            if (displayReady) {
                val framebuffer = xServerManager.framebufferFile(displayConfig).absolutePath
                _state.update {
                    it.copy(displayConfig = displayConfig, framebufferPath = framebuffer)
                }
            } else {
                val reason = (xServerManager.state.value as? XServerState.Failed)?.message
                    ?: "No se pudo iniciar el servidor gráfico"
                _state.update { s -> s.copy(runLog = s.runLog + "[display] $reason") }
            }
            // Fase 15 — telemetría de sesión (solo si el usuario la acepta).
            val renderer = profile?.renderer
            val started = openTurnipAsset == null && telemetry.beginSession(
                gameLabel = game.displayName,
                renderer = renderer,
                engineVersions = withContext(Dispatchers.IO) { engineSummary() },
            )
            var exitCode: Int? = null
            var launchError: String? = null
            var launchDeclined = false
            var lastFps = 0.0
            try {
                if (openTurnipAsset != null) check(displayReady) { "No se pudo iniciar Xvfb para DOOM 64." }
                val exe = gameScanner.exeForLaunch(game)
                // Muestreador de RAM en paralelo mientras corre el juego.
                val sampler = launch {
                    while (isActive) {
                        telemetry.sampleMemory()
                        if (lastFps > 0.0) telemetry.recordFps(lastFps)
                        lastFps = 0.0
                        delay(10_000)
                    }
                }
                try {
                    val onLog: (String) -> Unit = { line ->
                        if (openTurnipAsset != null || line.startsWith("[PANVK") || ((testPanvk ||
                                wineManager.prefersDefaultPanvk(game.is64Bit, profile?.renderer)) &&
                                (line.startsWith("[GPU") || line.startsWith("info:") || line.startsWith("err:")))
                        ) android.util.Log.i("AndroidPC-GPU", line.take(500))
                        _state.update { s -> s.copy(runLog = (s.runLog + line).takeLast(300)) }
                        runCatching {
                            // FPS de DXVK/VKD3D ("123.45 fps") y errores `err:` de Wine.
                            FPS_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                                ?.let { lastFps = it }
                        }
                        if (line.contains("err:", ignoreCase = true) && line.isNotBlank()) {
                            telemetry.recordError(line)
                        }
                    }
                    exitCode = if (openTurnipAsset != null) {
                        wineManager.launchQaDoom64(exe, displayConfig, openTurnipAsset, onLog)
                    } else {
                        wineManager.launchGame(
                            prefixName = prefix, exeHost = exe, is64Bit = game.is64Bit,
                            args = launchArgs, profile = profile, displayConfig = displayConfig,
                            testPanvk = testPanvk, onLog = onLog,
                            confirmSoftwareFallback = { reason -> requestSoftwareFallback(game, reason) },
                        )
                    }
                } finally {
                    sampler.cancel()
                }
                _state.update { it.copy(runBusy = false, runMessage = "Proceso terminado (código $exitCode)") }
            } catch (e: SoftwareRendererDeclinedException) {
                launchDeclined = true
                _state.update {
                    it.copy(runTarget = null, runBusy = false, runMessage = null)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (testPanvk) android.util.Log.w("AndroidPC-GPU", "[PANVK-QA] ${e.message}")
                launchError = e.message
                _state.update { it.copy(runBusy = false, runMessage = "Error: ${e.message}") }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { xServerManager.stop() }
                _state.update {
                    it.copy(runBusy = false, displayConfig = null, framebufferPath = null, sessionHidden = false)
                }
            }
            if (started) {
                if (!launchDeclined) launchError?.let { telemetry.recordError("launch", it) }
                telemetry.endSession(
                    ok = !launchDeclined && launchError == null && (exitCode == null || exitCode == 0),
                    exitCode = exitCode,
                )
            }
        }
        return gameLaunchJob
    }

    /**
     * Log completo de la sesión actual (todas las líneas, incluidas las
     * últimas). Se usa para el portapapeles; sin filtrar para no perder nada.
     */
    suspend fun runErrorLog(): List<String> {
        val snapshot = _state.value
        val fallback = snapshot.runLog.takeLast(RuntimeLog.MAX_TAIL_LINES)
        val game = snapshot.runTarget ?: return fallback
        val prefix = prefixNameFor(game, activeProfileFor(game))
        val persisted = wineManager.logFrom(prefix, maxLines = RuntimeLog.MAX_TAIL_LINES)
        return persisted.ifEmpty { fallback }
    }

    /** Resumen "wine 11.0 | box64 0.4.0 | dxvk 3.0.2" para la telemetría (anónimo). */
    private suspend fun engineSummary(): String {
        val installed = engineRepository.observeInstalled().first()
        return installed
            .filter { it.isActive }
            .sortedBy { it.kind }
            .joinToString(" | ") { "${it.kind} ${it.version}" }
    }

    /** Abre el log persistente del juego sin lanzarlo de nuevo. */
    fun openLog(game: GameEntity) {
        viewModelScope.launch {
            _state.update { it.copy(runTarget = game, runLog = emptyList(), runMessage = null) }
            val prefix = prefixNameFor(game, activeProfileFor(game))
            try {
                val lines = wineManager.logFrom(prefix, 300)
                if (_state.value.runTarget?.id == game.id) {
                    _state.update { it.copy(runLog = lines) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (_state.value.runTarget?.id == game.id) {
                    _state.update { it.copy(runMessage = "No se pudieron leer los registros: ${error.message}") }
                }
            }
        }
    }

    /** Minimiza la sesión en curso (el juego sigue corriendo en segundo plano). */
    fun minimizeSession() {
        if (_state.value.runBusy) _state.update { it.copy(sessionHidden = true) }
    }

    /** Vuelve a la sesión minimizada. */
    fun restoreSession() {
        _state.update { it.copy(sessionHidden = false) }
    }

    /** Cierra la sesión. Si hay un juego en marcha, lo **mata** (no solo minimiza). */
    fun closeRun() {
        if (_state.value.runBusy) {
            killRun()
            return
        }
        _state.update { it.copy(runTarget = null, runLog = emptyList(), runMessage = null) }
    }

    /**
     * Termina el juego en marcha sin cerrar la app: mata los procesos de Wine/
     * Box64/Xvfb. El proceso lanzado por [WineManager.launchGame] termina solo y
     * su bloque `finally` restaura el estado y detiene el servidor X.
     */
    fun killRun() {
        if (!_state.value.runBusy) return
        if (verifyingSteamLaunch) {
            gameLaunchJob?.cancel()
            return
        }
        _state.update { it.copy(runMessage = "Deteniendo el juego…") }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { wineManager.killRuntimeLeftovers() }
        }
    }

    // ------------------------------------------------------------------
    // Editor de controles (Fase 8)
    // ------------------------------------------------------------------

    fun openControls(game: GameEntity) {
        _state.update { it.copy(controlsGame = game, runTarget = null) }
    }

    fun closeControls() {
        _state.update { it.copy(controlsGame = null) }
    }

    fun observeControlProfiles(gameId: String): Flow<List<ControlProfileEntity>> =
        gameRepository.observeControlProfiles(gameId)

    /** Crea un perfil de controles y lo activa. */
    fun createControlProfile(
        gameId: String,
        name: String,
        layoutJson: String,
        onCreated: ((Long) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val id = gameRepository.upsertControlProfile(
                ControlProfileEntity(
                    gameId = gameId,
                    name = name,
                    layoutJson = layoutJson,
                    createdAt = now,
                    updatedAt = now,
                )
            )
            gameRepository.setActiveControlProfile(gameId, id)
            onCreated?.invoke(id)
        }
    }

    /** Actualiza el layout del perfil de controles existente. */
    fun updateControlProfile(gameId: String, profileId: Long, layoutJson: String) {
        viewModelScope.launch {
            val existing = gameRepository.getControlProfile(profileId) ?: return@launch
            gameRepository.upsertControlProfile(
                existing.copy(layoutJson = layoutJson, updatedAt = System.currentTimeMillis())
            )
        }
    }

    fun deleteControlProfile(profile: ControlProfileEntity) {
        viewModelScope.launch {
            gameRepository.deleteControlProfile(profile)
            val game = gameRepository.getGame(profile.gameId) ?: return@launch
            if (game.activeControlProfileId == profile.id) {
                val fallback = gameRepository.controlProfilesForGame(profile.gameId)
                    .firstOrNull { it.id != profile.id }?.id
                gameRepository.setActiveControlProfile(profile.gameId, fallback)
            }
        }
    }

    fun setActiveControlProfile(gameId: String, profileId: Long?) {
        viewModelScope.launch { gameRepository.setActiveControlProfile(gameId, profileId) }
    }

    /** Nombre de prefix estable por juego: sanitiza el fichero y añade el perfil. */
    fun prefixNameFor(game: GameEntity, profile: GameProfileEntity?): String {
        val base = game.fileName.substringBeforeLast('.')
            .let { if (it.isBlank()) game.id else it }
        val suffix = profile?.id?.let { "-p$it" } ?: "-default"
        return (base + suffix)
            .lowercase()
            .replace(Regex("[^a-z0-9_.-]"), "-")
            .trim('-')
    }

    companion object {
        private val FPS_REGEX = Regex("""(\d+(?:\.\d+)?)\s+fps""", RegexOption.IGNORE_CASE)

        val RELEVANT = Regex(
            "ENOENT|No such file|not found|could not|dlopen|segfault|failed|fatal|execve|status [0-9]+|Cannot load|Unable to|Error:",
            RegexOption.IGNORE_CASE,
        )

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                LibraryViewModel(
                    appContext = app.applicationContext,
                    gameRepository = app.container.gameRepository,
                    settingsRepository = app.container.settingsRepository,
                    gameScanner = app.container.gameScanner,
                    engineRepository = app.container.engineRepository,
                    wineManager = app.container.wineManager,
                    xServerManager = app.container.xServerManager,
                    telemetry = app.container.telemetryController,
                )
            }
        }
    }
}

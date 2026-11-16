package com.harvey.pcruntimeparaandroid.data.repo

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.harvey.pcruntimeparaandroid.data.telemetry.TelemetryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Context.dataStore by preferencesDataStore(name = "launcher_settings")

/** Sensibilidad de cámara por defecto (táctil y joystick derecho). */
const val DEFAULT_CAMERA_SENSITIVITY = 0.4f
const val MIN_CAMERA_SENSITIVITY = 0.1f
const val MAX_CAMERA_SENSITIVITY = 2f

enum class ThemeMode(val label: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun from(value: String): ThemeMode = entries.firstOrNull { it.label == value } ?: SYSTEM
    }
}

/** Estilo visual del overlay de controles virtuales (a gusto del usuario). */
enum class ControlsStyle(
    val label: String,
    /** Etiqueta corta para los chips de selección. */
    val shortLabel: String = label,
) {
    /** Estilo original: círculos translúcidos mínimos. */
    CLASSIC("Clásico"),
    /** Estilo mate carbón del mando de referencia (ABXY, pozos y cruceta). */
    CARBON("Carbón mate"),
    /**
     * Negro lacado con bisel metálico, cruceta de acero y anillo neón
     * violeta→rosa al pulsar (estilo de mando de consola moderna).
     */
    NEON("Neón brillante", "Neón"),
    /**
     * Diseño «juego al centro»: el framebuffer pasa a 4:3 o 16:9 (menos píxeles
     * que renderizar) y los controles viven en las bandas laterales, sin tapar el
     * juego: joystick + WASD a la izquierda, clics + touchpad a la derecha.
     */
    BANDS("Bandas (juego al centro)", "Bandas"),
    /** Marco negro y controles separados de la imagen en modo paisaje. */
    CONSOLE("Consola (pantalla central)", "Consola"),
    ARCADE("Arcade (pantalla compacta)", "Arcade"),
    CINEMA("Cine (pantalla ampliada)", "Cine");

    /** Tres tamaños de viewport; `null` conserva los estilos de siempre. */
    val framedHeightFraction: Float?
        get() = when (this) {
            CONSOLE -> 0.72f
            ARCADE -> 0.62f
            CINEMA -> 0.78f
            else -> null
        }

    val isFramed: Boolean get() = framedHeightFraction != null

    companion object {
        fun from(value: String): ControlsStyle = entries.firstOrNull { it.name == value } ?: NEON
    }
}

/** Proporción del área de juego con el estilo «Bandas» (juego al centro). */
enum class BandsAspect(val label: String, val value: Float) {
    /** Bandas anchas y menos píxeles que renderizar. */
    RATIO_4_3("4:3", 4f / 3f),
    /** Bandas estrechas, para juegos panorámicos. */
    RATIO_16_9("16:9", 16f / 9f);

    companion object {
        fun from(value: String): BandsAspect = entries.firstOrNull { it.name == value } ?: RATIO_4_3
    }
}

data class LauncherSettings(
    val gameRoots: Set<String>,
    val themeMode: ThemeMode,
    val dynamicColor: Boolean,
    val favoritesFirst: Boolean,
    val autoScanOnStart: Boolean,
    val preloadOnStart: Boolean,
    val telemetryEnabled: Boolean,
    /** Renderer de presentación: false = software (actual), true = GLES experimental. */
    val glesRenderer: Boolean = false,
    /** Estilo visual de los controles virtuales en sesión. */
    val controlsStyle: ControlsStyle = ControlsStyle.NEON,
    /** Proporción del área de juego con el estilo «Bandas». */
    val bandsAspect: BandsAspect = BandsAspect.RATIO_4_3,
    /** Multiplicador de sensibilidad de cámara (táctil y joystick derecho). */
    val cameraSensitivity: Float = DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar los controles en pantalla. */
    val vibrationEnabled: Boolean = true,
    /** Huella del hardware para la que se pidió la recomendación de motores (IA). */
    val engineAdviceFingerprint: String? = null,
    /** Recomendación de motores cacheada (JSON) para esa huella. Una sola llamada por dispositivo. */
    val engineAdviceJson: String? = null,
)

class SettingsRepository(private val context: Context) {

    private val dataStore get() = context.dataStore

    private val gameRootsKey: Preferences.Key<Set<String>> = stringSetPreferencesKey("game_roots")
    private val themeModeKey: Preferences.Key<String> = stringPreferencesKey("theme_mode")
    private val dynamicColorKey: Preferences.Key<Boolean> = booleanPreferencesKey("dynamic_color")
    private val favoritesFirstKey: Preferences.Key<Boolean> = booleanPreferencesKey("favorites_first")
    private val autoScanKey: Preferences.Key<Boolean> = booleanPreferencesKey("auto_scan_on_start")
    private val preloadKey: Preferences.Key<Boolean> = booleanPreferencesKey("preload_on_start")
    private val telemetryKey: Preferences.Key<Boolean> = booleanPreferencesKey("telemetry_enabled")
    private val glesRendererKey: Preferences.Key<Boolean> = booleanPreferencesKey("gles_renderer")
    private val controlsStyleKey: Preferences.Key<String> = stringPreferencesKey("controls_style")
    private val bandsAspectKey: Preferences.Key<String> = stringPreferencesKey("bands_aspect")
    private val cameraSensitivityKey: Preferences.Key<Float> = floatPreferencesKey("camera_sensitivity")
    private val vibrationKey: Preferences.Key<Boolean> = booleanPreferencesKey("vibration_enabled")
    private val engineAdviceFingerprintKey: Preferences.Key<String> = stringPreferencesKey("engine_advice_fingerprint")
    private val engineAdviceJsonKey: Preferences.Key<String> = stringPreferencesKey("engine_advice_json")
    private val neonStyleMigrationKey: Preferences.Key<Boolean> = booleanPreferencesKey("neon_style_migrated")

    init {
        // Migración única al estilo «Neón»: solo afecta a quien seguía con el
        // antiguo valor por defecto (CARBON) o no tenía estilo guardado. Si el
        // usuario había elegido Clásico o Bandas se respeta su elección.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                dataStore.edit { prefs ->
                    if (prefs[neonStyleMigrationKey] != true) {
                        val current = prefs[controlsStyleKey]
                        if (current == null || current == ControlsStyle.CARBON.name) {
                            prefs[controlsStyleKey] = ControlsStyle.NEON.name
                        }
                        prefs[neonStyleMigrationKey] = true
                    }
                }
            }
        }
    }

    val settings: Flow<LauncherSettings> = dataStore.data.map { prefs ->
        LauncherSettings(
            gameRoots = prefs[gameRootsKey] ?: emptySet(),
            themeMode = ThemeMode.from(prefs[themeModeKey] ?: ThemeMode.SYSTEM.label),
            dynamicColor = prefs[dynamicColorKey] ?: true,
            favoritesFirst = prefs[favoritesFirstKey] ?: false,
            autoScanOnStart = prefs[autoScanKey] ?: true,
            preloadOnStart = prefs[preloadKey] ?: true,
            telemetryEnabled = prefs[telemetryKey] ?: false,
            glesRenderer = prefs[glesRendererKey] ?: false,
            controlsStyle = ControlsStyle.from(prefs[controlsStyleKey] ?: ControlsStyle.NEON.name),
            bandsAspect = BandsAspect.from(prefs[bandsAspectKey] ?: BandsAspect.RATIO_4_3.name),
            cameraSensitivity = prefs[cameraSensitivityKey] ?: DEFAULT_CAMERA_SENSITIVITY,
            vibrationEnabled = prefs[vibrationKey] ?: true,
            engineAdviceFingerprint = prefs[engineAdviceFingerprintKey],
            engineAdviceJson = prefs[engineAdviceJsonKey],
        )
    }

    suspend fun addGameRoot(uri: String) {
        dataStore.edit { prefs ->
            prefs[gameRootsKey] = (prefs[gameRootsKey] ?: emptySet()) + uri
        }
    }

    suspend fun removeGameRoot(uri: String) {
        dataStore.edit { prefs ->
            prefs[gameRootsKey] = (prefs[gameRootsKey] ?: emptySet()) - uri
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs -> prefs[themeModeKey] = mode.label }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[dynamicColorKey] = enabled }
    }

    suspend fun setVibration(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[vibrationKey] = enabled }
    }

    /** Recomendación de motores cacheada, solo si la huella del dispositivo coincide. */
    suspend fun engineAdviceFor(fingerprint: String): String? = settings.first().let { current ->
        current.engineAdviceJson?.takeIf { current.engineAdviceFingerprint == fingerprint }
    }

    suspend fun setEngineAdvice(fingerprint: String, json: String) {
        dataStore.edit { prefs ->
            prefs[engineAdviceFingerprintKey] = fingerprint
            prefs[engineAdviceJsonKey] = json
        }
    }

    suspend fun clearEngineAdvice() {
        dataStore.edit { prefs ->
            prefs.remove(engineAdviceFingerprintKey)
            prefs.remove(engineAdviceJsonKey)
        }
    }

    suspend fun setFavoritesFirst(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[favoritesFirstKey] = enabled }
    }

    suspend fun setAutoScan(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[autoScanKey] = enabled }
    }

    suspend fun setPreloadOnStart(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[preloadKey] = enabled }
    }

    /** Fase 15 — consentimiento de telemetría (desactivada por defecto). */
    suspend fun setTelemetryEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[telemetryKey] = enabled }
        if (!enabled) {
            // Privacy revocation discards only pending telemetry events.
            withContext(Dispatchers.IO) { TelemetryStore(context).clear() }
        }
    }

    /** Renderer GLES experimental (aislado; software por defecto). */
    suspend fun setGlesRenderer(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[glesRendererKey] = enabled }
    }

    /** Estilo visual de los controles virtuales (clásico por defecto). */
    suspend fun setControlsStyle(style: ControlsStyle) {
        dataStore.edit { prefs -> prefs[controlsStyleKey] = style.name }
    }

    suspend fun setBandsAspect(aspect: BandsAspect) {
        dataStore.edit { prefs -> prefs[bandsAspectKey] = aspect.name }
    }

    /** Sensibilidad de cámara (multiplicador acotado). */
    suspend fun setCameraSensitivity(value: Float) {
        dataStore.edit { prefs ->
            prefs[cameraSensitivityKey] = value.coerceIn(MIN_CAMERA_SENSITIVITY, MAX_CAMERA_SENSITIVITY)
        }
    }
}
package com.harvey.pcruntimeparaandroid.data.telemetry

import android.app.ActivityManager
import android.content.Context
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * Fase 15 — Telemetría opcional, temporalmente suspendida en 0.7.8.
 *
 * El flujo requiere consentimiento Y un backend habilitado y auditado.
 * En 0.7.8 la red está deshabilitada: no se mide, encola ni transmite.
 * Cuando vuelva a habilitarse con revisión de privacidad:
 *
 *  - Una sesión de juego ([beginSession]/[endSession]) agrega FPS (parseados
 *    del log de DXVK/VKD3D), consumo de RAM (ActivityManager + pico de % en
 *    uso durante la partida) y errores (`err:` de Wine), y construye un
 *    [GameSessionEvent] para la lista pública de compatibilidad.
 *  - Los errores técnicos fuera de sesión se registran con [ErrorEvent].
 *  - Los informes de compatibilidad de la Fase 11 se publican con [enqueueCompat].
 */
class TelemetryController(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
) {

    private val store = TelemetryStore(context)

    /** Estado de consentimiento reactivo (falso por defecto). */
    val consent: StateFlow<Boolean> = settingsRepository.settings
        .map { it.telemetryEnabled && TelemetrySink.UPLOAD_ENABLED }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** No read/parse legacy queued plaintext when transport is suspended. */
    val pendingCount: Int get() = if (TelemetrySink.UPLOAD_ENABLED) store.pendingCount else 0

    private val _pending = MutableStateFlow(pendingCount)
    private val pendingState = _pending.asStateFlow()

    init {
        // Retire legacy, potentially unsanitized events from prior releases.
        // This deletes only the telemetry queue, never user games or saves.
        if (!TelemetrySink.UPLOAD_ENABLED) {
            store.clear()
            _pending.value = 0
        }
    }

    /** Estado reactivo de eventos pendientes (para la UI de Ajustes). */
    fun pendingFlushCount(): StateFlow<Int> = pendingState

    // ------------------------------------------------------------------
    //  Sesión de juego
    // ------------------------------------------------------------------

    @Volatile
    private var session: SessionState? = null

    data class SessionState(
        val gameLabel: String,
        val gameHash: String,
        val renderer: String?,
        val engineVersions: String,
        val startTs: Long,
        val usedPct: MutableList<Double>,
        val fps: MutableList<Double>,
        val errors: MutableList<String>,
    )

    /** Abre una sesión si el consentimiento está activo. */
    fun beginSession(gameLabel: String, renderer: String?, engineVersions: String): Boolean {
        if (!consent.value) return false
        session = SessionState(
            gameLabel = gameLabel,
            gameHash = hash(gameLabel),
            renderer = renderer,
            engineVersions = engineVersions,
            startTs = System.currentTimeMillis(),
            usedPct = mutableListOf(),
            fps = mutableListOf(),
            errors = mutableListOf(),
        )
        sampleMemory()
        return true
    }

    /** Muestreo de RAM (device + guía del proceso) y agregación. */
    fun sampleMemory() {
        val s = session ?: return
        if (s.usedPct.size > 500) return
        memoryUsedPct()?.let { pct -> s.usedPct += pct.coerceIn(0.0, 1.0) * 100.0 }
    }

    /** Registra un valor de FPS parseado del log (opcional). */
    fun recordFps(fps: Double) {
        session?.fps?.let { if (it.size < 10_000) it += fps }
    }

    /** Captura líneas de error de Wine/Box64 (máx. 12 por sesión). */
    fun recordError(line: String) {
        val s = session ?: return
        if (s.errors.size < 12) s.errors += line.take(300)
    }

    /**
     * Cierra la sesión, construye el evento y lo encola/entaquilla.
     * Devuelve true si se ha aceptado y registrado.
     */
    fun endSession(ok: Boolean, exitCode: Int?): Boolean {
        val s = session ?: return false
        session = null
        if (!consent.value) return false

        val fpsAvg = s.fps.averageOrNull()
        val fpsMax = s.fps.maxOrNull()
        val pctAvg = s.usedPct.averageOrNull()
        val pctPeak = s.usedPct.maxOrNull()
        val event = GameSessionEvent(
            gameLabel = s.gameLabel,
            gameHash = s.gameHash,
            ok = ok,
            exitCode = exitCode,
            durationMs = System.currentTimeMillis() - s.startTs,
            fpsAvg = truncate(fpsAvg),
            fpsMax = truncate(fpsMax),
            ramUsedPctAvg = truncate(pctAvg),
            ramUsedPctPeak = truncate(pctPeak),
            engineVersions = s.engineVersions,
            renderer = s.renderer,
            errors = s.errors.toList(),
        )
        store.append(event)
        _pending.value = store.pendingCount
        flushAsync()
        return true
    }

    /** Registra un error técnico fuera de una sesión. */
    fun recordError(component: String, message: String) {
        if (!consent.value) return
        store.append(ErrorEvent(component, message))
        _pending.value = store.pendingCount
        flushAsync()
    }

    /** Publica un informe de compatibilidad (Fase 11) si hay consentimiento. */
    fun publishCompatReport(
        gameLabel: String,
        version: String,
        status: String,
        fps: String,
        solution: String,
    ) {
        if (!consent.value) return
        store.append(
            CompatEvent(
                gameLabel = gameLabel,
                gameHash = hash(gameLabel),
                version = version,
                status = status,
                fps = fps,
                solution = solution,
            )
        )
        _pending.value = store.pendingCount
        flushAsync()
    }

    // ------------------------------------------------------------------
    // Flush y utilidades
    // ------------------------------------------------------------------

    /** Reintenta enviar toda la cola; limpia si el servidor responde 2xx. */
    fun flush() {
        if (!consent.value || !TelemetrySink.UPLOAD_ENABLED) return
        scope.launch(Dispatchers.IO) {
            if (!consent.value || !TelemetrySink.UPLOAD_ENABLED) return@launch
            val queue = store.readAll()
            if (queue.isEmpty()) return@launch
            if (consent.value && TelemetrySink.UPLOAD_ENABLED && TelemetrySink.send(queue)) store.clear()
            _pending.value = store.pendingCount
        }
    }

    private fun flushAsync() {
        if (store.pendingCount >= 1) flush()
    }

    private fun memoryUsedPct(): Double? = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.totalMem <= 0L) return@runCatching null
        1.0 - info.availMem.toDouble() / info.totalMem.toDouble()
    }.getOrNull()

    private fun hash(label: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(label.lowercase().trim().toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun truncate(v: Double?): Double? = v?.let { Math.round(it * 10.0) / 10.0 }

    private fun List<Double>.averageOrNull(): Double? =
        if (isEmpty()) null else sum() / size

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
package com.harvey.pcruntimeparaandroid.data.telemetry

import org.json.JSONObject

/**
 * Contract for a future, separately approved telemetry backend.
 * Only numerical aggregate measurements and an allowlisted status are
 * serializable. Names of games, freeform diagnostics, paths, error text,
 * engine descriptors and unhashed/hashed user labels must NOT be uploaded.
 * The 0.7.8 transport is disabled regardless of consent.
 */
interface TelemetryEvent {
    fun toJson(): JSONObject
}

/** Sesión de un juego completada: el dato principal de la lista pública. */
data class GameSessionEvent(
    val gameLabel: String,
    val gameHash: String,
    val ok: Boolean,
    val exitCode: Int?,
    val durationMs: Long,
    val fpsAvg: Double?,
    val fpsMax: Double?,
    val ramUsedPctAvg: Double?,
    val ramUsedPctPeak: Double?,
    val engineVersions: String,
    val renderer: String?,
    val errors: List<String>,
    val ts: Long = System.currentTimeMillis(),
) : TelemetryEvent {
    override fun toJson(): JSONObject = JSONObject()
        .put("type", "game_session")
        .put("ok", ok)
        .put("exitCode", exitCode ?: JSONObject.NULL)
        .put("durationMs", durationMs)
        .put("fpsAvg", fpsAvg ?: JSONObject.NULL)
        .put("fpsMax", fpsMax ?: JSONObject.NULL)
        .put("ramUsedPctAvg", ramUsedPctAvg ?: JSONObject.NULL)
        .put("ramUsedPctPeak", ramUsedPctPeak ?: JSONObject.NULL)
        .put("ts", ts)
}

/** Informe de compatibilidad enviado a la lista pública (Fase 11 → 15). */
data class CompatEvent(
    val gameLabel: String,
    val gameHash: String,
    val version: String,
    val status: String,
    val fps: String,
    val solution: String,
    val ts: Long = System.currentTimeMillis(),
) : TelemetryEvent {
    override fun toJson(): JSONObject = JSONObject()
        .put("type", "compat_report")
        .put("status", status.takeIf { it in SAFE_STATUSES } ?: "unknown")
        .put("fps", fps.toIntOrNull()?.takeIf { it in 0..1000 } ?: JSONObject.NULL)
        .put("ts", ts)
}

/** Error técnico capturado fuera de una sesión (p. ej. fallo de arranque). */
data class ErrorEvent(
    val component: String,
    val message: String,
    val ts: Long = System.currentTimeMillis(),
) : TelemetryEvent {
    override fun toJson(): JSONObject = JSONObject()
        .put("type", "error")
        .put("ts", ts)
}
// Explicit allowlist: never forward arbitrary text supplied by a user or a game.
private val SAFE_STATUSES = setOf("WORKS", "PARTIAL", "BROKEN", "UNKNOWN", "SUPPORTED", "UNSUPPORTED")

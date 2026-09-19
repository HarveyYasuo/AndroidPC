package com.harvey.pcruntimeparaandroid.data.telemetry

import org.json.JSONArray
import org.json.JSONObject

/**
 * Fase 15 — Telemetría opcional. Eventos anónimos que se recopilan **solo**
 * si el usuario lo acepta en Ajustes, con el objetivo de construir la lista
 * pública de compatibilidad:
 *  - FPS del juego (DXVK/VKD3D, cuándo el log lo expone).
 *  - Consumo de RAM del dispositivo durante la partida.
 *  - Errores capturados de Wine/Box64 (líneas `err:`).
 *  - Compatibilidad (informes de la Fase 11 y resultados de sesión).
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
        .put("game", gameLabel)
        .put("gameHash", gameHash)
        .put("ok", ok)
        .put("exitCode", exitCode ?: JSONObject.NULL)
        .put("durationMs", durationMs)
        .put("fpsAvg", fpsAvg ?: JSONObject.NULL)
        .put("fpsMax", fpsMax ?: JSONObject.NULL)
        .put("ramUsedPctAvg", ramUsedPctAvg ?: JSONObject.NULL)
        .put("ramUsedPctPeak", ramUsedPctPeak ?: JSONObject.NULL)
        .put("engine", engineVersions)
        .put("renderer", renderer ?: "")
        .put("errors", JSONArray(errors))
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
        .put("game", gameLabel)
        .put("gameHash", gameHash)
        .put("version", version)
        .put("status", status)
        .put("fps", fps)
        .put("solution", solution)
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
        .put("component", component)
        .put("message", message.take(500))
        .put("ts", ts)
}
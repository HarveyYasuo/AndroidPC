package com.harvey.pcruntimeparaandroid.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Par variable de entorno (p. ej. DXVK_LOG_LEVEL=info) guardado dentro del perfil de juego. */
@Serializable
data class EnvVar(val name: String, val value: String)

object ProfileEnvVars {
    fun encode(list: List<EnvVar>): String = Json.encodeToString(list)

    fun decode(raw: String): List<EnvVar> =
        runCatching { Json.decodeFromString<List<EnvVar>>(raw) }.getOrDefault(emptyList())

    fun parse(text: String): List<EnvVar> {
        if (text.isBlank()) return emptyList()
        return text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) EnvVar(line.substring(0, idx).trim(), line.substring(idx + 1).trim()) else null
            }
    }
}
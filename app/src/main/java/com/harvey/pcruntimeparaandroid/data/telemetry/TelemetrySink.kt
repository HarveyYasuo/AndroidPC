package com.harvey.pcruntimeparaandroid.data.telemetry

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fase 15 — Transporte de telemetría. Envía los eventos acumulados al
 * endpoint público (lista de compatibilidad) en una petición JSON. Tolerante
 * a fallos: si no hay red el contenido permanece en la cola local.
 */
object TelemetrySink {

    suspend fun send(events: List<JSONObject>): Boolean = withContext(Dispatchers.IO) {
        if (events.isEmpty()) return@withContext false
        runCatching { postBlocking(events) }.getOrDefault(false)
    }

    private fun postBlocking(events: List<JSONObject>): Boolean {
        val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
        connection.apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "PCRuntimeParaAndroid/0.1")
        }
        return try {
            val payload = JSONObject().put("events", JSONArray(events)).toString()
            connection.outputStream.use { it.write(payload.toByteArray()) }
            val code = connection.responseCode
            code in 200..299
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Endpoint de ingesta de la lista pública de compatibilidad. En
     * producción apunta al servidor propio del launcher.
     */
    private const val ENDPOINT = "https://example.com/pc-runtime/telemetry"
}
package com.harvey.pcruntimeparaandroid.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente de IA (Fase 12): llama a cualquier endpoint OpenAI-compatible
 * (chat/completions) sin dependencias externas.
 */
class AiClient {

    data class ChatMessage(val role: String, val content: String)

    /**
     * Igual que [complete] pero exigiendo **JSON** como respuesta (modo JSON del
     * proveedor) y sin creatividad. Se usa para decisiones estructuradas.
     */
    suspend fun completeJson(
        endpoint: String,
        apiKey: String,
        model: String,
        system: String,
        user: String,
        timeoutMillis: Int = 30_000,
    ): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray(listOf(
                JSONObject().put("role", "system").put("content", system),
                JSONObject().put("role", "user").put("content", user),
            )))
            .put("temperature", 0.2)
            .put("response_format", JSONObject().put("type", "json_object"))
        post(endpoint, apiKey, body, timeoutMillis)
    }

    /** Envía [body] y devuelve el contenido del primer mensaje de la respuesta. */
    private fun post(endpoint: String, apiKey: String, body: JSONObject, timeoutMillis: Int): String {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.connectTimeout = timeoutMillis
            conn.readTimeout = timeoutMillis
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val error = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
                throw IllegalStateException("HTTP $code: ${error.take(300)}")
            }
            val json = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
            json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Envía [messages] al endpoint y devuelve el texto de la primera respuesta.
     */
    suspend fun complete(
        endpoint: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        timeoutMillis: Int = 45_000,
    ): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray(messages.map { JSONObject().put("role", it.role).put("content", it.content) }))
            .put("temperature", 0.4)
        post(endpoint, apiKey, body, timeoutMillis)
    }
}
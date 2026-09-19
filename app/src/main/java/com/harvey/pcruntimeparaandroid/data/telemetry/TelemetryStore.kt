package com.harvey.pcruntimeparaandroid.data.telemetry

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Fase 15 — Cola persistente de telemetría como JSON Lines
 * (`filesDir/telemetry/events.jsonl`). Los eventos se acumulan sin red y
 * se envían en bloque cuando hay conectividad.
 */
class TelemetryStore(private val context: Context) {

    private val dir: File get() = File(context.filesDir, "telemetry").apply { mkdirs() }
    private val file: File get() = File(dir, "events.jsonl")

    val pendingCount: Int
        get() = if (file.canRead()) readLines().size else 0

    fun append(event: TelemetryEvent) {
        file.parentFile?.mkdirs()
        file.appendText(event.toJson().toString() + "\n")
    }

    fun appendBatch(payload: List<JSONObject>) {
        if (payload.isEmpty()) return
        file.parentFile?.mkdirs()
        file.appendText(payload.joinToString("\n") { it.toString() } + "\n")
    }

    fun readAll(): List<JSONObject> {
        if (!file.canRead()) return emptyList()
        return readLines().mapNotNull { line ->
            runCatching { JSONObject(line) }.getOrNull()
        }
    }

    fun clear() {
        if (file.exists()) file.delete()
    }

    private fun readLines(): List<String> = runCatching {
        file.readLines().filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}
package com.harvey.pcruntimeparaandroid.data.runtime

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logs por juego/prefix persistidos en `filesDir/logs/<prefijo>.log`.
 * Se escriben en el hilo IO del runner; rotación simple cuando el fichero
 * supera [MAX_BYTES] (se conserva un `.log.old`).
 */
object RuntimeLog {

    private const val MAX_BYTES = 4L * 1024 * 1024

    /** Añade una línea al log del prefix, rotándolo si es necesario. */
    fun append(file: File, line: String) {
        try {
            file.parentFile?.mkdirs()
            if (line.isBlank()) return
            if (file.exists() && file.length() > MAX_BYTES) {
                val old = File(file.parentFile, file.name + ".old")
                file.copyTo(old, overwrite = true)
                file.delete()
                file.createNewFile()
            }
            file.appendText("[${timestamp()}] $line\n")
        } catch (e: Exception) {
            // Nunca debe romper el lanzamiento del juego.
        }
    }

    /** Últimas [maxLines] líneas del log. */
    fun tail(file: File, maxLines: Int = 300): List<String> =
        if (!file.exists()) emptyList() else file.readLines().takeLast(maxLines)

    /** Tamaño actual del log en bytes (y su rotación). */
    fun sizeBytes(file: File): Long =
        if (file.exists()) file.length() + File(file.parentFile, file.name + ".old").length() else 0L

    private fun timestamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}
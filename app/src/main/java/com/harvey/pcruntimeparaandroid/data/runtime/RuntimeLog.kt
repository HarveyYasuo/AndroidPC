package com.harvey.pcruntimeparaandroid.data.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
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
    private const val READ_BUFFER_BYTES = 8 * 1024
    private const val MAX_LOG_LINE_CHARS = 2_048

    // Defensive redaction: inputs are untrusted output from Windows programs.
    // Generic plaintext cannot be classified perfectly; never copy it to logcat.
    private val sensitiveTerm = Regex(
        """(?i)\b(?:password|passwd|passphrase|bearer|authorization|cookie|set-cookie|secret|credential|api[_-]?key|apikey|(?:access|refresh|session|auth)[_-]?token|token|steam[_-]?guard)\b"""
    )
    private val url = Regex("""(?i)\b(?:https?|steam)://[^\s"'<>]+""")
    private val privatePath = Regex(
        """(?i)(?:[a-z]:[\\/](?:users|documents and settings)[\\/]|/data/(?:data|user/\d+)/|/storage/emulated/\d+/)[^\s"'<>]+"""
    )
    private val opaqueValue = Regex("""(?<![A-Za-z0-9_+/-])[A-Za-z0-9_+/=-]{48,}(?![A-Za-z0-9_+/-])""")

    /** Filter output before passing it to UI, disk, or diagnostic exports. */
    fun sanitize(line: String): String {
        if (line.isBlank()) return ""
        if (line.length > MAX_LOG_LINE_CHARS) return "[linea extensa omitida]"
        val oneLine = line.replace('\n', ' ').replace('\r', ' ').replace('\u0000', ' ')
        // Remove the entire URL first: query strings and QR challenges are
        // more reliably protected this way than with keyword matching alone.
        val withoutUrls = url.replace(oneLine, "[URL omitida]")
        if (sensitiveTerm.containsMatchIn(withoutUrls)) return "[diagnostico sensible omitido]"
        return opaqueValue.replace(
            privatePath.replace(withoutUrls, "[ruta privada]"),
            "[valor opaco omitido]",
        )
    }

    /** Límite duro para las lecturas y el texto que puede copiarse al portapapeles. */
    const val MAX_TAIL_LINES = 10_000

    /** Añade una línea al log del prefix, rotándolo si es necesario. */
    fun append(file: File, line: String) {
        try {
            file.parentFile?.mkdirs()
            val safeLine = sanitize(line)
            if (safeLine.isBlank()) return
            if (file.exists() && file.length() > MAX_BYTES) {
                val old = File(file.parentFile, file.name + ".old")
                file.copyTo(old, overwrite = true)
                file.delete()
                file.createNewFile()
            }
            file.appendText("[${timestamp()}] $safeLine\n")
        } catch (e: Exception) {
            // Nunca debe romper el lanzamiento del juego.
        }
    }

    /** Últimas líneas del log, leídas desde el final y con memoria acotada. */
    suspend fun tail(file: File, maxLines: Int = 300): List<String> = withContext(Dispatchers.IO) {
        val lineLimit = maxLines.coerceIn(0, MAX_TAIL_LINES)
        if (lineLimit == 0 || !file.exists()) return@withContext emptyList()

        RandomAccessFile(file, "r").use { input ->
            val length = input.length()
            if (length == 0L) return@withContext emptyList()

            // Los logs se rotan al llegar a 4 MiB; también limitamos la lectura
            // de instalaciones antiguas que pudieran tener un fichero mayor.
            val byteLimitStart = (length - MAX_BYTES).coerceAtLeast(0L)
            var cursor = length
            var lineBreaks = 0
            var selectedStart = byteLimitStart
            var foundLineLimit = false
            val buffer = ByteArray(READ_BUFFER_BYTES)

            while (cursor > byteLimitStart && !foundLineLimit) {
                currentCoroutineContext().ensureActive()
                val chunkStart = (cursor - buffer.size).coerceAtLeast(byteLimitStart)
                val chunkLength = (cursor - chunkStart).toInt()
                input.seek(chunkStart)
                input.readFully(buffer, 0, chunkLength)

                for (index in chunkLength - 1 downTo 0) {
                    if (buffer[index] != '\n'.code.toByte()) continue
                    val position = chunkStart + index
                    // El LF final termina la última línea; no cuenta como una
                    // línea vacía adicional.
                    if (position == length - 1) continue
                    lineBreaks++
                    if (lineBreaks == lineLimit) {
                        selectedStart = position + 1
                        foundLineLimit = true
                        break
                    }
                }
                cursor = chunkStart
            }

            currentCoroutineContext().ensureActive()
            val selectedLength = (length - selectedStart).coerceAtMost(MAX_BYTES).toInt()
            val bytes = ByteArray(selectedLength)
            input.seek(selectedStart)
            input.readFully(bytes)
            var content = String(bytes, StandardCharsets.UTF_8)

            // Si el límite de bytes cortó una línea, no devolver un fragmento
            // como si fuera una línea completa. Se conserva un indicador cuando
            // esa línea continúa hasta el final del fragmento.
            if (selectedStart == byteLimitStart && byteLimitStart > 0) {
                input.seek(byteLimitStart - 1)
                val startsAtLineBoundary = input.readByte() == '\n'.code.toByte()
                if (!startsAtLineBoundary) {
                    val firstLineBreak = content.indexOf('\n')
                    content = if (firstLineBreak >= 0) {
                        content.substring(firstLineBreak + 1)
                    } else {
                        "[... línea anterior truncada por el límite de lectura ...]\n$content"
                    }
                }
            }

            val lines = content.split('\n')
                .let { if (content.endsWith('\n')) it.dropLast(1) else it }
                .map { sanitize(it.removeSuffix("\r")) }
                .takeLast(lineLimit)
            lines
        }
    }

    /** Tamaño actual del log en bytes (y su rotación). */
    fun sizeBytes(file: File): Long =
        if (file.exists()) file.length() + File(file.parentFile, file.name + ".old").length() else 0L

    private fun timestamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}

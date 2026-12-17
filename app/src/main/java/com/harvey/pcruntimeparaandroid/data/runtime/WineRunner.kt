package com.harvey.pcruntimeparaandroid.data.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

class WineNotReadyException(message: String) : Exception(message)

/**
 * Ejecuta comandos del kit (winboot, wine64, reg…) como procesos del host.
 * Se combina stdout/stderr y cada línea se entrega al logger del invocador.
 *
 * Un proceso Wine de larga duración se lanza con [timeoutMillis] <= 0
 * (espera indefinida hasta que el juego termina).
 */
class WineRunner {

    /**
     * Ejecuta [command] con [env] y directorio de trabajo [cwd].
     * Devuelve el código de salida (o -1 si se canceló por timeout > 0).
     */
    suspend fun run(
        command: List<String>,
        env: Map<String, String> = emptyMap(),
        cwd: File? = null,
        timeoutMillis: Long = 5 * 60 * 1000,
        onLine: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        val process = runCatching {
            ProcessBuilder(command).apply {
                // Entorno controlado: se descarta el heredado de Android para
                // evitar TMPDIR/LD_* apuntando a rutas inexistentes en el RootFS.
                environment().clear()
                environment().putAll(env)
                cwd?.let { directory(it) }
                redirectErrorStream(true)
            }.start()
        }.getOrElse { e ->
            throw WineNotReadyException("No se pudo ejecutar ${command.firstOrNull()}: ${e.message}")
        }

        val stream = process.inputStream
        val lineBytes = ByteArrayOutputStream()
        val buffer = ByteArray(4096)

        // Emite una línea por callback (UTF-8, sin CR final).
        fun flushLine() {
            val text = lineBytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
            lineBytes.reset()
            runCatching { onLine(text) }
        }

        // Lee solo bytes ya disponibles: nunca bloquea el hilo ni el cierre
        // del stream (a diferencia de readLine(), que puede quedar colgado si
        // un hijo de Wine hereda el pipe y mantiene stdout abierto).
        fun drainAvailable() {
            // Límite por vuelta para no posponer timeout/cancelación si la
            // salida es continua.
            var rounds = 0
            while (rounds++ < 64) {
                val available = runCatching { stream.available() }.getOrDefault(0)
                if (available <= 0) return
                val limit = minOf(available, buffer.size)
                val read = runCatching { stream.read(buffer, 0, limit) }.getOrDefault(-1)
                if (read <= 0) return
                for (i in 0 until read) {
                    val b = buffer[i]
                    if (b == '\n'.code.toByte()) {
                        flushLine()
                    } else {
                        lineBytes.write(b.toInt())
                    }
                }
            }
        }

        fun drainAfterExit() {
            drainAvailable()
            if (lineBytes.size() > 0) flushLine()
        }

        try {
            val startNanos = System.nanoTime()
            while (true) {
                drainAvailable()

                if (process.waitFor(50, TimeUnit.MILLISECONDS)) {
                    drainAfterExit()
                    return@withContext process.exitValue()
                }

                ensureActive()

                if (timeoutMillis > 0) {
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                    if (elapsedMs >= timeoutMillis) {
                        destroyProcess(process)
                        drainAfterExit()
                        return@withContext -1
                    }
                }
            }
            error("unreachable")
        } catch (cancelled: CancellationException) {
            destroyProcess(process)
            throw cancelled
        } finally {
            runCatching { stream.close() }
            runCatching { process.destroy() }
        }
    }

    private fun destroyProcess(process: Process) {
        process.destroy()
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { process.destroyForcibly() }
        }
    }
}

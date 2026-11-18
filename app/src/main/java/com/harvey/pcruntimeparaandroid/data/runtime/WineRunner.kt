package com.harvey.pcruntimeparaandroid.data.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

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
        /** Reject a software renderer while a game is initializing. */
        forbiddenOutput: ((String) -> Boolean)? = null,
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

        val reader = process.inputStream.bufferedReader()

        suspend fun consume() {
            while (true) {
                val line = reader.readLine() ?: break
                onLine(line)
                if (forbiddenOutput?.invoke(line) == true) {
                    throw WineNotReadyException(
                        "GPU obligatoria: el juego intentó usar un renderizador " +
                            "por CPU. Se detuvo el proceso antes de continuar."
                    )
                }
            }
        }

        try {
            if (timeoutMillis > 0) {
                withTimeoutOrNull(timeoutMillis) {
                    consume()
                    process.waitFor()
                } ?: run {
                    process.destroy()
                    try { process.waitFor() } catch (_: InterruptedException) { }
                    -1
                }
            } else {
                consume()
                process.waitFor()
            }
        } finally {
            // On a renderer rejection (or cancellation) ensure no Windows
            // process keeps running after the launcher reports a blocked game.
            runCatching { reader.close() }
            if (process.isAlive) {
                process.destroy()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}
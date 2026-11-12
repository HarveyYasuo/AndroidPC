package com.harvey.pcruntimeparaandroid.data.display

import android.content.Context
import android.util.Log
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeLog
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import com.harvey.pcruntimeparaandroid.data.runtime.WineManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Arranca y detiene el servidor X embebido.
 *
 * Estrategia: **Xvfb dentro del RootFS** (bajo el mismo PRoot que ejecuta
 * Wine), no un servidor X implementado en la app. Ventajas:
 *
 *  - Es el servidor X real: cubre X11 core, XTEST, XKB, EWMH… sin reimplementar
 *    el protocolo.
 *  - El framebuffer se publica con `-fbdir` y se lee por `mmap` desde el host
 *    (ver [FrameBuffer]), sin protocolo X ni copias por socket.
 *  - El socket `/tmp/.X11-unix/X<display>` queda dentro de `runtime/tmp`, que ya
 *    se monta como `/tmp` en el contenedor, de modo que Wine lo encuentra con
 *    `DISPLAY=:0` sin configuración adicional y sin interferir con Termux-X11.
 *
 * El proceso vive lo que dure la sesión de juego: [start] antes de lanzar Wine
 * y [stop] al terminar.
 */
class XServerManager(
    @Suppress("unused") private val context: Context,
    private val resolver: RuntimeResolver,
    private val wineManager: WineManager,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<XServerState>(XServerState.Idle)
    val state: StateFlow<XServerState> = _state.asStateFlow()

    private var process: Process? = null
    private var currentConfig: DisplayConfig = DisplayConfig()

    val config: DisplayConfig get() = currentConfig

    /** Resolución "Auto" a partir de la pantalla actual del dispositivo. */
    fun autoDisplayConfig(aspect: Float? = null): DisplayConfig = DisplayConfig.autoFor(context, aspect)

    fun isRunning(): Boolean = process?.isAlive == true

    /** ¿El RootFS tiene el binario Xvfb? (se instala con el paquete `xvfb`). */
    fun isAvailable(): Boolean = resolver.xvfbUsable()

    private fun xdisplayDir(): File = File(resolver.runtimeDir, "tmp/xdisplay")

    private fun socketFile(config: DisplayConfig): File =
        File(resolver.runtimeDir, "tmp/.X11-unix/X${config.displayNumber}")

    private fun lockFile(config: DisplayConfig): File =
        File(resolver.runtimeDir, "tmp/.X${config.displayNumber}-lock")

    /**
     * Fichero publicado por Xvfb. Normalmente `Xvfb_screen0`; si la build usa
     * otro nombre, se toma el fichero regular más grande del directorio.
     */
    fun framebufferFile(config: DisplayConfig = currentConfig): File {
        val dir = xdisplayDir()
        val expected = File(dir, "Xvfb_screen0")
        if (expected.isFile) return expected
        val largest = dir.listFiles { f -> f.isFile }?.maxByOrNull { it.length() }
        return largest ?: expected
    }

    /**
     * Arranca Xvfb y espera (con timeout) a que el socket y el framebuffer
     * estén listos. Devuelve true si el servidor quedó operativo.
     */
    suspend fun start(config: DisplayConfig = DisplayConfig()): Boolean {
        if (isRunning()) {
            Log.i(TAG, "start(${config.screenSpec}): ya hay un Xvfb vivo, se reutiliza")
            return true
        }
        Log.i(TAG, "start(${config.screenSpec}) desde ${caller()}")
        // Crea el punto de montaje de /usr/bin/Xvfb para el bind de libxvfb.so.
        runCatching { resolver.ensureXvfbMountPoint() }
        if (!resolver.xvfbUsable()) {
            _state.value = XServerState.Failed(
                "Falta Xvfb en el RootFS. Instálalo desde «Preparar RootFS» (paquete xvfb)."
            )
            return false
        }
        currentConfig = config
        _state.value = XServerState.Starting

        // Mata Xvfb/wineserver huérfanos que mantienen el display :0 ocupado.
        runCatching { wineManager.killRuntimeLeftovers() }

        val fbDir = xdisplayDir()
        fbDir.mkdirs()
        // Limpia restos de sesiones anteriores que dejarían el display ocupado.
        runCatching { File(fbDir, "Xvfb_screen0").delete() }
        runCatching { socketFile(config).delete() }
        runCatching { lockFile(config).delete() }

        val command = wineManager.xserverCommand(config)
        val env = wineManager.xserverEnv()
        val launched = runCatching {
            ProcessBuilder(command).apply {
                environment().clear()
                environment().putAll(env)
                redirectErrorStream(true)
                directory(resolver.runtimeDir)
            }.start()
        }.getOrElse { e ->
            _state.value = XServerState.Failed("No se pudo lanzar Xvfb: ${e.message}")
            return false
        }
        process = launched
        scope.launch { pumpLogs(launched) }
        watchExit(launched)

        val ready = awaitReady(config)
        return if (ready) {
            val fb = framebufferFile(config)
            Log.i(TAG, "Xvfb listo · fb=${fb.absolutePath} len=${fb.length()} socket=${socketFile(config).absolutePath}")
            _state.value = XServerState.Running(config)
            true
        } else {
            val died = !launched.isAlive
            stop()
            val tail = try {
                RuntimeLog.tail(resolver.logFileFor("xserver"), 12).joinToString(" | ")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ""
            }
            val suffix = if (tail.isBlank()) "" else " Xvfb: $tail"
            Log.w(TAG, "Xvfb no listo (died=$died). cola: $tail")
            _state.value = XServerState.Failed(
                (if (died) "Xvfb terminó inesperadamente." else "El servidor X no respondió a tiempo (15 s).") + suffix
            )
            false
        }
    }

    private suspend fun awaitReady(config: DisplayConfig): Boolean =
        withTimeoutOrNull(READY_TIMEOUT_MS) {
            val socket = socketFile(config)
            val fb = framebufferFile(config)
            while (isActive) {
                val alive = process?.isAlive == true
                if (!alive) return@withTimeoutOrNull false
                if (socket.exists() && fb.isFile && fb.length() >= config.frameBytes) {
                    // Margen mínimo para que Xvfb rellene el primer frame útil.
                    delay(150)
                    return@withTimeoutOrNull true
                }
                delay(100)
            }
            false
        } ?: false

    /** Detiene el servidor X (idempotente). */
    fun stop() {
        val current = process
        process = null
        Log.i(TAG, "stop() desde ${caller()}")
        if (current != null) {
            val cfg = currentConfig
            scope.launch {
                runCatching { current.destroy() }
                delay(500)
                if (current.isAlive) runCatching { current.destroyForcibly() }
                runCatching { socketFile(cfg).delete() }
                runCatching { lockFile(cfg).delete() }
            }
        }
        if (_state.value !is XServerState.Failed) _state.value = XServerState.Stopped
    }

    private fun pumpLogs(proc: Process) {
        runCatching {
            proc.inputStream.bufferedReader().forEachLine { line ->
                RuntimeLog.append(resolver.logFileFor("xserver"), line)
            }
        }
    }

    /**
     * Vigila la vida del servidor. Si muere por su cuenta se registra el código
     * y se marca el estado como fallido (antes se quedaba "Running" para
     * siempre y el juego fallaba con errores X sin explicación).
     */
    private fun watchExit(proc: Process) {
        scope.launch {
            val code = runCatching { proc.waitFor() }.getOrElse { -1 }
            val unexpected = process === proc
            val msg = "Xvfb terminó (código $code, inesperado=$unexpected)"
            Log.w(TAG, msg)
            runCatching { RuntimeLog.append(resolver.logFileFor("xserver"), "[app] $msg") }
            if (unexpected) {
                process = null
                _state.value = XServerState.Failed(
                    "El servidor X terminó inesperadamente (código $code)."
                )
            }
        }
    }

    /** Pila corta del llamante, para saber quién arranca/para el servidor. */
    private fun caller(): String = runCatching {
        Throwable().stackTrace.drop(1).take(6)
            .joinToString(" <- ") {
                "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
            }
    }.getOrDefault("?")

    companion object {
        private const val TAG = "XServer"
        private const val READY_TIMEOUT_MS = 15_000L
    }
}

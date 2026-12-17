package com.harvey.pcruntimeparaandroid.data.display

import android.content.Context
import android.util.Log
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeLog
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import com.harvey.pcruntimeparaandroid.data.runtime.WineManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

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
    private var logJob: Job? = null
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
    suspend fun start(
        config: DisplayConfig = DisplayConfig(),
        allowDisableGlx: Boolean = false,
    ): Boolean {
        if (isRunning()) {
            Log.i(TAG, "start(${config.screenSpec}): ya hay un Xvfb vivo, se reutiliza")
            return true
        }
        Log.i(TAG, "start(${config.screenSpec}, disableGlx=$allowDisableGlx) desde ${caller()}")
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
        // Limpia segmentos SysV SHM emulados de sesiones anteriores.
        clearShmDir()

        val fbDir = xdisplayDir()
        fbDir.mkdirs()
        // Limpia restos de sesiones anteriores que dejarían el display ocupado.
        runCatching { File(fbDir, "Xvfb_screen0").delete() }
        runCatching { socketFile(config).delete() }
        runCatching { lockFile(config).delete() }

        val command = wineManager.xserverCommand(config, allowDisableGlx)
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
        logJob?.cancel()
        logJob = scope.launch { pumpLogs(launched) }
        watchExit(launched)

        val ready = awaitReady(config)
        return if (ready) {
            val fb = framebufferFile(config)
            Log.i(
                TAG,
                "Xvfb listo · fb=${fb.absolutePath} len=${fb.length()} " +
                    "socket=${socketFile(config).absolutePath} " +
                    "tcp=127.0.0.1:${6000 + config.displayNumber}",
            )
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
                if (socket.exists() && fb.isFile && fb.length() >= config.frameBytes &&
                    isTcpDisplayOpen(config)
                ) {
                    // Margen mínimo para que Xvfb rellene el primer frame útil.
                    delay(150)
                    return@withTimeoutOrNull true
                }
                delay(100)
            }
            false
        } ?: false

    /**
     * Comprueba que Xvfb acepta conexiones TCP en `127.0.0.1:(6000+N)`.
     * Es lo que necesita Wine en modo FAST con `DISPLAY=127.0.0.1:N`; si el
     * puerto no escucha, Wine caería a nulldrv y el framebuffer quedaría negro.
     */
    private fun isTcpDisplayOpen(config: DisplayConfig): Boolean = runCatching {
        val port = 6000 + config.displayNumber
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 250)
            true
        }
    }.getOrDefault(false)

    /** Detiene el servidor X (idempotente) y limpia Xvfb/Wine huérfanos. */
    fun stop() {
        val current = process
        process = null
        logJob?.cancel()
        logJob = null
        Log.i(TAG, "stop() desde ${caller()}")
        if (current != null) {
            val cfg = currentConfig
            // El wrapper de PRoot no siempre propaga SIGTERM a Xvfb (que vive
            // en su propia sesión), así que se fuerza y se barren restos.
            runCatching { current.destroyForcibly() }
            runCatching { wineManager.killRuntimeLeftoversNow() }
            runCatching { socketFile(cfg).delete() }
            runCatching { lockFile(cfg).delete() }
        }
        clearShmDir()
        if (_state.value !is XServerState.Failed) _state.value = XServerState.Stopped
    }

    /** Vacía los segmentos SysV SHM emulados para no dejar archivos huérfanos. */
    private fun clearShmDir() {
        val dir = File(resolver.runtimeDir, "tmp/shm")
        runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
        runCatching { dir.mkdirs() }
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

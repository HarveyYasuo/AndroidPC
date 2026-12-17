package com.harvey.pcruntimeparaandroid.data.audio

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Servidor de audio para Wine en Android.
 *
 * Android no expone ALSA, así que Wine (winepulse.drv) no puede usar un
 * dispositivo real. Se replica el enfoque de Winlator: se ejecuta un
 * **PulseAudio** (binario bionic arm64 empaquetado en `jniLibs`) con el módulo
 * **`module-aaudio-sink`** (salida por AAudio de Android) y
 * `module-native-protocol-unix` escuchando en un socket UNIX dentro del `/tmp`
 * del invitado. Wine se conecta con `PULSE_SERVER=unix:/tmp/.sound/PS0`.
 */
class PulseAudioManager(
    private val context: Context,
    private val resolver: RuntimeResolver,
) {
    @Volatile
    private var process: Process? = null

    private val lock = ReentrantLock()

    private val workDir: File get() = File(context.filesDir, "pulseaudio").apply { mkdirs() }

    /** Ojo: ruta HOST del socket (dentro de runtime/tmp, que es el /tmp del guest). */
    private val socketHost: File get() = File(resolver.runtimeDir, "tmp/.sound/PS0")

    /** Mantiene los módulos extraídos sincronizados con las bibliotecas del APK. */
    private fun ensureModules(modulesDir: File): Boolean {
        return runCatching {
            if (!modulesDir.isDirectory && !modulesDir.mkdirs()) return@runCatching false
            val names = context.assets.list("pulseaudio/modules").orEmpty().filter { it.endsWith(".so") }
            if (names.isEmpty()) return@runCatching false
            // No basta con que la carpeta exista: al actualizar la app podría
            // conservar módulos antiguos de 4 KB junto a las nuevas jniLibs.
            // Son tres ficheros pequeños; se refrescan al arrancar el servidor.
            names.forEach { name ->
                val target = AtomicFile(File(modulesDir, name))
                val output = target.startWrite()
                try {
                    context.assets.open("pulseaudio/modules/$name").use { it.copyTo(output) }
                    target.finishWrite(output)
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
            names.all { File(modulesDir, it).length() > 0L }
        }.getOrDefault(false)
    }

    /** Arranca PulseAudio (idempotente). Devuelve true si el socket está listo. */
    fun start(): Boolean {
        if (isRunning()) return true
        val acquired = try {
            lock.tryLock(START_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            Log.w(TAG, "start(): otro arranque en curso")
            return isRunning()
        }
        try {
            if (isRunning()) return true
            stopLocked()

            val modulesDir = File(workDir, "modules")
            if (!ensureModules(modulesDir)) {
                Log.w(TAG, "no se pudieron extraer los módulos de PulseAudio")
                return false
            }
            runCatching { socketHost.parentFile?.mkdirs() }
            runCatching { socketHost.delete() }

            val conf = File(workDir, "default.pa")
            conf.writeText(
                buildString {
                    appendLine(
                        "load-module module-native-protocol-unix auth-anonymous=1 " +
                            "auth-cookie-enabled=0 socket=\"${socketHost.absolutePath}\""
                    )
                    appendLine("load-module module-aaudio-sink volume=1.0 performance_mode=0")
                    appendLine("set-default-sink AAudioSink")
                }
            )

            val native = context.applicationInfo.nativeLibraryDir
            val cmd = listOf(
                "$native/libpulseaudio.so",
                "--system=false", "--disable-shm=true", "--fail=false",
                "-n", "--file=${conf.absolutePath}", "--daemonize=false",
                "--use-pid-file=false", "--exit-idle-time=-1",
            )
            return runCatching {
                val pb = ProcessBuilder(cmd)
                pb.directory(workDir)
                pb.redirectErrorStream(true)
                pb.environment().apply {
                    put("LD_LIBRARY_PATH", "/system/lib64:$native:${modulesDir.absolutePath}")
                    put("HOME", workDir.absolutePath)
                    put("TMPDIR", resolver.runtimeDir.resolve("tmp").absolutePath)
                }
                val p = pb.start()
                process = p
                // Hilo para vaciar la salida (evita bloquear el pipe de PA).
                Thread({
                    runCatching { p.inputStream.bufferedReader().forEachLine { Log.i(TAG, it) } }
                }, "pulseaudio-log").start()

                var waited = 0
                while (waited < START_WAIT_TIMEOUT_MS && !socketHost.exists() && p.isAlive) {
                    // Espera con timeout: no retiene el lock durante 8 s de sleep
                    // y stop() puede cancelar la espera destruyendo el proceso.
                    if (p.waitFor(100, TimeUnit.MILLISECONDS)) break
                    waited += 100
                }
                val ok = socketHost.exists()
                Log.i(TAG, "PulseAudio ${if (ok) "listo" else "no creó el socket"} (${socketHost.absolutePath})")
                ok
            }.getOrElse {
                Log.w(TAG, "no se pudo arrancar PulseAudio: $it")
                false
            }
        } finally {
            lock.unlock()
        }
    }

    fun stop() {
        val acquired = try {
            lock.tryLock(STOP_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (acquired) {
            try {
                stopLocked()
            } finally {
                lock.unlock()
            }
        } else {
            // start() sigue esperando el socket: matar el proceso hace que salga
            // de su bucle sin esperar a que termine el timeout completo.
            val current = process
            process = null
            killProcess(current)
        }
    }

    private fun stopLocked() {
        val current = process
        process = null
        killProcess(current)
    }

    /** SIGTERM y, si PulseAudio no sale en breve, SIGKILL para no dejar huérfanos. */
    private fun killProcess(current: Process?) {
        if (current == null) return
        runCatching { current.destroy() }
        val exited = runCatching {
            current.waitFor(300, TimeUnit.MILLISECONDS)
        }.getOrDefault(!current.isAlive)
        if (!exited) runCatching { current.destroyForcibly() }
    }

    fun isRunning(): Boolean = process?.isAlive == true && socketHost.exists()

    companion object {
        private const val TAG = "PulseAudio"
        private const val START_WAIT_TIMEOUT_MS = 8000
        private const val START_LOCK_TIMEOUT_MS = 500L
        private const val STOP_LOCK_TIMEOUT_MS = 250L
        /** Ruta del socket tal como la ve el invitado. */
        const val GUEST_SOCKET = "/tmp/.sound/PS0"
    }
}

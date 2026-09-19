package com.harvey.pcruntimeparaandroid.data.audio

import android.content.Context
import android.util.Log
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import java.io.File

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

    private val workDir: File get() = File(context.filesDir, "pulseaudio").apply { mkdirs() }

    /** Ojo: ruta HOST del socket (dentro de runtime/tmp, que es el /tmp del guest). */
    private val socketHost: File get() = File(resolver.runtimeDir, "tmp/.sound/PS0")

    /** Extrae los módulos de PA de `assets/pulseaudio/modules` a disco. */
    private fun ensureModules(modulesDir: File): Boolean {
        if (modulesDir.isDirectory && modulesDir.listFiles()?.isNotEmpty() == true) return true
        return runCatching {
            modulesDir.mkdirs()
            val names = context.assets.list("pulseaudio/modules").orEmpty()
            names.filter { it.endsWith(".so") }.forEach { name ->
                context.assets.open("pulseaudio/modules/$name").use { input ->
                    File(modulesDir, name).outputStream().use { out -> input.copyTo(out) }
                }
                runCatching { File(modulesDir, name).setExecutable(true, false) }
            }
            modulesDir.listFiles()?.isNotEmpty() == true
        }.getOrDefault(false)
    }

    /** Arranca PulseAudio (idempotente). Devuelve true si el socket está listo. */
    @Synchronized
    fun start(): Boolean {
        if (isRunning()) return true
        stop()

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
            while (waited < 8000 && !socketHost.exists() && p.isAlive) {
                Thread.sleep(100); waited += 100
            }
            val ok = socketHost.exists()
            Log.i(TAG, "PulseAudio ${if (ok) "listo" else "no creó el socket"} (${socketHost.absolutePath})")
            ok
        }.getOrElse {
            Log.w(TAG, "no se pudo arrancar PulseAudio: $it")
            false
        }
    }

    @Synchronized
    fun stop() {
        runCatching { process?.destroy() }
        process = null
    }

    fun isRunning(): Boolean = process?.isAlive == true && socketHost.exists()

    companion object {
        private const val TAG = "PulseAudio"
        /** Ruta del socket tal como la ve el invitado. */
        const val GUEST_SOCKET = "/tmp/.sound/PS0"
    }
}

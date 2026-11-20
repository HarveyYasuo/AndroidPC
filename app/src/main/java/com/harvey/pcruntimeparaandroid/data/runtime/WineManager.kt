package com.harvey.pcruntimeparaandroid.data.runtime

import android.os.Build
import android.provider.Settings
import android.system.Os
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.audio.PulseAudioManager
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteEngine
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteLibraryPolicy
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.display.describeXwdCapture
import com.harvey.pcruntimeparaandroid.data.device.DeviceDetector
import com.harvey.pcruntimeparaandroid.data.device.GpuFamily
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.security.DigestInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Orquesta las operaciones de Wine/Box64 sobre PRoot:
 *
 * - [createPrefix] — inicializa un prefijo con `wineboot -i`.
 * - [importRegistry] — aplica ediciones de registro con `wine reg import`.
 * - [installOverlays] — copia DXVK/VKD3D a system32/syswow64 del prefijo.
 * - [launchGame] — lanza un EXE del host bajo `proot -0 -r rootfs`.
 *
 * Layout dentro del rootfs: los motores se montan en `/engines`, el prefijo en
 * `/prefix` y la carpeta del juego en `/game` (bind mounts del host).
 *
 * Box64: caché de traducción persistente en <prefijo>/.box64, nivel de log
 * configurable y variables `BOX64_*` extra por juego. Cada salida de los
 * procesos se anota en `filesDir/logs/<prefijo>.log`.
 */
class WineManager(
    private val resolver: RuntimeResolver,
    private val runner: WineRunner,
    private val installer: RuntimeKitInstaller,
    /** Variables de entorno aportadas por plugins activos (p.ej. HUD de FPS). */
    private val pluginEnvProvider: (() -> Map<String, String>)? = null,
) {
    /** Servidor PulseAudio (AAudio) para el audio de Wine en Android. */
    private val pulseAudio = PulseAudioManager(resolver.context, resolver)
    private val syswow64Mutex = Mutex()
    private val fastPreflightMutex = Mutex()
    private val gpuProbeSetupMutex = Mutex()
    // La preparación inicial y el lanzamiento pueden solicitar el mismo prefijo.
    // Serializamos wineboot para no corromper su registro ni su directorio.
    private val prefixBootstrapMutex = Mutex()

    /** Prefijo existente marcado como completo con el backend indicado. */
    private fun isPrefixInitialized(prefixName: String, backend: String): Boolean {
        val dir = resolver.prefixDir(prefixName)
        val marker = File(dir, ".wine-backend")
        return File(dir, "drive_c").isDirectory &&
            runCatching { marker.readText().trim() == backend }.getOrDefault(false)
    }

    /** El prefijo compartido ya pasó wineboot con el backend x64. */
    fun isSharedPrefixInitialized(): Boolean =
        isPrefixInitialized(RuntimeResolver.SHARED_PREFIX_NAME, "x64")

    /** Nunca convertir ni borrar automáticamente un prefijo activo de otro backend. */
    fun hasOtherSharedPrefixBackend(): Boolean {
        val dir = resolver.prefixDir(RuntimeResolver.SHARED_PREFIX_NAME)
        if (!File(dir, "drive_c").isDirectory) return false
        val backend = runCatching { File(dir, ".wine-backend").readText().trim() }.getOrDefault("")
        return backend.isNotEmpty() && backend != "x64"
    }

    /** Arranca el servidor de audio (idempotente). */
    fun startAudio(): Boolean = runCatching { pulseAudio.start() }.getOrDefault(false)

    fun stopAudio() = runCatching { pulseAudio.stop() }

    /**
     * Reparación limitada de HTTPS del cliente Steam dentro del RootFS Ubuntu.
     * No ejecuta setupRootfs(), no reinstala Wine y no elimina prefijos.
     * Instala exclusivamente GnuTLS amd64 y el almacén CA de Ubuntu.
     *
     * El código 0 significa dependencias presentes; NO garantiza que el
     * actualizador Steam funcione (si persiste, revisar DNS/TLS de Wine).
     */
    suspend fun repairSteamHttps(onLog: (String) -> Unit = {}): Int = withContext(Dispatchers.IO) {
        val log = teeLog("steam-https", onLog)
        val rootfs = resolver.rootfsDir
        val gnutls = File(rootfs, "usr/lib/x86_64-linux-gnu/libgnutls.so.30")
        val trustStore = File(rootfs, "etc/ssl/certs/ca-certificates.crt")
        if (gnutls.isFile && trustStore.isFile && trustStore.length() > 0) {
            log("[STEAM-HTTPS] GnuTLS amd64 y certificados CA ya están presentes.")
            return@withContext 0
        }
        if (!File(rootfs, "usr/bin/apt-get").isFile) {
            log("[STEAM-HTTPS] Falta apt-get: no se puede reparar este RootFS.")
            return@withContext 2
        }
        log("[STEAM-HTTPS] Revisión: GnuTLS amd64=${gnutls.isFile}, CA=${trustStore.isFile}")
        val env = envFor(null).toMutableMap().apply {
            put("DEBIAN_FRONTEND", "noninteractive")
            put("HOME", "/root")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            remove("LD_PRELOAD")
        }
        val steps = listOf(
            listOf("apt-get", "update") to "Actualizando índices de Ubuntu…",
            listOf(
                "apt-get", "install", "-y", "--no-install-recommends",
                "ca-certificates", "libgnutls30t64:amd64",
            ) to "Instalando certificados y GnuTLS x86-64…",
            listOf("update-ca-certificates") to "Actualizando el almacén CA…",
        )
        for ((args, label) in steps) {
            log("[STEAM-HTTPS] $label")
            val cmd = prootBase("system-setup", emptyList(), "/").apply { addAll(args) }
            val result = runner.run(cmd, env, timeoutMillis = 180_000, onLine = log)
            if (result != 0) {
                log("[STEAM-HTTPS] ERROR en $label (código $result).")
                return@withContext result
            }
        }
        val valid = gnutls.isFile && trustStore.isFile && trustStore.length() > 0
        log(
            if (valid) "[STEAM-HTTPS] Dependencias presentes. Vuelve a iniciar Steam."
            else "[STEAM-HTTPS] APT terminó, pero aún faltan GnuTLS o certificados.",
        )
        if (valid) 0 else 3
    }

    suspend fun status(): WineStatus {
        ensureProotTmpDir()
        installer.repairExecutableBits()
        return resolver.status()
    }

    /**
     * Mata procesos huérfanos de sesiones anteriores (Xvfb, wineserver, wine…)
     * que, al no morir con la app, mantienen ocupado el display :0 y rompen el
     * siguiente arranque. Usa `/proc` para no depender de `pkill`.
     */
    suspend fun killRuntimeLeftovers() {
        // Se hace desde el propio proceso (no vía `sh` del invitado) porque a
        // targetSdk >= 29 no se puede execve() ningún binario de app_data_file.
        val myUid = android.os.Process.myUid()
        val myPid = android.os.Process.myPid()
        // Traza del llamante: antes se mataba Xvfb desde sitios inesperados y no
        // había forma de saber quién había tumbado la sesión.
        val origin = runCatching {
            Throwable().stackTrace.drop(1).take(5)
                .joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }
        }.getOrDefault("?")
        android.util.Log.i("Runtime", "killRuntimeLeftovers desde $origin")
        // Además del wrapper de PRoot y Box64, hay que matar los procesos Wine
        // con nombre de ejecutable (`services.exe`, `explorer.exe`,
        // `plugplay.exe`, el propio juego…): heredan el pipe de salida del
        // proceso lanzado, de modo que si sobreviven el lector nunca ve EOF y la
        // sesión no termina. Por eso se compara también la línea de comandos.
        val names = setOf(
            "Xvfb", "wineserver", "wine", "wine64", "box64",
            "libproot.so", "libproot_loader.so", "proot",
        )
        val markers = listOf("wine", "winlator", "box64", "xvfb", "proot")
        File("/proc").listFiles()?.forEach { p ->
            val pid = p.name.toIntOrNull() ?: return@forEach
            if (pid == myPid) return@forEach
            val comm = runCatching { File(p, "comm").readText().trim() }.getOrNull() ?: return@forEach
            // No matar el servidor de audio de la app.
            if (comm == "libpulseaudio.so") return@forEach
            val uid = runCatching {
                File(p, "status").readLines()
                    .firstOrNull { it.startsWith("Uid:") }
                    ?.split('\t', ' ')
                    ?.filter { it.isNotBlank() }
                    ?.getOrNull(1)
                    ?.toIntOrNull()
            }.getOrNull()
            if (uid != myUid) return@forEach
            val byName = comm in names
            val byCmdline = runCatching {
                val cmd = File(p, "cmdline").readBytes().toString(Charsets.UTF_8).lowercase()
                markers.any { it in cmd }
            }.getOrDefault(false)
            if (byName || byCmdline) {
                android.util.Log.i("Runtime", "kill $pid ($comm)")
                runCatching { android.os.Process.sendSignal(pid, 9) }
            }
        }
    }

    /** Crea el directorio `runtime/proot-tmp` que usa PRoot (PROOT_TMP_DIR). */
    private fun ensureProotTmpDir(): File {
        val dir = File(resolver.runtimeDir, "proot-tmp")
        dir.mkdirs()
        return dir
    }

    suspend fun resolve(): ResolvedEngine = resolver.resolveEngine()

    // ------------------------------------------------------------------
    //  Servidor X embebido (Xvfb)
    // ------------------------------------------------------------------

    /**
     * Comando PRoot que arranca Xvfb sobre el mismo contenedor que Wine.
     *
     * El framebuffer se publica con `-fbdir /tmp/xdisplay` (host:
     * `runtime/tmp/xdisplay`) para leerlo por `mmap` sin pasar por el protocolo
     * X. `-noreset` evita que el servidor se reinicie cuando wineserver cierra y
     * `-ac`/`-nolisten tcp` restringen el acceso al propio contenedor.
     */
    fun xserverCommand(config: DisplayConfig): List<String> {
        val fbDir = File(resolver.runtimeDir, "tmp/xdisplay")
        fbDir.mkdirs()
        // `setsid`: Xvfb se arranca en su PROPIA sesión/grupo de procesos.
        // Wine/box64 bajo PRoot envían SIGUSR1 al grupo (`kill(0, …)`) y kdrive
        // lo interpreta como "reinicia la pantalla": recompila el keymap y
        // cierra TODAS las conexiones X (el juego muere con BadWindow). Al
        // aislarlo en otra sesión, esa señal ya no le llega.
        val inner = buildList {
            add("/usr/bin/setsid")
            add("/usr/bin/Xvfb")
            add(config.displayEnv)
            add("-ac")
            add("-noreset")
            add("-nolisten"); add("tcp")
            add("-screen"); add("0"); add(config.screenSpec)
            add("-fbdir"); add("/tmp/xdisplay")
            add("-dpi"); add(config.dpi.toString())
        }
        return prootBase("xserver", emptyList(), "/tmp").apply { addAll(inner) }
    }

    /**
     * Entorno del servidor X. Reutiliza el del kit pero quita `LD_PRELOAD`
     * (libandroid-shmem es bionic y Xvfb es un binario glibc del RootFS).
     */
    fun xserverEnv(): Map<String, String> =
        envFor(null).toMutableMap().apply { remove("LD_PRELOAD") }

    // ------------------------------------------------------------------
    //  Construcción de comandos PRoot
    // ------------------------------------------------------------------

    private suspend fun resolvedOrThrow(): ResolvedEngine {
        val r = resolver.resolveEngine()
        if (r.ready) return r
        val missing = buildList {
            if (r.wine64 == null && r.hangoverWine == null) add("Wine")
            if (r.wine64 != null && r.box64 == null && r.fex == null) add("Emulador (FEX/Box64)")
            if (!resolver.rootfsUsable()) add("RootFS")
            if (!resolver.prootUsable()) add("PRoot")
        }
        val hint = if (r.box64 == null || r.wine64 == null)
            " Usa «Descargar» en el Kit de ejecución para instalar los binarios precompilados " +
            "(Wine + Box64) sobre el rootfs." else ""
        throw WineNotReadyException("Faltan motores activos: ${missing.joinToString(", ")}.$hint")
    }

    /**
     * Sustituye una ruta del host por su ruta interna en el entorno PRoot:
     * dentro del rootfs se expone tal cual (`/usr/bin/...`), y bajo el
     * directorio de motores como `/engines/...`.
     */
    private fun innerPathOf(local: File): String {
        // A targetSdk >= 29 no se puede execve() app_data_file: box64 se ejecuta
        // siempre desde el binario nativo montado sobre /usr/bin/box64.
        if (local.name == "box64" && resolver.box64NativeBinary != null) return "/usr/bin/box64"
        if (resolver.isInsideRootfs(local)) {
            val root = resolver.rootfsDir.absolutePath
            return "/" + local.absolutePath.removePrefix(root).replace('\\', '/')
        }
        val root = resolver.enginesHost.absolutePath
        val path = local.absolutePath
        return "/engines" + path.removePrefix(root).replace('\\', '/')
    }

    private fun prootBase(
        prefixName: String,
        binds: List<Pair<String, String>>,
        cwd: String,
    ): MutableList<String> = mutableListOf<String>().apply {
        // El bind de libxvfb.so necesita que exista /usr/bin/Xvfb en el rootfs.
        runCatching { resolver.ensureXvfbMountPoint() }
        add(resolver.prootFile.absolutePath)
        add("-0")
        add("-p") // Compatibilidad de rutas y enlaces (evita EPERM en link/unlink)
        add("-l") // link2symlink: vital para dpkg en Android (evita Permission denied en backup links)
        add("-r"); add(resolver.rootfsDir.absolutePath)
        // Binds esenciales del sistema
        add("-b"); add("/proc:/proc")
        add("-b"); add("/sys:/sys")
        add("-b"); add("/dev:/dev")

        // Memoria compartida (finge /dev/shm para Wine)
        val shm = File(resolver.runtimeDir, "shm")
        shm.mkdirs()
        runCatching { shm.setReadable(true, false); shm.setWritable(true, false); shm.setExecutable(true, false) }
        add("-b"); add("${shm.absolutePath}:/dev/shm")

        // Directorio temporal para el socket de Wine (wineserver)
        val tmp = File(resolver.runtimeDir, "tmp")
        tmp.mkdirs()
        runCatching { tmp.setReadable(true, false); tmp.setWritable(true, false); tmp.setExecutable(true, false) }
        add("-b"); add("${tmp.absolutePath}:/tmp")

        // Socket X11. Si el servidor X embebido está activo, su socket vive en
        // runtime/tmp/.X11-unix (ya montado como /tmp); no se pisa con el del
        // host (Termux-X11) para no perder el display interno.
        val embeddedX11 = File(resolver.runtimeDir, "tmp/.X11-unix")
        val hostX11 = File("/tmp/.X11-unix")
        if (hostX11.exists() && !embeddedX11.exists()) {
            add("-b"); add("/tmp/.X11-unix:/tmp/.X11-unix")
        }

        add("-b"); add("${resolver.enginesHost.absolutePath}:/engines")
        // Winlator: su Wine/WineServer tienen rutas ABSOLUTAS compiladas a
        // `/data/data/com.winlator/files/rootfs/...`. Se monta nuestro rootfs en
        // esa ruta para que resuelvan (HOME, WINEPREFIX, datadir, libdir, tmp).
        add("-b"); add("${resolver.rootfsDir.absolutePath}:${RuntimeResolver.WINLATOR_ROOT}")
        // Binarios nativos empaquetados (jniLibs → apk_data_file). A targetSdk>=29
        // el kernel no puede execve app_data_file, así que box64 y Xvfb (que se
        // ejecutan directamente) se montan desde el dir nativo.
        resolver.box64NativeBinary?.let { add("-b"); add("${it.absolutePath}:/usr/bin/box64") }
        resolver.xvfbNativeBinary?.let { add("-b"); add("${it.absolutePath}:/usr/bin/Xvfb") }
        val prefixHost = resolver.prefixDir(prefixName)
        prefixHost.mkdirs() // Asegura que el host tiene el punto de montaje para evitar avisos de sanitize
        add("-b"); add("${prefixHost.absolutePath}:/prefix")
        // El prefijo de Winlator vive en `WINLATOR_PREFIX`; se monta el prefijo
        // del host ahí (después del bind del rootfs, para que prevalezca).
        add("-b"); add("${prefixHost.absolutePath}:${RuntimeResolver.WINLATOR_PREFIX}")
        // Temp de Winlator -> runtime/tmp (escribible desde la app).
        add("-b"); add("${tmp.absolutePath}:${RuntimeResolver.WINLATOR_ROOT}/tmp")
        resolver.shaderCacheHost.let { dir ->
            dir.mkdirs()
            add("-b"); add("${dir.absolutePath}:/shader-cache")
        }
        binds.forEach { (host, inner) ->
            add("-b"); add("$host:$inner")
        }
        add("-w"); add(cwd)
    }

    /** Describe un binario del kit (ruta, firma ELF, arquitectura, tamaño, +x). */
    private fun describeBinary(label: String, file: File): String {
        val magic = runCatching {
            readHead(file, 4)
                .joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }.getOrDefault("?")
        val arch = runCatching {
            val b = readHead(file, 20)
            if (b.size >= 20 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte()) {
                when ((b[18].toInt() and 0xff) or ((b[19].toInt() and 0xff) shl 8)) {
                    62 -> "x86_64"
                    183 -> "aarch64"
                    3 -> "i386"
                    else -> "machine=${b[18].toInt() and 0xff}"
                }
            } else {
                "no-ELF"
            }
        }.getOrDefault("err")
        return "[diag] $label -> ${file.absolutePath} · magic=$magic · arch=$arch · ${file.length()}B · x=${file.canExecute()}"
    }

    /** Comprueba los datos NLS de Wine (los exige ntdll/kernelbase al cargar). */
    private fun describeNls(): String {
        val root = resolver.rootfsDir
        val nls = listOf(
            File(root, "data/data/com.winlator/files/rootfs/usr/share/wine/nls/locale.nls"),
            File(root, "opt/wine/share/wine/nls/locale.nls"),
            File(root, "opt/wine-devel/share/wine/nls/locale.nls"),
            File(root, "usr/share/wine/nls/locale.nls"),
        ).firstOrNull { it.isFile }
        return if (nls != null) {
            "[diag] nls -> presente (${nls.length()}B)"
        } else {
            "[diag] nls -> FALTA locale.nls"
        }
    }

    /** Existencia/tamaño de las piezas clave de Wine y espacio libre en disco. */
    private fun describeWineLibs(): List<String> {
        val root = resolver.rootfsDir
        val rels = listOf(
            "opt/wine-devel/bin/wine",
            "opt/wine-devel/bin/wineserver",
            "opt/wine-devel/lib/wine/x86_64-windows/msvcrt.dll",
            "opt/wine-devel/lib/wine/x86_64-windows/kernel32.dll",
            "opt/wine-devel/lib/wine/x86_64-windows/ntdll.dll",
            "opt/wine-devel/lib/wine/x86_64-unix/ntdll.so",
            "opt/wine-devel/lib/wine/i386-windows/ntdll.dll",
            "opt/wine-devel/share/wine/wine.inf",
            "usr/bin/wine",
            "usr/lib/wine/aarch64-windows/wowbox64.dll",
            "usr/lib/wine/aarch64-windows/libarm64ecfex.dll",
            "usr/lib/wine/aarch64-windows/libwow64fex.dll",
            "usr/lib/wine/aarch64-windows/wow64.dll",
            // Estado del rootfs base (detección de layout multiarch vs Winlator).
            "usr/bin/rm",
            "usr/lib/libc.so.6",
            "usr/lib/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "usr/lib/x86_64-linux-gnu/libX11.so.6",
            "usr/lib/x86_64-linux-gnu/libXext.so.6",
            "usr/lib/x86_64-linux-gnu/libfreetype.so.6",
            "usr/lib/x86_64-linux-gnu/libvulkan.so.1",
            "data/data/com.winlator/files/rootfs/opt/wine/bin/wine",
            "data/data/com.winlator/files/rootfs/opt/wine/lib/wine/x86_64-unix/ntdll.so",
        )
        val lines = rels.map { rel ->
            val f = File(root, rel)
            if (f.isFile) "[diag] $rel -> ${f.length()}B" else "[diag] $rel -> FALTA"
        }
        val free = runCatching {
            val stat = android.os.StatFs(root.absolutePath)
            stat.availableBytes / (1024 * 1024)
        }.getOrDefault(-1L)
        return lines + "[diag] disco libre -> ${free} MB"
    }

    /** Envuelve el logger del invocador y además persiste cada línea en disco. */
    private fun teeLog(prefixName: String, onLog: (String) -> Unit): (String) -> Unit {
        val file = resolver.logFileFor(prefixName)
        return { line ->
            // Wine stdout/stderr is untrusted; never mirror its raw content to
            // logcat (including Debug) or expose unfiltered text to the UI.
            val safeLine = RuntimeLog.sanitize(line)
            runCatching { onLog(safeLine) }
            RuntimeLog.append(file, safeLine)
        }
    }

    /**
     * Reaprovecha un prefijo ya booteado de una versión anterior (`wine-test`)
     * renombrándolo al prefijo compartido, para no repetir el lento `wineboot`.
     */
    private fun migrateLegacyPrefix(sharedPrefixHost: File) {
        if (File(sharedPrefixHost, "drive_c").isDirectory) return
        val legacy = File(resolver.prefixesDir, TEST_PREFIX)
        if (legacy.absolutePath == sharedPrefixHost.absolutePath) return
        if (!File(legacy, "drive_c").isDirectory) return
        runCatching {
            sharedPrefixHost.parentFile?.mkdirs()
            if (legacy.renameTo(sharedPrefixHost)) {
                android.util.Log.i("WineOut", "[runtime] prefijo '$TEST_PREFIX' reutilizado como prefijo compartido")
            }
        }
    }

    /**
     * Algunos repacks traen el runtime VC++/UCRT en 32 bits junto a un exe de
     * 64 bits. Wine coge esas copias nativas (i386) y no puede mapearlas en un
     * proceso x86_64 → `c0000135`. Se renombran en la copia interna del juego
     * para que Wine use sus implementaciones builtin (misma arquitectura).
     */
    private fun disableWrongArchRedistDlls(exe: File, log: (String) -> Unit) {
        val exeInfo = PeImports.analyze(exe) ?: return
        val dir = exe.parentFile ?: return
        var disabled = 0
        dir.listFiles()?.forEach { f ->
            if (!f.isFile || !f.name.endsWith(".dll", ignoreCase = true)) return@forEach
            if (!isRedistSystemDll(f.name)) return@forEach
            val di = PeImports.analyze(f) ?: return@forEach
            if (di.machine == exeInfo.machine) return@forEach
            val target = File(dir, f.name + ".wrong-arch")
            if (runCatching { f.renameTo(target) }.getOrDefault(false)) {
                disabled++
                log("[SANITIZE] desactivada DLL ${di.archLabel} incompatible: ${f.name}")
            }
        }
        if (disabled > 0) {
            log("[SANITIZE] $disabled DLL de sistema desactivadas (Wine usará las builtin x86_64)")
        }
    }

    /** ¿Es una DLL de sistema/redistribuible (VC++, UCRT, api-set)? */
    private fun isRedistSystemDll(name: String): Boolean {
        val n = name.substringBeforeLast('.').lowercase()
        return n.startsWith("api-ms-win-") || n.startsWith("ext-ms-win-") ||
            n.startsWith("msvcp") || n.startsWith("vcruntime") ||
            n == "concrt140" || n == "ucrtbase"
    }

    // ------------------------------------------------------------------
    //  Operaciones Wine con log persistente
    // ------------------------------------------------------------------

    /** Crea el prefijo [prefixName] (wineboot -i si no existe) y sus carpetas Box64. */
    suspend fun createPrefix(
        prefixName: String,
        is64Bit: Boolean = true,
        onLog: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        prefixBootstrapMutex.withLock {
            // Cada juego/perfil tiene su propio prefijo. Evitar los sondeos
            // de Wine en los prefijos x64 YA inicializados; nunca confundirlos
            // con el prefijo global ni saltarse wineboot para un prefijo nuevo.
            if (is64Bit && isPrefixInitialized(prefixName, "x64")) 0
            else createPrefixOnIo(prefixName, is64Bit, onLog)
        }
    }

    private suspend fun createPrefixOnIo(
        prefixName: String,
        is64Bit: Boolean,
        onLog: (String) -> Unit,
    ): Int {
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }
        val r = resolvedOrThrow()
        // 32 bits → Wine arm64 de Hangover (nativo); 64 bits → Wine x86_64 + box64.
        val useHangover = !is64Bit && r.hangoverWine != null
        val name = if (useHangover) "$prefixName-a64" else prefixName
        val prefixHost = resolver.prefixDir(name)
        migrateLegacyPrefix(prefixHost)
        val backend = if (useHangover) "arm64" else "x64"
        val backendMarker = File(prefixHost, ".wine-backend")
        val log = teeLog(name, onLog)
        if (File(prefixHost, "drive_c").isDirectory) {
            val existing = runCatching { backendMarker.readText().trim() }.getOrDefault("")
            // Igual que 0.2.8: si el prefijo lo creó este backend, se reutiliza.
            if (existing == backend) return 0
            // Prefijo de OTRO backend: NO borrar datos del usuario.
            // Es más seguro avisar y evitar la preparación que destruir drive_c.
            if (existing.isNotEmpty()) {
                log("[WINEBOOT] backend $existing incompatible con $backend; " +
                    "se preserva el prefijo sin modificar. Selecciona un backend compatible.")
                return -7
            }
            // Marcador AUSENTE = boot anterior interrumpido: NO se borra (borrar
            // aquí dejaba el prefijo vacío en cada reintento) y se reintenta
            // `wineboot` encima, que ahora puede continuar y terminar.
        }
        prefixHost.mkdirs()
        ensureBox64CacheDirs(prefixHost)
        ensureFexConfig(prefixHost)
        ensureWinlatorCompatPaths()
        // Igual que 0.2.8: el syswow64 se puebla ANTES de wineboot. Wine lo
        // necesita para el kernel32 de 32 bits durante la inicialización WoW64.
        ensureSyswow64(prefixHost, log)
        if (!useHangover) r.box64?.let { log(describeBinary("box64", it)) }
        val loader = if (useHangover) r.hangoverWine!! else r.wine64!!
        log(describeBinary("wine", loader))
        log(describeNls())
        describeWineLibs().forEach { log(it) }
        val cmd = prootBase(name, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
            if (!useHangover) {
                (r.box64 ?: r.fex)?.let { add(innerPathOf(it)) }
            }
            add(innerPathOf(loader))
            add("wineboot")
            add("-i")
        }
        // wineboot bajo box64 puede tardar minutos; se acota para distinguir
        // "lento" de "colgado" (p. ej. el rundll32 setupapi de wine.inf).
        val timeout = WINEBOOT_TIMEOUT_MS
        log("[WINEBOOT] iniciando wineboot -i (máx ${timeout / 1000}s)…")
        val code = runner.run(cmd, envFor(null), timeoutMillis = timeout, onLine = log)
        if (code == -1) {
            log("[WINEBOOT] TIMEOUT tras ${timeout / 1000}s: wineboot no terminó (colgado).")
            runCatching { killRuntimeLeftovers() }
        }
        if (code == 0) runCatching { backendMarker.writeText(backend) }
        return code
    }

    /**
     * Arranca **solo Wine** (escritorio vacío, sin juego) para depurar la
     * entrada (ratón/teclado). Equivale a `wine explorer /desktop=shell,WxH`.
     */
    suspend fun runWineDesktop(
        displayConfig: DisplayConfig? = null,
        onLog: (String) -> Unit = {},
    ): Int {
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }
        val r = resolvedOrThrow()
        val prefix = "winlator"
        val log = teeLog("wine-desktop", onLog)
        createPrefix(prefix, is64Bit = true, onLog = onLog)
        runCatching { ensureOverlays(prefix, onLog) }
        if (startAudio()) log("[AUDIO] PulseAudio listo (AAudio)")
        val desktop = displayConfig?.let { "${it.width}x${it.height}" } ?: "1280x720"
        // Intento sin PRoot (más rápido): preflight `wine --version`. Si falla,
        // se usa el camino clásico con PRoot.
        val fast = fastPreflight(log)
        val cmd = if (fast) {
            val rootfs = resolver.rootfsDir.absolutePath
            fastCommand(
                listOf("$rootfs/opt/wine/bin/wine", "explorer", "/desktop=shell,$desktop"),
            )
        } else {
            prootBase(prefix, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
                add(innerPathOf(r.box64!!))
                add(innerPathOf(r.wine64 ?: r.hangoverWine!!))
                add("explorer")
                add("/desktop=shell,$desktop")
            }
        }
        log("[WINE] escritorio de prueba: $desktop" + if (fast) " (sin PRoot)" else " (PRoot)")
        val env = if (fast) fastEnv(prefix, envFor(null).toMutableMap()) else envFor(null)
        return runner.run(cmd, env, onLine = log)
    }

    // ------------------------------------------------------------------
    //  Lanzamiento sin PRoot (modo rápido)
    //
    //  Igual que Winlator 11: `box64 wine …` directo, sin ptrace. El loader
    //  arm64 del rootfs ejecuta box64 (su PT_INTERP apunta a /lib, que solo
    //  existe dentro del contenedor) y Wine recibe WINEDATADIR/WINEDLLPATH/
    //  WINELOADER/WINESERVER con las rutas reales del rootfs en el host.
    // ------------------------------------------------------------------

    @Volatile
    private var fastPreflightResult: Pair<String, Boolean>? = null

    // Only runtime metadata is cached; NEVER credentials or Steam session data.
    // A negative fast-path result expires after 12 hours; changed binaries
    // invalidate either result immediately on the next check.
    private fun fastPreflightFingerprint(): String? {
        val native = resolver.nativeBinary("libbox64bionic.so") ?: return null
        val root = resolver.rootfsDir
        val files = listOf(
            native,
            File(root, "opt/wine/bin/wine"),
            File(root, "opt/wine/lib/wine/x86_64-unix/ntdll.so"),
            resolver.wineAndroidMarkerFile(),
            resolver.wlRootfsMarkerFile(),
        )
        if (files.take(2).any { !it.isFile }) return null
        return files.joinToString("|") { file ->
            "${file.absolutePath}:${file.length()}:${file.lastModified()}"
        }
    }

    private fun readFastPreflightCache(fingerprint: String): Boolean? = runCatching {
        val file = File(resolver.runtimeDir, ".fast-preflight.cache")
        val parts = file.readText().lines()
        if (parts.size < 3 || parts[0] != fingerprint) return@runCatching null
        val last = parts[2].toLongOrNull() ?: return@runCatching null
        val age = System.currentTimeMillis() - last
        val ttlMs = if (parts[1] == "true") 3 * 86_400_000L else 12 * 3_600_000L
        if (age < 0 || age > ttlMs) return@runCatching null
        when (parts[1]) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }.getOrNull()

    private fun writeFastPreflightCache(fingerprint: String, supported: Boolean) {
        runCatching {
            File(resolver.runtimeDir, ".fast-preflight.cache").apply {
                parentFile?.mkdirs()
                writeText("$fingerprint\n$supported\n${System.currentTimeMillis()}\n")
            }
        }
    }

    /** Probe once during runtime setup; launch uses the same cached result. */
    suspend fun prepareFastLaunch(onLog: (String) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) { fastPreflight(onLog) }

    /** ¿Están todos los binarios para intentar el arranque sin PRoot? */
    private fun fastLaunchReady(): Boolean {
        // El único ejecutable permitido por SELinux (targetSdk 36) es el de
        // nativeLibraryDir. Hace falta un box64 **Bionic** (NDK) ahí.
        val native = resolver.nativeBinary("libbox64bionic.so") ?: return false
        if (!native.isFile || !isBionicElf(native)) return false
        val rootfs = resolver.rootfsDir
        return resolver.rootfsUsable() &&
            File(rootfs, "opt/wine/bin/wine").isFile &&
            File(rootfs, "opt/wine/share/wine").isDirectory
    }

    /** ELF Android/Bionic (PT_INTERP = /system/bin/linker64). */
    private fun isBionicElf(file: File): Boolean = runCatching {
        val head = ByteArray(4096)
        file.inputStream().use { it.read(head) }
        String(head, Charsets.ISO_8859_1).contains("linker64")
    }.getOrDefault(false)

    private fun fastLibs(): String {
        val rootfs = resolver.rootfsDir.absolutePath
        return listOf("lib", "usr/lib", "lib/aarch64-linux-gnu", "usr/lib/aarch64-linux-gnu")
            .joinToString(":") { "$rootfs/$it" }
    }

    /** Entorno para Wine sin PRoot: todas las rutas son las reales del host. */
    private fun fastEnv(prefixName: String, base: MutableMap<String, String>): MutableMap<String, String> {
        val rootfs = resolver.rootfsDir.absolutePath
        val tmp = File(resolver.runtimeDir, "tmp").absolutePath
        val prefix = resolver.prefixDir(prefixName).absolutePath
        base["WINEPREFIX"] = prefix
        base["WINEDATADIR"] = "$rootfs/opt/wine/share/wine"
        base["WINEDLLPATH"] = "$rootfs/opt/wine/lib/wine"
        base["WINELOADER"] = "$rootfs/opt/wine/bin/wine"
        base["WINESERVER"] = "$rootfs/opt/wine/bin/wineserver"
        base["HOME"] = "$rootfs/home/xuser"
        base["TMPDIR"] = tmp
        base["TMP"] = tmp
        base["TEMP"] = tmp
        base["XDG_RUNTIME_DIR"] = tmp
        base["PATH"] = "$rootfs/opt/wine/bin:$rootfs/usr/local/bin:$rootfs/usr/bin:/system/bin:/system/xbin"
        base["LD_LIBRARY_PATH"] = fastLibs()
        base["BOX64_LD_LIBRARY_PATH"] =
            "$rootfs/lib/x86_64-linux-gnu:$rootfs/usr/lib/x86_64-linux-gnu:$rootfs/opt/wine/lib/wine/x86_64-unix"
        base["PULSE_SERVER"] = "unix:$tmp/.sound/PS0"
        base["MESA_SHADER_CACHE_PATH"] = resolver.shaderCacheHost.absolutePath
        base["DXVK_STATE_PATH"] = File(prefix, ".dxvk-state").absolutePath
        base["ANDROID_SYSVSHM_SERVER"] = "$tmp/shm"
        listOf(
            "PROOT_TMP_DIR", "PROOT_LOADER", "PROOT_LOADER_32",
            "PROOT_LNK_ALLOW", "PROOT_NO_SECCOMP", "PROOT_SHM",
        ).forEach { base.remove(it) }
        return base
    }

    /** `libbox64bionic.so` (Bionic) → <invocación>, sin PRoot ni loader. */
    private fun fastCommand(invocation: List<String>): MutableList<String> {
        val box64 = resolver.nativeBinary("libbox64bionic.so")
            ?: throw RuntimeKitException("Falta libbox64bionic.so (Bionic)")
        return mutableListOf(box64.absolutePath).apply { addAll(invocation) }
    }

    /**
     * Comprueba una vez por proceso que Wine arranca sin PRoot (`--version`,
     * no necesita X). Si falla, se usa PRoot como siempre.
     */
    private suspend fun fastPreflight(log: (String) -> Unit): Boolean =
        fastPreflightMutex.withLock {
            val fingerprint = fastPreflightFingerprint() ?: return@withLock false
            fastPreflightResult?.takeIf { it.first == fingerprint }?.let {
                return@withLock it.second
            }
            if (!fastLaunchReady()) {
                fastPreflightResult = fingerprint to false
                return@withLock false
            }
            readFastPreflightCache(fingerprint)?.let { cached ->
                fastPreflightResult = fingerprint to cached
                log("[FAST] Resultado reutilizado para el runtime actual: $cached")
                return@withLock cached
            }
            val rootfs = resolver.rootfsDir.absolutePath
            val env = fastEnv(RuntimeResolver.SHARED_PREFIX_NAME, envFor(null).toMutableMap())

            suspend fun step(name: String, cmd: List<String>): Int {
                val out = StringBuilder()
                val code = runCatching {
                    runner.run(cmd, env, timeoutMillis = 45_000) {
                        line -> out.appendLine(line)
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    log("[FAST] $name excepción: ${e.javaClass.simpleName}")
                }.getOrDefault(-999)
                log("[FAST] $name -> $code")
                return code
            }

            // No cache a successful fast path unless BOTH commands succeed.
            val supported =
                step("box64 --version", fastCommand(listOf("--version"))) == 0 &&
                step(
                    "wine --version",
                    fastCommand(listOf("$rootfs/opt/wine/bin/wine", "--version")),
                ) == 0
            fastPreflightResult = fingerprint to supported
            writeFastPreflightCache(fingerprint, supported)
            supported
        }

    /**
     * Aplica ediciones de registro con `wine reg import` sobre un fichero .reg
     * generado de [edits] y depositado en el prefijo.
     */
    suspend fun importRegistry(
        prefixName: String,
        edits: List<RegistryEdit>,
        onLog: (String) -> Unit = {},
    ): Int {
        if (edits.isEmpty()) return 0
        val r = resolvedOrThrow()
        val log = teeLog(prefixName, onLog)
        val prefixHost = resolver.prefixDir(prefixName)
        prefixHost.mkdirs()
        val regFile = File(prefixHost, "registry-import.reg")
        regFile.writeText(WineRegistry.toRegImportFile(edits))
        val cmd = prootBase(prefixName, emptyList(), "/prefix").apply {
            add(innerPathOf(r.box64!!))
            add(innerPathOf(r.wine64 ?: r.hangoverWine!!))
            add("reg"); add("import"); add("/prefix/registry-import.reg")
        }
        return runner.run(cmd, envFor(null), onLine = log)
    }

    /**
     * Copia las DLL de DXVK/VKD3D instalados (dxvk: carpetas x64/x86 del motor,
     * vkd3d: dlls de raíz) al prefijo. Marca el prefijo para no repetir.
     */
    suspend fun ensureOverlays(prefixName: String, onLog: (String) -> Unit = {}) {
        val prefixHost = resolver.prefixDir(prefixName)
        val dxvk = runCatching { resolver.pick(RuntimeResolver.dxvkKind)?.version }.getOrNull()
        val vkd3d = runCatching { resolver.pick(RuntimeResolver.vkd3dKind)?.version }.getOrNull()
        // El sello incluye las versiones: si se instala DXVK/VKD3D después de la
        // primera copia, el marcador cambia y se vuelven a copiar las DLL.
        val stamp = "dxvk=$dxvk;vkd3d=$vkd3d"
        val marker = File(prefixHost, ".overlays-installed")
        if (marker.exists() && runCatching { marker.readText() }.getOrDefault("") == stamp) return
        val copied = installOverlays(prefixName, onLog)
        // Si hay motores activos pero no se copió ninguna DLL, NO se sella: así el
        // siguiente arranque lo reintenta en vez de quedarse con DXVK a medias.
        if ((dxvk != null || vkd3d != null) && copied == 0) {
            onLog("[OVERLAY] No se copió ninguna DLL; no se marca como aplicado (se reintentará).")
            return
        }
        marker.writeText(stamp)
    }

    suspend fun installOverlays(prefixName: String, onLog: (String) -> Unit = {}): Int {
        val log = teeLog(prefixName, onLog)
        val prefixHost = resolver.prefixDir(prefixName)
        val sys32 = File(prefixHost, "drive_c/windows/system32")
        val sysWow = File(prefixHost, "drive_c/windows/syswow64")
        sys32.mkdirs(); sysWow.mkdirs()

        var copied = 0
        for (kind in listOf(RuntimeResolver.dxvkKind, RuntimeResolver.vkd3dKind)) {
            val version = resolver.pick(kind) ?: continue
            val dir = resolver.engineInstallDir(kind, version.version)
            val x64 = mutableListOf<File>()
            val x86 = mutableListOf<File>()
            collectDllDirs(dir, depth = 5, x64 = x64, x86 = x86)
            x64.forEach { dllDir ->
                dllDir.listFiles { f -> f.name.endsWith(".dll") }?.forEach { f ->
                    f.copyTo(File(sys32, f.name), overwrite = true)
                    copied++
                }
            }
            x86.forEach { dllDir ->
                dllDir.listFiles { f -> f.name.endsWith(".dll") }?.forEach { f ->
                    f.copyTo(File(sysWow, f.name), overwrite = true)
                    copied++
                }
            }
            log("Overlays [$kind] copiados ($copied DLLs)")
        }
        return copied
    }

    /** Diagnósticos de Vulkan/OpenGL disponibles dentro del RootFS arm64. */
    fun gpuProbeToolsInstalled(): Boolean {
        // glxinfo en Ubuntu puede ser un symlink a glxinfo.aarch64-linux-gnu.
        // Un symlink absoluto resuelto desde Android podría parecer inexistente,
        // aunque dentro de PRoot sí funcione. La comprobación definitiva de
        // ejecutabilidad se realiza al ejecutar el sondeo en el guest.
        val root = resolver.rootfsDir
        fun present(name: String): Boolean {
            val path = File(root, "usr/bin/$name")
            return path.isFile || runCatching {
                java.nio.file.Files.isSymbolicLink(path.toPath())
            }.getOrDefault(false)
        }
        return present("vulkaninfo") && present("glxinfo")
    }

    /** Comprueba permisos/rutas como el juego los verá DENTRO de PRoot. */
    private suspend fun gpuProbeToolsRunnableInGuest(): Boolean {
        if (!resolver.rootfsUsable() || !resolver.prootUsable()) return false
        val env = envFor(null).toMutableMap().apply {
            put("PATH", "/usr/local/bin:/usr/bin:/bin")
            remove("LD_PRELOAD")
        }
        for (name in listOf("vulkaninfo", "glxinfo")) {
            val command = prootBase("system-setup", emptyList(), "/").apply {
                add("/usr/bin/test")
                add("-x")
                add("/usr/bin/$name")
            }
            val code = try {
                runner.run(command, env, timeoutMillis = 8_000)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
            if (code != 0) return false
        }
        return true
    }

    /**
     * Actualiza SOLO los diagnósticos GPU de una instalación ya existente.
     *
     * Al actualizar desde una versión anterior, el RootFS puede haber sido
     * instalado antes de añadir vulkan-tools y mesa-utils al plan general.
     * Este método NO reinstala Wine, RootFS, depots ni prefijos del usuario.
     *
     * No convierte un dispositivo por software en GPU: después de instalar,
     * requireHardwareGpu() mantiene su comprobación estricta de hardware.
     */
    suspend fun prepareGpuProbeTools(onLog: (String) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            gpuProbeSetupMutex.withLock {
                val log = teeLog("gpu-probe-setup", onLog)
                if (gpuProbeToolsInstalled() && gpuProbeToolsRunnableInGuest()) {
                    log("[GPU] vulkaninfo y glxinfo ya funcionan dentro del runtime.")
                    return@withLock true
                }
                val root = resolver.rootfsDir
                if (!resolver.rootfsUsable() || !resolver.prootUsable() ||
                    !File(root, "usr/bin/apt-get").isFile
                ) {
                    log("[GPU] RootFS/PRoot/APT incompleto. Primero prepara el kit.")
                    return@withLock false
                }
                // No borra los bloqueos de dpkg ni modifica repositorios:
                // una instalación simultánea debe terminar antes de reintentar.
                val env = envFor(null).toMutableMap().apply {
                    put("DEBIAN_FRONTEND", "noninteractive")
                    put("HOME", "/root")
                    put("PATH", "/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin")
                    remove("LD_PRELOAD")
                }
                suspend fun apt(args: List<String>, description: String): Int {
                    log("[GPU] $description")
                    val cmd = prootBase("system-setup", emptyList(), "/").apply {
                        addAll(args)
                    }
                    return runner.run(
                        cmd, env, timeoutMillis = 240_000,
                        onLine = log,
                    )
                }
                val packages = listOf(
                    "apt-get", "install", "-y", "--no-install-recommends",
                    "vulkan-tools", "mesa-utils",
                )
                var result = apt(packages, "Instalando herramientas de diagnóstico…")
                if (result != 0) {
                    log("[GPU] APT devolvió $result. Actualizando índices y reintentando una vez.")
                    val refresh = apt(listOf("apt-get", "update"), "Actualizando repositorios…")
                    if (refresh != 0) {
                        log("[GPU] No se pudo actualizar APT (código $refresh).")
                        return@withLock false
                    }
                    result = apt(packages, "Reintentando herramientas de GPU…")
                }
                val ready = result == 0 && gpuProbeToolsRunnableInGuest()
                log(
                    if (ready) "[GPU] Herramientas preparadas. Ya puedes probar el juego."
                    else "[GPU] Falló la preparación o faltan ejecutables (código $result)."
                )
                ready
            }
        }

    /**
     * Prepara el RootFS instalando las dependencias críticas de Wine x86_64:
     * multiarch (amd64), libc6:amd64 y wine64. Requiere conexión a internet.
     */
    /**
     * Configuración completa del sistema (Master Setup):
     * 1. Multiarch amd64
     * 2. Apt Update
     * 3. Apt Upgrade (Sistema base)
     * 4. Instalación de Wine x86_64 y dependencias críticas
     */
    suspend fun setupRootfs(onLog: (String) -> Unit = {}): Int {
        val log = teeLog("system-setup", onLog)
        val firebaseQa = BuildConfig.BUILD_TYPE == "qa" && withContext(Dispatchers.IO) {
            Settings.System.getString(resolver.context.contentResolver, "firebase.test.lab") == "true"
        }

        // Repara bits +x perdidos (el rootfs pudo extraerse sin permisos).
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }

        // Diagnóstico host-side: ¿está completo el RootFS base?
        listOf(
            "bin/sh", "usr/bin/rm", "usr/bin/apt-get", "usr/bin/dpkg",
            "lib/ld-linux-aarch64.so.1", "usr/lib/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/libc.so.6",
        ).forEach { p ->
            val f = File(resolver.rootfsDir, p)
            log("[check] /$p -> ${if (f.exists()) "OK (${f.length()}B)" else "FALTA"}")
        }
        val hasShell = File(resolver.rootfsDir, "bin/sh").exists()
        val hasRm = File(resolver.rootfsDir, "usr/bin/rm").exists()
        if (!hasShell || !hasRm) {
            log("[!] RootFS incompleto: falta /bin/sh o /usr/bin/rm. Reinstala el RootFS (Preparar Todo).")
            return 1
        }

        // 0. Configurar DNS estático y hosts internos directamente en el rootfs (evita binds problemáticos)
        val etcDir = File(resolver.rootfsDir, "etc")
        etcDir.mkdirs()
        File(etcDir, "resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        File(etcDir, "hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        if (firebaseQa) {
            try {
                prepareFirebaseApt(etcDir, log)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("[APT] No se pudo preparar HTTPS desde Android: ${error.message}")
                return 1
            }
        }

        // 1. Limpiar repositorios duplicados y configurar fuentes para Ubuntu Noble (24.04)
        val scheme = if (firebaseQa) "https" else "http"
        val signingKey = if (firebaseQa) " signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg" else ""
        val sourcesFile = File(etcDir, "apt/sources.list")
        val sourcesDir = File(etcDir, "apt/sources.list.d")
        if (resolver.rootfsUsable()) {
            log("Limpiando fuentes de software previas...")
            // Noble usa DEB822 en sources.list.d/ubuntu.sources por defecto, lo borramos para evitar duplicados
            sourcesDir.deleteRecursively()
            sourcesDir.mkdirs()
            
            log("Configurando repositorios multiarch (arm64 + amd64) en Ubuntu Noble...")
            sourcesFile.parentFile?.mkdirs()
            sourcesFile.writeText("""
                # Fuentes oficiales para ARM64 (Host)
                deb [arch=arm64$signingKey] ${scheme}://ports.ubuntu.com/ubuntu-ports noble main restricted universe multiverse
                deb [arch=arm64$signingKey] ${scheme}://ports.ubuntu.com/ubuntu-ports noble-updates main restricted universe multiverse
                deb [arch=arm64$signingKey] ${scheme}://ports.ubuntu.com/ubuntu-ports noble-security main restricted universe multiverse
                
                # Fuentes oficiales para AMD64 (Invitado x86_64)
                deb [arch=amd64$signingKey] ${scheme}://archive.ubuntu.com/ubuntu noble main restricted universe multiverse
                deb [arch=amd64$signingKey] ${scheme}://archive.ubuntu.com/ubuntu noble-updates main restricted universe multiverse
                deb [arch=amd64$signingKey] ${scheme}://archive.ubuntu.com/ubuntu noble-security main restricted universe multiverse
            """.trimIndent())
        }

        // Asegurar que el directorio de trabajo para el setup existe
        resolver.prefixDir("system-setup").mkdirs()

        // Variables para evitar bloqueos interactivos de apt y evitar ruidos de LD_PRELOAD
        val env = envFor(null).toMutableMap().apply {
            put("DEBIAN_FRONTEND", "noninteractive")
            put("HOME", "/root")
        put("PATH", "/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin")

        // FEX-Emu: RootFS x86-64 (extraído) o el propio rootfs como reserva.
        put("FEX_ROOTFS", if (resolver.fexRootfsExtracted()) "/tmp/fex-rootfs" else "/")
            remove("LD_PRELOAD") // No necesario para apt/dpkg dentro del guest, evita errores de ld.so
        }

        // Los bloqueos de dpkg se borran desde el host (no depende de `rm` del guest).
        listOf("var/lib/dpkg/lock", "var/lib/dpkg/lock-frontend").forEach { p ->
            runCatching { File(resolver.rootfsDir, p).delete() }
        }

        val update = if (firebaseQa) listOf("apt-get", "update", "--error-on=any") else listOf("apt-get", "update")
        fun command(args: List<String>): List<String> = prootBase("system-setup", emptyList(), "/").apply {
            if (firebaseQa && args.first() == "apt-get") {
                // Keep a guest-side deadline even when the output pipe stays open and idle.
                val deadline = if (args[1] == "update") "5m" else "15m"
                addAll(listOf(
                    "/usr/bin/timeout", "--verbose", "-k", "10s", deadline,
                    "apt-get", "-o", "Acquire::https::CAInfo=/etc/apt/androidpc-firebase-ca.pem",
                    "-o", "Acquire::https::Timeout=25", "-o", "Acquire::Retries=2", "-o", "Dpkg::Use-Pty=0",
                ))
                addAll(args.drop(1))
            } else addAll(args)
        }
        val firebaseChip = if (firebaseQa) HardwareGpuPolicy.qaAdrenoChip(
            Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.DEVICE, Build.MODEL, interactiveAdb = false,
        ) else null
        val firebaseHost = if (firebaseQa && firebaseChip == null && Build.VERSION.SDK_INT == 34 &&
            Build.MODEL != "Pixel 8") withContext(Dispatchers.IO) { AndroidVulkanProbe.probe() } else null
        val includeXwd = firebaseQa && (firebaseChip == 730 ||
            firebaseHost?.let(::matchesFirebaseTurnip730Reference) == true)
        val firebasePackages = when {
            firebaseQa && (Build.MODEL == "Pixel 8" || firebaseHost?.let(::matchesFirebasePanvkG57Candidate) == true) -> {
                // GTK also brings in the native CUPS library that Box64 tries to load.
                listOf("libdbus-1-3:arm64", "libgstreamer-plugins-base1.0-0:arm64", "libgtk-3-0t64:arm64")
            }
            includeXwd -> listOf("x11-apps:arm64")
            else -> emptyList()
        }
        val steps = listOf(
            listOf("apt-get", "install", "-y", "-f") to "Reparando posibles dependencias rotas...",
            // El Wine de apt (si se instaló antes) deja libs en
            // /usr/lib/x86_64-linux-gnu/wine y stubs como /usr/lib/wine/wineserver
            // (382 B) que se mezclan con el Wine 11 del kit y rompen la carga de
            // DLLs (msvcrt). Se eliminan: el kit aporta /usr/bin/wine y /usr/lib/wine.
            listOf(
                "sh", "-c",
                "rm -rf /usr/lib/x86_64-linux-gnu/wine /usr/lib/wine/wineserver " +
                    "/usr/lib/wine/wineserver64 /usr/lib/wine/wine64 /usr/lib/wine/wineapploader"
            ) to "Quitando restos del Wine del sistema...",
            listOf("sh", "-c", "if [ -d /lib64 ] && [ ! -L /lib64 ]; then if [ -z \"$(ls -A /lib64)\" ]; then rm -rf /lib64; fi; fi") to "Limpiando /lib64 si está vacío (evita conflictos de symlinks)...",
            listOf("sh", "-c", "if [ -d /usr/lib64 ] && [ ! -L /usr/lib64 ]; then if [ -z \"$(ls -A /usr/lib64)\" ]; then rm -rf /usr/lib64; fi; fi") to "Limpiando /usr/lib64 si está vacío...",
            listOf("dpkg", "--add-architecture", "amd64") to "Habilitando soporte para aplicaciones x86_64...",
            update to "Actualizando catálogos de software (Ubuntu)...",
            // SALTADO: apt-get upgrade (causa Permission denied en enlaces duros de paquetes core en PRoot)
            (listOf("apt-get", "install", "-y", "--no-install-recommends",
                "-o", "Dpkg::Options::=--force-confold", "-o", "Dpkg::Options::=--force-confdef",
                "libc6:amd64", "libvulkan1:amd64",
                "libx11-6:amd64", "libxext6:amd64", "libxinerama1:amd64", "libxcursor1:amd64",
                "libx11-6:amd64", "libxext6:amd64", "libxinerama1:amd64", "libxcursor1:amd64",
                "libxrandr2:amd64", "libxi6:amd64", "libxcomposite1:amd64", "libxfixes3:amd64",
                "libxrender1:amd64", "libxxf86vm1:amd64", "libfreetype6:amd64", "libfontconfig1:amd64",
                "libgl1:amd64", "libegl1:amd64", "libgbm1:amd64", "xauth", "x11-utils",
                // Audio de Wine (mmdevapi dlopen-ea libpulse/libasound) y dbus.
                "libpulse0:amd64", "libasound2t64:amd64", "libdbus-1-3:amd64",
                // Steam y otros launchers requieren TLS para actualizarse.
                "libgnutls30t64:amd64", "ca-certificates",
                // Librerías NATIVAS arm64 para el Wine arm64 de Hangover (X11, GL/EGL,
                // Vulkan y Mesa para render, incl. drivers de software/DRI).
                "libx11-6", "libxext6", "libxinerama1", "libxcursor1", "libxrandr2",
                "libxi6", "libxcomposite1", "libxfixes3", "libxrender1", "libxxf86vm1",
                "libxkbcommon0", "libegl1", "libgles2", "libgl1", "libglx-mesa0",
                "libgl1-mesa-dri", "libgbm1", "libvulkan1", "mesa-vulkan-drivers",
                "libfreetype6", "libfontconfig1", "squashfs-tools",
                // Diagnóstico obligatorio de GPU en el invitado (antes de Wine).
                // Vulkan/OpenGL no se consideran acelerados sin una prueba real.
                "vulkan-tools", "mesa-utils",
                // NO se instala el paquete `xvfb`: `/usr/bin/Xvfb` es un bind de
                // PRoot (nuestro libxvfb.so) y dpkg falla al intentar reemplazarlo
                // ("unable to make backup link ... Operation not permitted").
                // PERO sí sus dependencias: el Xvfb nativo enlaza con
                // libunwind.so.8 (libunwind8) y usa libxfont2/libfontenc1/libpixman.
                "xserver-common", "libunwind8", "libxfont2", "libfontenc1", "libpixman-1-0") + firebasePackages)
                to "Instalando librerías gráficas (x86_64 y arm64), Vulkan/Mesa, servidor X y utilidades..."
        )

        for ((args, msg) in steps) {
            log("\n\n[PASO] $msg")
            log("Comando: ${args.joinToString(" ")}")
            val cmd = command(args)
            var res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
            if (firebaseQa && args.first() == "apt-get" && (res == 124 || res == 137)) {
                val reason = if (res == 124) "se agotó el tiempo" else "el proceso recibió SIGKILL"
                log("[APT] Falló ${args[1]}: $reason (código $res).")
                return res
            }

            // Refresco + reintento único para instalaciones de apt: es el fallo típico
            // cuando el índice de arm64 (ports.ubuntu.com) no cargó y saltan
            // "Unable to locate package libxfont2 / libfontenc1 / libpixman-1-0".
            if (res != 0 && args.size > 1 && args[0] == "apt-get" && args[1] == "install") {
                log("\n[!] La instalación falló; refrescando catálogos y reintentando una vez…")
                val refresh = runCatching { runner.run(command(update), env, timeoutMillis = -1, onLine = log) }
                    .onFailure { if (it is CancellationException) throw it }
                if (firebaseQa) {
                    val code = refresh.getOrThrow()
                    if (code != 0) {
                        log("[APT] El refresco de índices de Ubuntu falló (código $code).")
                        return code
                    }
                }
                res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
            }

            if (res != 0 && (args[1] != "update" || firebaseQa)) {
                log("\n[!] ERROR CRÍTICO en el paso: $msg (Código $res)")
                if (!firebaseQa) {
                    log("[i] Si el error es «Unable to locate package», revisa la conexión al repositorio arm64 (ports.ubuntu.com).")
                }
                return res
            }
        }
        return 0
    }

    private suspend fun prepareFirebaseApt(etcDir: File, log: (String) -> Unit) = withContext(Dispatchers.IO) {
        val hosts = listOf("ports.ubuntu.com", "archive.ubuntu.com").flatMap { host ->
            try {
                InetAddress.getAllByName(host).map { "${it.hostAddress} $host" }
            } catch (error: java.net.UnknownHostException) {
                throw java.io.IOException("DNS de Android no pudo resolver $host", error)
            }
        }
        File(etcDir, "hosts").appendText(hosts.joinToString("\n", postfix = "\n"))

        // A fresh Ubuntu Base needs a trust bundle to install ca-certificates through HTTPS.
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(null as KeyStore?)
        val certificates = trust.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.asList() }
        check(certificates.isNotEmpty()) { "Android no devolvió certificados de confianza." }
        val pem = Base64.getMimeEncoder(64, byteArrayOf(10))
        val bundle = File(etcDir, "apt/androidpc-firebase-ca.pem")
        bundle.parentFile?.mkdirs()
        bundle.bufferedWriter().use { out ->
            certificates.forEach { certificate ->
                out.appendLine("-----BEGIN CERTIFICATE-----")
                out.appendLine(pem.encodeToString(certificate.encoded))
                out.appendLine("-----END CERTIFICATE-----")
            }
        }
        log("[APT] Ubuntu Noble por HTTPS. DNS resuelto por Android y certificados de confianza disponibles.")
    }

    /**
     * Compila Box86 directamente dentro del RootFS.
     * Requiere internet para descargar el código fuente y las herramientas de compilación.
     */
    suspend fun compileBox86(onLog: (String) -> Unit = {}): Int {
        val log = teeLog("box86-compile", onLog)
        val env = envFor(null).toMutableMap().apply {
            put("DEBIAN_FRONTEND", "noninteractive")
            remove("LD_PRELOAD")
        }

        val steps = listOf(
            listOf("apt-get", "update") to "Actualizando catálogos...",
            listOf("dpkg", "--add-architecture", "armhf") to "Habilitando arquitectura armhf (necesaria para box86)...",
            listOf("apt-get", "update") to "Actualizando con soporte armhf...",
            listOf("apt-get", "install", "-y", "git", "cmake", "build-essential", "python3", "libx11-6:armhf") to "Instalando herramientas de compilación y dependencias armhf...",
            listOf("sh", "-c", "cd /tmp && rm -rf box86 && git clone --depth 1 https://github.com/ptitseb/box86") to "Clonando repositorio oficial de Box86...",
            listOf("sh", "-c", "cd /tmp/box86 && mkdir -p build && cd build && cmake .. -DARM_DYNAREC=ON -DCMAKE_BUILD_TYPE=RelWithDebInfo && make -j$(nproc)") to "Compilando Box86 (esto puede tardar unos minutos)...",
            listOf("sh", "-c", "cd /tmp/box86/build && make install") to "Instalando Box86 en el sistema...",
            listOf("sh", "-c", "cp /usr/local/bin/box86 /usr/bin/box86") to "Finalizando instalación..."
        )

        for ((args, msg) in steps) {
            log("\n\n[COMPILACIÓN] $msg")
            val cmd = prootBase("system-setup", emptyList(), "/").apply { addAll(args) }
            val res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
            if (res != 0 && args[1] != "update") return res
        }

        // Marcar versión instalada manualmente
        runCatching {
            File(resolver.runtimeDir, "box86.version").writeText("source-build-" + System.currentTimeMillis())
        }

        log("\n\n[✓] BOX86 COMPILADO E INSTALADO CORRECTAMENTE")
        return 0
    }

    /**
     * Compila **Box64 desde la rama `main`** (más reciente que el v0.4.4 del
     * kit, que revienta al ejecutar Wine x86_64 con `signal 11`) y lo instala en
     * `/usr/bin/box64` (guardando el original como `box64.kit`).
     */
    suspend fun compileBox64(onLog: (String) -> Unit = {}): Int {
        val log = teeLog("box64-compile", onLog)
        val env = envFor(null).toMutableMap().apply {
            put("DEBIAN_FRONTEND", "noninteractive")
            remove("LD_PRELOAD")
        }
        val steps = listOf(
            listOf("apt-get", "update") to "Actualizando catálogos...",
            listOf("apt-get", "install", "-y", "git", "cmake", "build-essential", "python3") to "Instalando herramientas de compilación...",
            listOf("sh", "-c", "cd /tmp && rm -rf box64 && git clone --depth 1 https://github.com/ptitSeb/box64") to "Clonando Box64 (main)...",
            listOf("sh", "-c", "cd /tmp/box64 && mkdir -p build && cd build && cmake .. -DARM_DYNAREC=ON -DCMAKE_BUILD_TYPE=RelWithDebInfo && make -j$(nproc)") to "Compilando Box64 (puede tardar unos minutos)...",
            listOf("sh", "-c", "[ -f /usr/bin/box64.kit ] || cp /usr/bin/box64 /usr/bin/box64.kit; cp /tmp/box64/build/box64 /usr/bin/box64 && chmod 755 /usr/bin/box64") to "Instalando Box64 en /usr/bin...",
        )
        for ((args, msg) in steps) {
            log("\n\n[BOX64] $msg")
            val cmd = prootBase("system-setup", emptyList(), "/").apply { addAll(args) }
            val res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
            if (res != 0 && args[1] != "update") return res
        }
        log("\n\n[✓] BOX64 COMPILADO E INSTALADO (main)")
        return 0
    }

    /**
     * Lanza el ejecutable [exeHost] con `box64 wine64 /game/<nombre>`.
     * Devuelve el código de salida de Wine (espera indefinida).
     */
    suspend fun runGame(
        prefixName: String,
        exeHost: File,
        args: List<String> = emptyList(),
        profile: GameProfileEntity? = null,
        is64Bit: Boolean = true,
        dllOverrides: List<String> = emptyList(),
        displayConfig: DisplayConfig? = null,
        onLog: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        runGameOnIo(prefixName, exeHost, args, profile, is64Bit, dllOverrides, displayConfig, onLog)
    }

    /** Staged PanVK is only available to explicitly requested tests. */
    fun stagedPanvkId(): String? = PanvkDriverSandbox(resolver).stagedId()?.take(12)
    fun activePanvkId(): String? = PanvkDriverSandbox(resolver).activeId()?.take(12)

    suspend fun importPanvkCandidate(uri: android.net.Uri): String {
        val candidate = PanvkDriverSandbox(resolver).importFrom(uri)
        return candidate.sha256.take(12)
    }

    fun disablePanvkCandidate() {
        PanvkDriverSandbox(resolver).clearActivation()
    }

    /**
     * Manually initiated experimental test of a glibc PanVK candidate.
     * The candidate is used only by this process after explicit UI consent.
     */
    suspend fun testStagedPanvk(withDxvk: Boolean = false, onLog: (String) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            val log = teeLog("panvk-probe", onLog)
            val gpu = DeviceDetector(resolver.context).detect().gpu
            if (gpu?.family != GpuFamily.MALI) {
                log("[PANVK] No es una GPU Mali, no se ejecutará el candidato.")
                return@withContext false
            }
            val sandbox = PanvkDriverSandbox(resolver)
            val candidate = sandbox.staged()
            if (candidate == null || !resolver.rootfsUsable() || !resolver.prootUsable()) {
                log("[PANVK] Falta el controlador glibc importado o el runtime PRoot.")
                return@withContext false
            }
            val env = envFor(null).toMutableMap().apply {
                keys.removeAll { it.startsWith("VK_") }
                remove("LD_PRELOAD")
                // Enumerate headless; the X11 smoke test sets its own display.
                remove("DISPLAY")
                remove("WAYLAND_DISPLAY")
                put("VK_ICD_FILENAMES", candidate.manifest)
                put("VK_LOADER_LAYERS_DISABLE", "*")
                put("LIBGL_ALWAYS_SOFTWARE", "0")
                put("MESA_SHADER_CACHE_DISABLE", "true")
            }
            val guestLibrary = candidate.manifest.substringBeforeLast('/') + "/libvulkan_panfrost.so"
            val dependencyDir = candidate.guestDependencyDir
            val (linkCode, linkOutput) = panvkProbeCommand(
                listOf("/lib/ld-linux-aarch64.so.1", "--list", guestLibrary), env, dependencyDir,
            )
            if (linkCode != 0) {
                val error = linkOutput.lineSequence().filter {
                    it.contains("error", ignoreCase = true) || it.contains("not found", ignoreCase = true)
                }.distinct().take(3).joinToString(" | ").take(450)
                log("[PANVK] RECHAZADO: dependencias glibc (exit=$linkCode). $error")
                return@withContext false
            }
            log("[PANVK] Dependencias glibc resueltas (SHA ${candidate.sha256.take(12)}).")

            val (code, output) = panvkProbeCommand(
                listOf("/usr/bin/vulkaninfo", "--summary"), env, dependencyDir,
            )
            val detected = HardwareGpuPolicy.vulkan(output, code, requirePanvk = true)
            if (detected == null) {
                log("[PANVK] RECHAZADO: " + HardwareGpuPolicy.failureSummary(
                    HardwareGraphicsApi.VULKAN, output, code,
                ))
                return@withContext false
            }
            log("[PANVK] GPU física enumerada en PRoot: ${detected.deviceName}.")
            val smoke = if (withDxvk) resolveDxvkTools(log) ?: return@withContext false else null
            if (smoke != null) {
                return@withContext verifyDxvkPresentation(detected, env, dependencyDir, smoke, log)
            }
            val (wsiCode, wsiOutput) = probePanvkX11(env, dependencyDir, null, log)
            if (wsiCode != 0 || wsiOutput.lineSequence().none { it == "PANVK_X11_FRAME_CHANGED" }) {
                log("[PANVK] RECHAZADO: presentación X11 (exit=$wsiCode). ${probeFailure(wsiOutput)}")
                return@withContext false
            }
            log("[PANVK] vkcube terminó y se observaron píxeles nuevos en Xvfb. Falta validar DXVK.")
            true
        }

    /** Exercises D3D11 in QA, optionally pinning an isolated ICD for the test device. */
    internal suspend fun testGuestDxvk(
        openDriverAsset: ((String) -> InputStream)? = null,
        interactiveAdb: Boolean = false,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        check(BuildConfig.BUILD_TYPE == "qa")
        check(!interactiveAdb || openDriverAsset != null)
        val turnip = resolver.pick(RuntimeResolver.turnipKind)?.version ?: "ninguno"
        val mesa = resolver.pick(RuntimeResolver.mesaKind)?.version ?: "ninguno"
        val defaultPanvk = prefersDefaultPanvk(true, "DXVK")
        onLog("[GPU-PATH] Motores activos: Turnip=$turnip; Mesa=$mesa; PanVK del APK=$defaultPanvk")
        inspectGuestGpuPaths(onLog)
        val env = qaGpuProbeEnv()
        if (openDriverAsset != null) {
            val tools = resolveDxvkTools(onLog) ?: return@withContext false
            return@withContext withIsolatedQaGpu(openDriverAsset, env, interactiveAdb, onLog) { gpu, dependencies, panvk ->
                verifyDxvkPresentation(
                    gpu, env, dependencies, tools, onLog, logTag = "[GPU-DIAG]",
                    disableVsync = !panvk, firebasePanvk = panvk,
                )
            }
        }
        val panvk = if (defaultPanvk) {
            PanvkDriverSandbox(resolver, bundled = true).bundledCandidate()
        } else null
        val gpu = if (panvk != null) verifyPanvkGameGpu(panvk, resolve(), requireG72 = true)
            else requireHardwareGpu("system-setup", "DXVK", onLog, vulkanHeadless = true)
        gpu.icdPath?.let { env["VK_ICD_FILENAMES"] = it }
        val tools = resolveDxvkTools(onLog) ?: return@withContext false
        verifyDxvkPresentation(gpu, env, panvk?.guestDependencyDir, tools, onLog)
    }

    private suspend fun qaGpuProbeEnv(): MutableMap<String, String> =
        envFor(null).toMutableMap().apply {
            keys.removeAll { it.startsWith("VK_") }
            remove("LD_PRELOAD")
            remove("DISPLAY")
            remove("WAYLAND_DISPLAY")
            put("LIBGL_ALWAYS_SOFTWARE", "0")
            put("VK_LOADER_LAYERS_DISABLE", "*")
            put("VK_LOADER_DRIVERS_DISABLE", "*lvp*,*lavapipe*,*swrast*")
        }

    private fun matchesFirebaseTurnip730Reference(gpu: AndroidVulkanResult): Boolean = HardwareGpuPolicy.matchesFirebaseTurnip730Host(
        Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull(), gpu,
    )

    private fun matchesFirebasePanvkG57Candidate(gpu: AndroidVulkanResult): Boolean = HardwareGpuPolicy.matchesFirebasePanvkG57Host(
        Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull(), gpu,
    )

    private suspend fun <T> withIsolatedQaGpu(
        openDriverAsset: (String) -> InputStream,
        env: MutableMap<String, String>,
        interactiveAdb: Boolean,
        log: (String) -> Unit,
        run: suspend (VerifiedHardwareGpu, String?, Boolean) -> T,
    ): T {
        if (!interactiveAdb) {
            check(Build.VERSION.SDK_INT == 34 && Settings.System.getString(
                resolver.context.contentResolver, "firebase.test.lab",
            ) == "true")
        }
        val modelChip = HardwareGpuPolicy.qaAdrenoChip(
            Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.DEVICE, Build.MODEL, interactiveAdb,
        )
        val renderer = DeviceDetector(resolver.context).detect().gpu?.renderer.orEmpty()
        val firebaseHost = if (!interactiveAdb && modelChip == null && Build.MODEL != "Pixel 8")
            AndroidVulkanProbe.probe() else null
        val panvkG57 = firebaseHost?.let(::matchesFirebasePanvkG57Candidate) == true
        val panvk = panvkG57 || (!interactiveAdb && Build.MODEL == "Pixel 8" && renderer.contains("Mali-G715", ignoreCase = true))
        val useTurnipReference = firebaseHost?.let(::matchesFirebaseTurnip730Reference) == true
        val adrenoChip = modelChip ?: 730.takeIf { useTurnipReference }
        val turnip = adrenoChip != null && (HardwareGpuPolicy.matchesAdrenoChip(renderer, adrenoChip) ||
            (useTurnipReference && HardwareGpuPolicy.matchesAdrenoChip(renderer, 725)))
        if (!panvk && !turnip) throw WineNotReadyException(
            "Controlador aislado de QA no autorizado para ${Build.MODEL} (${renderer.take(96)}).",
        )
        // /tmp is bound by prootBase. Keep new files outside the installed engine set.
        val tempDir = File(resolver.runtimeDir, "tmp").apply { mkdirs() }
        val scratch = java.nio.file.Files.createTempDirectory(tempDir.toPath(), "qa-icd-").toFile()
        try {
            val guestDir = "/tmp/${scratch.name}"
            val bundled = if (panvk) PanvkDriverSandbox(resolver, bundled = true).bundledCandidate() else null
            val driver: String
            val dependencies: String?
            if (bundled != null) {
                env["VK_ICD_FILENAMES"] = bundled.manifest
                driver = bundled.manifest.substringBeforeLast('/') + "/libvulkan_panfrost.so"
                dependencies = bundled.guestDependencyDir
            } else {
                val files = mapOf(
                    "libvulkan_freedreno.so" to "99c4b55875239d520d8762c2587bb9704aba6c0e3c8b3969050a03024d1c325e",
                    "libxcb-keysyms.so.1" to "07e34962f1358e3eb6abb66b5b90fb6ca4359210e66f484ac7e5d5afc3eab1c9",
                )
                files.forEach { (name, expectedHash) ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val library = File(scratch, name)
                    DigestInputStream(openDriverAsset(name), digest).use { input ->
                        library.outputStream().use { input.copyTo(it) }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    if (hash != expectedHash || PanvkElf.neededLibraries(library) == null) {
                        throw WineNotReadyException("ELF Linux ARM64 de QA inválido: $name.")
                    }
                }
                driver = "$guestDir/libvulkan_freedreno.so"
                dependencies = guestDir
                File(scratch, "turnip_icd.json").writeText(
                    JSONObject().put("file_format_version", "1.0.0").put(
                        "ICD", JSONObject().put("library_path", driver).put("api_version", "1.1.0"),
                    ).toString(),
                )
                env["VK_ICD_FILENAMES"] = "$guestDir/turnip_icd.json"
                // Xvfb receives pixels via Mesa's X11 copy path; rendering is still on the verified GPU.
                env["MESA_VK_WSI_DEBUG"] = "sw"
            }
            val name = if (panvk) "PanVK-kbase del APK" else "DD-Turnip Linux v0.8.0"
            val mode = if (interactiveAdb) "ADB interactivo" else "Firebase"
            log("[GPU-PATH] $mode: $name (ICD aislado) en ${Build.MODEL}.")
            val (linkCode, linkOutput) = panvkProbeCommand(
                listOf("/lib/ld-linux-aarch64.so.1", "--list", driver), env, dependencies, timeoutSeconds = 8,
            )
            if (linkCode != 0) {
                val details = HardwareGpuPolicy.failureSummary(HardwareGraphicsApi.VULKAN, linkOutput, linkCode)
                if (panvkG57) log("[GPU-DIAG] PanVK G57 en PRoot rechazado: dependencias glibc, $details")
                throw WineNotReadyException("$name, dependencias: $details")
            }
            log("[GPU-DIAG] $name: dependencias glibc resueltas.")
            val (code, output) = panvkProbeCommand(
                listOf("/usr/bin/vulkaninfo", "--summary"),
                env + ("VK_LOADER_DEBUG" to "error,warn,driver"), dependencies, timeoutSeconds = 15,
            )
            val detectedGpu = HardwareGpuPolicy.vulkan(output, code, requirePanvk = panvk)
            val gpu = detectedGpu?.takeIf {
                if (panvkG57) HardwareGpuPolicy.matchesFirebasePanvkG57Guest(it)
                else if (panvk) Regex("""\bMali-G715\b""", RegexOption.IGNORE_CASE).containsMatchIn(it.deviceName)
                else if (useTurnipReference) HardwareGpuPolicy.matchesFirebaseTurnip730Guest(it)
                else adrenoChip != null && HardwareGpuPolicy.matchesQaTurnipChip(it, adrenoChip)
            }
            if (gpu == null) {
                val details = HardwareGpuPolicy.failureSummary(HardwareGraphicsApi.VULKAN, output, code)
                if (panvkG57) {
                    val detected = detectedGpu?.let {
                        " | vendor=${it.vulkanVendorId?.toString(16)} device=${it.vulkanDeviceId?.toString(16)} " +
                            "driver=${it.vulkanDriverId}"
                    }.orEmpty()
                    log("[GPU-DIAG] PanVK G57 en PRoot rechazado: vulkaninfo, $details$detected")
                }
                throw WineNotReadyException("$name, vulkaninfo: $details")
            }
            log("[GPU-DIAG] $name: ${gpu.deviceName} verificada en PRoot.")
            if (adrenoChip != null && !HardwareGpuPolicy.matchesAdrenoChip(gpu.deviceName, adrenoChip)) {
                log("[GPU-DIAG] Adreno $adrenoChip identificada por Turnip como ${gpu.deviceName} " +
                    "(chip 0x${gpu.vulkanDeviceId?.toString(16)}).")
            }
            if (panvk) inspectFirebaseWineLibraries(env, dependencies, log)
            return run(gpu.copy(icdPath = env["VK_ICD_FILENAMES"]), dependencies, panvk)
        } finally {
            scratch.deleteRecursively()
        }
    }

    internal suspend fun launchQaDoom64(
        exe: File,
        config: DisplayConfig,
        openDriverAsset: (String) -> InputStream,
        log: (String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        check(BuildConfig.BUILD_TYPE == "qa" && exe.isFile && exe.name.equals("DOOM64_x64.exe", ignoreCase = true))
        withIsolatedQaGpu(openDriverAsset, qaGpuProbeEnv(), interactiveAdb = true, log) { gpu, dependencies, _ ->
            launchGameOnIo(
                "turnip-qa-doom64", exe, true, emptyList(), null, config, log,
                stagedPanvk = null, panvkQa = false, turnipQa = QaTurnip(gpu, checkNotNull(dependencies)),
            )
        }
    }

    private suspend fun inspectFirebaseWineLibraries(
        env: Map<String, String>,
        dependencyDir: String?,
        log: (String) -> Unit,
    ) {
        val script = """
            status=0
            for library do
                path="/usr/lib/aarch64-linux-gnu/${'$'}library"
                if result=${'$'}(/lib/ld-linux-aarch64.so.1 --list "${'$'}path" 2>&1); then
                    printf '%s: OK\n' "${'$'}library"
                else
                    status=1
                    printf '%s: %s\n' "${'$'}library" "${'$'}(printf '%s\n' "${'$'}result" | tail -n 1)"
                fi
            done
            exit "${'$'}status"
        """.trimIndent()
        val (code, output) = panvkProbeCommand(
            listOf(
                "/bin/sh", "-c", script, "wine-libraries",
                "libdbus-1.so.3", "libgstreamer-1.0.so.0", "libgstvideo-1.0.so.0",
                "libgstaudio-1.0.so.0", "libgtk-3.so.0", "libcups.so.2",
            ),
            env + ("LC_ALL" to "C"), dependencyDir, timeoutSeconds = 12,
        )
        val details = output.lineSequence().filter { it.isNotBlank() }.take(6)
            .joinToString(" | ") { RuntimeLog.sanitize(it).take(160) }
        log("[GPU-DIAG] Enlace ARM64 de Wine (exit=$code): $details")
    }

    private suspend fun verifyDxvkPresentation(
        gpu: VerifiedHardwareGpu,
        env: Map<String, String>,
        dependencyDir: String?,
        tools: DxvkSmoke,
        log: (String) -> Unit,
        logTag: String = "[PANVK]",
        disableVsync: Boolean = false,
        firebasePanvk: Boolean = false,
    ): Boolean {
        if (disableVsync) log("$logTag Prueba Xvfb con dxgi.syncInterval = 0.")
        val (code, output) = probePanvkX11(
            env, dependencyDir, tools, log, gpu.deviceName,
            disableVsync = disableVsync, firebasePanvk = firebasePanvk,
            inspectColors = disableVsync && HardwareGpuPolicy.matchesQaTurnipChip(gpu, 730),
        )
        val bootFailure = output.lineSequence().firstOrNull { it.startsWith("PANVK_D3D11_WINEBOOT_FAILED ") }
        if (code == 24 && bootFailure != null) {
            val colors = Regex("\u001B\\[[0-9;]*m")
            val bootLines = output.substringAfter(bootFailure).lineSequence()
                .map { RuntimeLog.sanitize(colors.replace(it, "")) }.filter { it.isNotBlank() }
                .toList()
            log("$logTag Falló la inicialización del prefijo Wine: $bootFailure")
            val box64 = bootLines.filter { it.startsWith("PANVK_WINEBOOT_BOX64 ") }.distinct()
                .joinToString(" | ") { it.removePrefix("PANVK_WINEBOOT_BOX64 ").take(200) }
            if (box64.isNotEmpty()) log("$logTag Bibliotecas Box64: $box64")
            val bootTail = bootLines.filterNot { it.startsWith("PANVK_WINEBOOT_BOX64 ") }
                .takeLast(8).joinToString(" | ") { it.take(110) }
            if (bootTail.isNotEmpty()) log("$logTag Wineboot: $bootTail")
            return false
        }
        val adapter = output.lineSequence().firstOrNull {
            it.startsWith("D3D11_ADAPTER name=") &&
                it.substringAfter("name=").substringBefore(" vendor=").equals(gpu.deviceName, ignoreCase = true)
        }
        val version = output.lineSequence().firstOrNull { Regex("""\bDXVK:\s+v?\d+\.\d+""").containsMatchIn(it) }
        val modes = output.lineSequence().filter { it.contains("Present mode:") }
            .map { it.substringAfter("Present mode:").trim().take(100) }.distinct().take(3).toList()
        val evidence = output.lineSequence().filter {
            it.startsWith("D3D11_READBACK rgb=") || it == "D3D11_PRESENT_OK frames=16" ||
                it == "PANVK_D3D11_PIXELS_OK"
        }.toSet()
        if (version != null) log("$logTag ${version.trim()}")
        if (modes.isNotEmpty()) log("$logTag Modos de presentación Vulkan: ${modes.joinToString(" | ")}")
        if (adapter != null) log("$logTag $adapter")
        evidence.forEach { log("$logTag $it") }
        val window = output.lineSequence().filter { it.startsWith("D3D11_X11_WINDOW ") }
            .take(6).joinToString(" | ") { it.removePrefix("D3D11_X11_WINDOW ").trim() }
        if (window.isNotEmpty()) log("$logTag Ventana X11: $window")
        output.lineSequence().filter { it.startsWith("D3D11_X11_CAPTURE ") }.take(3).forEach {
            log("$logTag Captura X11: ${it.removePrefix("D3D11_X11_CAPTURE ")}")
        }
        if (code != 0 || version == null || adapter == null ||
            !evidence.containsAll(listOf("D3D11_READBACK rgb=#00ff00", "D3D11_READBACK rgb=#ff00ff",
                "D3D11_PRESENT_OK frames=16", "PANVK_D3D11_PIXELS_OK"))
        ) {
            val lastPresent = output.lineSequence().lastOrNull {
                it.startsWith("D3D11_PRESENT_BEGIN ") || it.startsWith("D3D11_PRESENT_RETURN ")
            }
            val graphicsErrors = output.lineSequence().map { it.trim() }.filter {
                it.startsWith("err:") || it.startsWith("warn:") || it.startsWith("(EE)") ||
                    it.contains("VK_ERROR_") || it.contains("X Error", ignoreCase = true)
            }.distinct().take(4).joinToString(" | ") { it.take(180) }
            log("$logTag RECHAZADO: Direct3D 11/DXVK (exit=$code). ${probeFailure(output)}")
            if (lastPresent != null) log("$logTag Última llamada: $lastPresent")
            if (graphicsErrors.isNotEmpty()) log("$logTag DXVK/X11: $graphicsErrors")
            if (code == 25 && disableVsync) {
                val (cubeCode, cubeOutput) = probePanvkX11(
                    env + ("MESA_VK_WSI_PRESENT_MODE" to "immediate"), dependencyDir, null, log,
                )
                val details = if (cubeOutput.lineSequence().any { it == "PANVK_X11_FRAME_CHANGED" }) {
                    "PANVK_X11_FRAME_CHANGED"
                } else {
                    probeFailure(cubeOutput).ifBlank { cubeOutput.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().take(180) }
                }
                log("$logTag vkcube (mismo ICD, modo inmediato, Xvfb separado): exit=$cubeCode. $details")
            }
            return false
        }
        log("$logTag DXVK presentó 16 frames Direct3D 11 y Xvfb observó ambos colores.")
        return true
    }

    private fun probeFailure(output: String): String = output.lineSequence().filter {
        it.startsWith("D3D11_") || it.startsWith("PANVK_") || it.startsWith("err:") ||
            it.contains("failed", ignoreCase = true) || it.contains("error", ignoreCase = true)
    }.distinct().sortedBy {
        when {
            it.startsWith("D3D11_FAIL") -> 0
            it.startsWith("PANVK_") && !it.endsWith("_OK") -> 1
            else -> 2
        }
    }.take(4).joinToString(" | ").take(450)

    private data class DxvkSmoke(
        val box64: String,
        val wine: String,
        val wineserver: String,
        val dlls: File,
    )

    private suspend fun resolveDxvkTools(log: (String) -> Unit): DxvkSmoke? {
        val runtime = resolve()
        val box64 = runtime.box64
        val wine = runtime.wine64
        val server = wine?.parentFile?.let { File(it, "wineserver") }
        if (box64 == null || wine == null || server?.isFile != true) {
            log("[PANVK] RECHAZADO: la prueba necesita Wine x64, wineserver y Box64.")
            return null
        }
        val dxvk = resolver.pick(RuntimeResolver.dxvkKind)
        val dirs = mutableListOf<File>()
        if (dxvk != null) {
            collectDllDirs(resolver.engineInstallDir(RuntimeResolver.dxvkKind, dxvk.version),
                depth = 5, x64 = dirs, x86 = mutableListOf())
        }
        val dlls = dirs.firstOrNull { dir ->
            listOf("d3d11.dll", "dxgi.dll").all { File(dir, it).isFile }
        }
        if (dlls == null) {
            log("[PANVK] RECHAZADO: faltan d3d11.dll y dxgi.dll del DXVK x64 activo.")
            return null
        }
        log("[PANVK] DXVK x64 activo (${dxvk?.version}).")
        return DxvkSmoke(innerPathOf(box64), innerPathOf(wine), innerPathOf(server), dlls)
    }

    private suspend fun panvkProbeCommand(
        args: List<String>,
        env: Map<String, String>,
        dependencyDir: String?,
        timeoutSeconds: Int = 30,
        onLine: (String) -> Unit = {},
    ): Pair<Int, String> {
        val command = prootBase("system-setup", emptyList(), "/").apply {
            // A guest watchdog can terminate vulkaninfo even while its pipe is idle.
            addAll(listOf("/usr/bin/timeout", "-k", "2", timeoutSeconds.toString()))
            // Set this in the guest after PRoot's own Bionic loader has started.
            if (dependencyDir != null) {
                addAll(listOf("/usr/bin/env", "LD_LIBRARY_PATH=$dependencyDir"))
            }
            addAll(args)
        }
        val output = StringBuilder()
        val code = runner.run(command, env, timeoutMillis = (timeoutSeconds + 5) * 1_000L) { line ->
            if (output.length < 64_000) output.appendLine(line.take(1000))
            onLine(line)
        }
        return code to output.toString()
    }

    /** Use a separate X display to leave the game server and its framebuffer alone. */
    private suspend fun probePanvkX11(
        env: Map<String, String>,
        dependencyDir: String?,
        dxvk: DxvkSmoke?,
        log: (String) -> Unit,
        deviceName: String = "",
        disableVsync: Boolean = false,
        firebasePanvk: Boolean = false,
        inspectColors: Boolean = false,
    ): Pair<Int, String> {
        val tmp = File(resolver.runtimeDir, "tmp").apply { mkdirs() }
        val scratch = java.nio.file.Files.createTempDirectory(tmp.toPath(), "panvk-x11-").toFile()
        val wineBootSeconds = if (firebasePanvk) 300 else 175
        // Reserve time for the two color holds without shortening the executable's startup budget.
        val dxvkRunSeconds = if (inspectColors) 41 else 31
        val dxvkTimeoutSeconds = wineBootSeconds + dxvkRunSeconds + 8
        val script = """
            set -eu
            work="${'$'}1"
            display=:87
            mode="${'$'}2"
            if test "${'$'}mode" = vk && ! test -x /usr/bin/vkcube; then echo PANVK_X11_CUBE_MISSING; exit 20; fi
            if test -e /tmp/.X87-lock || test -e /tmp/.X11-unix/X87; then
                echo PANVK_X11_DISPLAY_BUSY; exit 21
            fi
            x_seconds=25
            if test "${'$'}mode" = dxvk; then x_seconds=${dxvkTimeoutSeconds + 6}; fi
            /usr/bin/timeout -k 2 "${'$'}x_seconds" /usr/bin/Xvfb "${'$'}display" -ac -noreset -nolisten tcp \
                -screen 0 512x512x24 -extension GLX -fbdir "${'$'}work" >"${'$'}work/server.log" 2>&1 &
            xpid=${'$'}!
            test_prefix=no
            cleanup() {
                if test "${'$'}test_prefix" = yes; then
                    /usr/bin/timeout -k 1 3 "${'$'}3" "${'$'}5" -k 2>/dev/null || true
                fi
                kill "${'$'}xpid" 2>/dev/null || true
                wait "${'$'}xpid" 2>/dev/null || true
            }
            trap 'cleanup "${'$'}@"' EXIT
            frame="${'$'}work/Xvfb_screen0"
            ready=no
            for attempt in 1 2 3 4 5 6 7 8 9 10; do
                if test -S /tmp/.X11-unix/X87 && test -s "${'$'}frame"; then ready=yes; break; fi
                sleep 0.2
            done
            if test "${'$'}ready" != yes; then
                echo PANVK_X11_SERVER_FAILED; tail -n 4 "${'$'}work/server.log"; exit 22
            fi
            export DISPLAY="${'$'}display"
            if test "${'$'}mode" = dxvk; then
                export WINEPREFIX="${'$'}work/prefix" HOME="${'$'}work"
                test_prefix=yes
                export XDG_RUNTIME_DIR="${'$'}work"
                export BOX64_CACHE="${'$'}work/box64" BOX64_TEMP_CACHE="${'$'}work/box64"
                export WINEDEBUG="${'$'}{ANDROIDPC_WINEBOOT_DEBUG:--all}"
                export WINEDLLOVERRIDES="mscoree,mshtml,winemenubuilder.exe="
                boot_code=0
                if test -n "${'$'}{ANDROIDPC_WINEBOOT_DEBUG:-}" ||
                    test "${'$'}{ANDROIDPC_D3D11_INSPECT_COLORS:-0}" = 1; then
                    echo "PANVK_D3D11_WINEBOOT_START limit=${wineBootSeconds}s"
                fi
                /usr/bin/timeout -k 2 $wineBootSeconds "${'$'}3" "${'$'}4" wineboot -i >"${'$'}work/boot.log" 2>&1 || boot_code=${'$'}?
                if test "${'$'}boot_code" -ne 0; then
                    echo "PANVK_D3D11_WINEBOOT_FAILED exit=${'$'}boot_code"
                    if test -n "${'$'}{ANDROIDPC_WINEBOOT_DEBUG:-}"; then
                        grep -Ei 'Error initializing native|loading (a )?needed libs|error loading needed lib' "${'$'}work/boot.log" |
                            awk '!seen[${'$'}0]++ {print "PANVK_WINEBOOT_BOX64 " ${'$'}0; if (++count == 6) exit}'
                    fi
                    tail -n 10 "${'$'}work/boot.log"
                    exit 24
                fi
                echo PANVK_D3D11_WINEBOOT_OK
                export WINEDEBUG=-all
                ln -sfn / "${'$'}WINEPREFIX/dosdevices/z:"
                win_work=${'$'}(printf 'Z:\\tmp\\%s' "${'$'}{work##*/}")
                export WINEDLLOVERRIDES="dxgi,d3d11=n;mscoree,mshtml="
                export DXVK_LOG_LEVEL=info DXVK_LOG_PATH="${'$'}win_work"
                export DXVK_CONFIG_FILE="${'$'}win_work\\probe-dxvk.conf"
                export ANDROIDPC_D3D11_REPORT="${'$'}win_work\\present.txt"
                export DXVK_FILTER_DEVICE_NAME="${'$'}ANDROIDPC_DXVK_DEVICE"
                /usr/bin/timeout -k 2 $dxvkRunSeconds "${'$'}3" "${'$'}4" explorer /desktop=shell,512x512 \
                    "${'$'}win_work\\androidpc-dxvk-smoke.exe" >"${'$'}work/explorer.log" 2>&1 &
                launcher=${'$'}!
                report="${'$'}work/present.txt"
                attempts=0
                window_checked=no
                if test "${'$'}{ANDROIDPC_X11_WINDOW_TRACE:-0}" != 1; then window_checked=yes; fi
                capture_colors="${'$'}{ANDROIDPC_D3D11_INSPECT_COLORS:-0}"
                if test "${'$'}capture_colors" = 1 && ! test -x /usr/bin/xwd; then
                    echo 'D3D11_X11_CAPTURE xwd no disponible'
                    capture_colors=0
                fi
                capture_xwd() {
                    destination="${'$'}1"
                    shift
                    status=0
                    /usr/bin/timeout -k 0.25 3 /usr/bin/env -u LD_LIBRARY_PATH /usr/bin/xwd -silent "${'$'}@" \
                        >"${'$'}destination.xwd" 2>"${'$'}destination.err" || status=${'$'}?
                    printf '%s\n' "${'$'}status" >"${'$'}destination.status"
                }
                while test "${'$'}attempts" -lt ${(dxvkRunSeconds - 1) * 5}; do
                    if test "${'$'}capture_colors" = 1 && test -s "${'$'}report"; then
                        for color in 00ff00 ff00ff; do
                            if ! test -e "${'$'}work/captured-${'$'}color" &&
                                grep -q "^D3D11_COLOR_HOLD rgb=#${'$'}color" "${'$'}report"; then
                                touch "${'$'}work/captured-${'$'}color"
                                sleep 0.35
                                capture_xwd "${'$'}work/root-${'$'}color" -root &
                                root_capture=${'$'}!
                                capture_xwd "${'$'}work/window-${'$'}color" -nobdrs -name 'AndroidPC DXVK QA' &
                                window_capture=${'$'}!
                                wait "${'$'}root_capture" || true
                                wait "${'$'}window_capture" || true
                                echo "D3D11_X11_CAPTURE_ATTEMPT_DONE rgb=#${'$'}color"
                            fi
                        done
                    fi
                    if test "${'$'}window_checked" = no && test -s "${'$'}report" &&
                        grep -q '^D3D11_PRESENT_RETURN ' "${'$'}report"; then
                        window_checked=yes
                        if test -x /usr/bin/xwininfo; then
                            LC_ALL=C /usr/bin/timeout -k 1 2 /usr/bin/xwininfo -name 'AndroidPC DXVK QA' -stats 2>&1 |
                                grep -E 'Absolute upper-left|Width:|Height:|Map State:|error:' |
                                sed 's/^/D3D11_X11_WINDOW /'
                        else
                            echo 'D3D11_X11_WINDOW xwininfo no disponible'
                        fi
                    fi
                    if test -s "${'$'}report" && grep -Eq '^D3D11_(PRESENT_OK|FAIL) ' "${'$'}report"; then break; fi
                    attempts=${'$'}((attempts + 1))
                    sleep 0.2
                done
                if test -f "${'$'}report"; then tr -d '\r' <"${'$'}report"; fi
                for dxvk_log in "${'$'}work"/androidpc-dxvk-smoke_*.log "${'$'}work/explorer.log"; do
                    if test -f "${'$'}dxvk_log"; then
                        grep -m 1 'DXVK:' "${'$'}dxvk_log" || true
                        grep -m 2 'Present mode:' "${'$'}dxvk_log" || true
                        tail -n 12 "${'$'}dxvk_log"
                    fi
                done
                kill "${'$'}launcher" 2>/dev/null || true
                wait "${'$'}launcher" 2>/dev/null || true
                if test -s "${'$'}report" && grep -q '^D3D11_PRESENT_OK ' "${'$'}report"; then exit 0; fi
                tail -n 6 "${'$'}work/server.log"
                echo PANVK_D3D11_DESKTOP_NO_PRESENT
                exit 26
            fi
            pixel_checksum() { tail -c 1048576 "${'$'}frame" | cksum; }
            before=${'$'}(pixel_checksum)
            DISPLAY="${'$'}display" /usr/bin/timeout -k 2 18 /usr/bin/vkcube --c 60 &
            cube=${'$'}!
            changed=no
            while kill -0 "${'$'}cube" 2>/dev/null; do
                if test "${'$'}(pixel_checksum)" != "${'$'}before"; then changed=yes; break; fi
                sleep 0.03
            done
            wait "${'$'}cube"
            if test "${'$'}changed" != yes; then echo PANVK_X11_NO_PIXEL_CHANGE; exit 23; fi
            echo PANVK_X11_FRAME_CHANGED
        """.trimIndent()
        return try {
            val args = mutableListOf("/bin/sh", "-c", script, "panvk-x11", "/tmp/${scratch.name}")
            val probeEnv = env.toMutableMap()
            if (dxvk == null) args += "vk" else {
                val exe = "androidpc-dxvk-smoke.exe"
                resolver.context.assets.open(exe).use { input ->
                    File(scratch, exe).outputStream().use { input.copyTo(it) }
                }
                for (dll in listOf("d3d11.dll", "dxgi.dll")) {
                    File(dxvk.dlls, dll).copyTo(File(scratch, dll))
                }
                ensureSyswow64(File(scratch, "prefix"), log)
                File(scratch, "probe-dxvk.conf").writeText(if (disableVsync) "dxgi.syncInterval = 0\n" else "")
                probeEnv.keys.removeAll { it.startsWith("DXVK_") }
                probeEnv["ANDROIDPC_DXVK_DEVICE"] = deviceName
                if (disableVsync) probeEnv["ANDROIDPC_X11_WINDOW_TRACE"] = "1"
                if (inspectColors) probeEnv["ANDROIDPC_D3D11_INSPECT_COLORS"] = "1"
                if (firebasePanvk) probeEnv["ANDROIDPC_WINEBOOT_DEBUG"] = "-all,err+all,trace+wineboot,warn+service"
                args.addAll(listOf("dxvk", dxvk.box64, dxvk.wine, dxvk.wineserver))
            }
            if (dxvk == null) {
                panvkProbeCommand(args, probeEnv, dependencyDir)
            } else {
                coroutineScope {
                    val wanted = setOf(0x00ff00, 0xff00ff)
                    val observed = linkedSetOf<Int>()
                    val confirmed = mutableSetOf<Int>()
                    val frame = File(scratch, "Xvfb_screen0")
                    val config = DisplayConfig(width = 512, height = 512)
                    val reportedColors = mutableSetOf<Int>()
                    fun describeCapture(color: Int): String {
                        val hex = "%06x".format(color)
                        val window = describeDxvkCapture(scratch, "window-$hex", color)
                        val root = describeDxvkCapture(scratch, "root-$hex", color)
                        return "esperado=#$hex ventana=$window raíz=$root"
                    }
                    val wineBooted = CompletableDeferred<Unit>()
                    val sampler = launch {
                        wineBooted.await()
                        while (isActive) {
                            val pixels = readDxvkProbePixels(frame, config)
                            pixels.forEach { if (observed.size < 12 || it in wanted) observed.add(it) }
                            for (color in wanted) {
                                if (pixels.getOrNull(pixels.size / 2) == color || pixels.count { it == color } >= 3) {
                                    confirmed.add(color)
                                }
                            }
                            if (confirmed.containsAll(wanted)) break
                            delay(25)
                        }
                    }
                    val (code, output) = try {
                        panvkProbeCommand(args, probeEnv, dependencyDir, timeoutSeconds = dxvkTimeoutSeconds) { line ->
                            if (line == "PANVK_D3D11_WINEBOOT_OK") wineBooted.complete(Unit)
                            if ((firebasePanvk || inspectColors) && line.startsWith("PANVK_D3D11_WINEBOOT_START ")) {
                                log("[GPU-DIAG] $line")
                            }
                            if (inspectColors) {
                                if (line == "PANVK_D3D11_WINEBOOT_OK") log("[GPU-DIAG] $line")
                                val color = line.substringAfter("D3D11_X11_CAPTURE_ATTEMPT_DONE rgb=#", "").toIntOrNull(16)
                                if (color != null && color in wanted && reportedColors.add(color)) {
                                    log("[GPU-DIAG] Captura X11: ${describeCapture(color)}")
                                }
                            }
                        }
                    } finally {
                        sampler.cancelAndJoin()
                    }
                    val captures = if (inspectColors) {
                        (wanted - reportedColors).joinToString(separator = "") { color ->
                            "\nD3D11_X11_CAPTURE ${describeCapture(color)}"
                        }
                    } else ""
                    if (code != 0) return@coroutineScope code to (output + captures)
                    if (confirmed.containsAll(wanted)) {
                        0 to "$output$captures\nPANVK_D3D11_PIXELS_OK\n"
                    } else {
                        val seen = observed.joinToString(",") { "#%06x".format(it) }.ifEmpty { "none" }
                        val matched = confirmed.joinToString(",") { "#%06x".format(it) }.ifEmpty { "none" }
                        25 to "$output$captures\nPANVK_D3D11_PIXEL_MISMATCH observed=$seen confirmed=$matched\n"
                    }
                }
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun describeDxvkCapture(scratch: File, name: String, color: Int): String {
        val status = File(scratch, "$name.status")
        if (!status.isFile) return "xwd sin resultado"
        val exitCode = try {
            status.readText().trim().toIntOrNull()
        } catch (_: java.io.IOException) {
            null
        } ?: return "estado de xwd ilegible"
        if (exitCode == 0) return describeXwdCapture(File(scratch, "$name.xwd"), color)
        val error = runCatching {
            File(scratch, "$name.err").reader().use { input ->
                val buffer = CharArray(200)
                val count = input.read(buffer)
                if (count > 0) RuntimeLog.sanitize(String(buffer, 0, count)).replace('\n', ' ').trim() else ""
            }
        }.getOrDefault("")
        return "xwd exit=$exitCode" + if (error.isEmpty()) "" else " ($error)"
    }

    /** Read a 5x5 grid of BGRX pixels from the XWD framebuffer, including its center. */
    private fun readDxvkProbePixels(frame: File, config: DisplayConfig): List<Int> = try {
        RandomAccessFile(frame, "r").use { input ->
            val start = input.length() - config.frameBytes
            if (start < 0) return@use emptyList()
            buildList {
                for (row in 1..5) {
                    val y = config.height * row / 6
                    for (column in 1..5) {
                        val x = config.width * column / 6
                        input.seek(start + config.strideBytes * y + config.bytesPerPixel * x)
                        val blue = input.readUnsignedByte()
                        val green = input.readUnsignedByte()
                        val red = input.readUnsignedByte()
                        add((red shl 16) or (green shl 8) or blue)
                    }
                }
            }
        }
    } catch (_: java.io.IOException) {
        emptyList()
    }

    /**
     * Mandatory PRE-LAUNCH GPU check. The software Vulkan loader can return a
     * successful VkDevice (llvmpipe/lavapipe), so a nonzero exit check alone
     * is insufficient. Run the probe inside the same PRoot/X11 environment as
     * Wine, then constrain DXVK to the proven Vulkan physical device name.
     *
     * No probe tools, no GPU output or uncertain backend => no game launch.
     */
    /**
     * Narrow, non-authoritative inventory of GPU nodes and Mesa manifests.
     * Device-node visibility does NOT imply usable EGL/Vulkan or access rights.
     * Never logs filesystem contents, usernames or Steam data.
     */
    private suspend fun gpuBridgeDiagnostic(): String {
        val deviceNames = listOf("/dev/mali0", "/dev/kgsl-3d0", "/dev/dri/renderD128", "/dev/dri/renderD129")
        val accessible = deviceNames.filter { File(it).exists() }
            .map { it.substringAfterLast('/') }
        val icdDir = File(resolver.rootfsDir, "usr/share/vulkan/icd.d")
        val manifests = runCatching {
            icdDir.listFiles().orEmpty()
                .filter { it.name.endsWith(".json", ignoreCase = true) }
                .map { it.name.take(48) }
                .sorted()
                .take(8)
        }.getOrDefault(emptyList())
        val gpuFamily = DeviceDetector(resolver.context).detect().gpu?.family?.name ?: "UNKNOWN"
        return "[GPU-PATH] host=$gpuFamily; dev_nodos_visibles=" +
            (if (accessible.isEmpty()) "ninguno" else accessible.joinToString(",")) +
            "; icd_rootfs=" +
            (if (manifests.isEmpty()) "ninguno" else manifests.joinToString(",")) +
            "; la visibilidad no confirma GPU usable en Wine"
    }

    /** Inventario desde el namespace real del invitado, sin cargar ningún ICD. */
    internal suspend fun inspectGuestGpuPaths(onLog: (String) -> Unit) =
        withContext(Dispatchers.IO) {
            if (!resolver.rootfsUsable() || !resolver.prootUsable()) {
                onLog("[GPU-PATH] PRoot/RootFS no están preparados para inspeccionar el invitado.")
                return@withContext
            }
            val script = """
                if test -c /dev/mali0; then echo 'mali0=visible'; else echo 'mali0=absent'; fi
                if test -r /dev/mali0 && test -w /dev/mali0; then echo 'mali0_test_rw=yes'; else echo 'mali0_test_rw=no'; fi
                if test -c /dev/kgsl-3d0; then echo 'kgsl=visible'; else echo 'kgsl=absent'; fi
                if test -r /dev/kgsl-3d0 && test -w /dev/kgsl-3d0; then echo 'kgsl_test_rw=yes'; else echo 'kgsl_test_rw=no'; fi
                set -- /dev/dri/renderD*
                if test -c "${'$'}1"; then echo 'drm_render=visible'; else echo 'drm_render=absent'; fi
                if test -x /usr/bin/vulkaninfo; then echo 'vulkaninfo=present'; else echo 'vulkaninfo=absent'; fi
                if test -x /usr/bin/getconf; then
                    /usr/bin/getconf GNU_LIBC_VERSION | { read name version; echo "glibc=${'$'}version"; }
                fi
                set -- /usr/share/vulkan/icd.d/*.json /etc/vulkan/icd.d/*.json /usr/local/share/vulkan/icd.d/*.json
                for icd in "${'$'}@"; do
                    if test -f "${'$'}icd"; then printf 'icd=%s\n' "${'$'}{icd##*/}"; fi
                done
            """.trimIndent()
            val command = prootBase("system-setup", emptyList(), "/").apply {
                addAll(listOf("/usr/bin/timeout", "-k", "1", "6", "/bin/sh", "-c", script))
            }
            val evidence = mutableListOf<String>()
            val field = Regex("^(mali0|mali0_test_rw|kgsl|kgsl_test_rw|drm_render|vulkaninfo|glibc|icd)=[A-Za-z0-9_.+-]{1,64}$")
            val code = runner.run(command, envFor(null), timeoutMillis = 8_000) { line ->
                if (evidence.size < 16 && field.matches(line)) evidence.add(line)
            }
            onLog("[GPU-PATH] PRoot inventory exit=$code ${evidence.joinToString(" ")}")
        }

    private suspend fun requireHardwareGpu(
        prefixName: String,
        rendererPreference: String?,
        log: (String) -> Unit,
        vulkanHeadless: Boolean = false,
    ): VerifiedHardwareGpu {
        val preference = rendererPreference?.uppercase()?.ifBlank { "AUTO" } ?: "AUTO"
        if (preference == "SOFTWARE") throw WineNotReadyException(
            "GPU obligatoria: se ha bloqueado el perfil SOFTWARE. " +
                "Selecciona Vulkan, OpenGL o Automático."
        )
        // The Android presentation surface is GLES; verify it has a real
        // EGL renderer too. OS Vulkan support alone is not proof of guest GPU.
        val hostGpu = DeviceDetector(resolver.context).detect().gpu
        log("[GPU] Android EGL: " + (hostGpu?.renderer?.take(96) ?: "desconocido") +
            " (no confirma acceso desde Wine)")
        if (hostGpu?.renderer.isNullOrBlank() ||
            hostGpu?.family == GpuFamily.SOFTWARE ||
            HardwareGpuPolicy.rejectSoftwareName(hostGpu?.renderer.orEmpty())
        ) throw WineNotReadyException(
            "GPU obligatoria: Android EGL/GLES no identificó una GPU de " +
                "presentación acelerada. No se inicia el juego."
        )
        // A D3D game can use Vulkan only if a D3D-to-Vulkan engine exists.
        // Otherwise Vulkan support alone does NOT prove the game will render
        // with Vulkan; allow proven OpenGL/WineD3D instead.
        val dxvkReady = resolver.pick(RuntimeResolver.dxvkKind) != null
        val vkd3dReady = resolver.pick(RuntimeResolver.vkd3dKind) != null
        val candidates = when (preference) {
            "OPENGL" -> listOf(HardwareGraphicsApi.OPENGL)
            "DXVK", "VULKAN" -> {
                if (!dxvkReady) throw WineNotReadyException(
                    "Vulkan/DXVK requiere que instales DXVK antes de iniciar el juego."
                )
                listOf(HardwareGraphicsApi.VULKAN)
            }
            "VKD3D" -> {
                if (!vkd3dReady) throw WineNotReadyException(
                    "Vulkan/VKD3D requiere que instales VKD3D antes de iniciar el juego."
                )
                listOf(HardwareGraphicsApi.VULKAN)
            }
            "AUTO" -> if (dxvkReady) {
                listOf(HardwareGraphicsApi.VULKAN, HardwareGraphicsApi.OPENGL)
            } else listOf(HardwareGraphicsApi.OPENGL)
            else -> throw WineNotReadyException(
                "GPU obligatoria: modo gráfico no reconocido ($preference)."
            )
        }
        val candidatesText = mutableListOf<String>()
        for (api in candidates) {
            coroutineContext.ensureActive()
            val tool = when (api) {
                HardwareGraphicsApi.VULKAN -> "vulkaninfo"
                HardwareGraphicsApi.OPENGL -> "glxinfo"
            }
            // No usar File.isFile aquí: las rutas absolutas de symlinks
            // pueden resolverse solo dentro del guest PRoot.
            // Try an installed hardware engine first, then the system loader.
            // The result records the exact ICD that actually passed the probe;
            // a failed candidate must never be silently forced into game env.
            val knownIcd = if (api == HardwareGraphicsApi.VULKAN) {
                findIcdInner()?.takeUnless(HardwareGpuPolicy::rejectSoftwareName)
            } else null
            val icdCandidates: List<String?> =
                if (api == HardwareGraphicsApi.VULKAN) listOf(knownIcd, null).distinct()
                else listOf(null)
            for (chosenIcd in icdCandidates) {
                coroutineContext.ensureActive()
                val env = envFor(null).toMutableMap().apply {
                    put("LIBGL_ALWAYS_SOFTWARE", "0")
                    put("VK_LOADER_DRIVERS_DISABLE", "*lvp*,*lavapipe*,*swrast*")
                    remove("VK_DRIVER_FILES")
                    remove("VK_ADD_DRIVER_FILES")
                    remove("VK_ICD_FILENAMES")
                    remove("GALLIUM_DRIVER")
                    remove("MESA_LOADER_DRIVER_OVERRIDE")
                    if (vulkanHeadless && api == HardwareGraphicsApi.VULKAN) {
                        remove("DISPLAY")
                        remove("WAYLAND_DISPLAY")
                        put("VK_LOADER_DEBUG", "error,warn,driver")
                    }
                    if (chosenIcd != null) put("VK_ICD_FILENAMES", chosenIcd)
                }
                val cmd = prootBase(prefixName, emptyList(), "/").apply {
                    if (vulkanHeadless) addAll(listOf("/usr/bin/timeout", "-k", "1", "12"))
                    add("/usr/bin/$tool")
                    addAll(
                        if (api == HardwareGraphicsApi.VULKAN) listOf("--summary")
                        else listOf("-B")
                    )
                }
                val output = StringBuilder()
                val code = try {
                    runner.run(cmd, env, timeoutMillis = 15_000) { line ->
                        if (output.length < 128_000) output.appendLine(line.take(2000))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    candidatesText += "$tool: ${e.javaClass.simpleName}"
                    continue
                }
                val detected = when (api) {
                    HardwareGraphicsApi.VULKAN ->
                        HardwareGpuPolicy.vulkan(output.toString(), code)
                    HardwareGraphicsApi.OPENGL ->
                        HardwareGpuPolicy.opengl(output.toString(), code)
                }
                if (detected != null) {
                    val selected = detected.copy(icdPath = chosenIcd)
                    log("[GPU] ${selected.api}: ${selected.deviceName} (hardware verificado)")
                    return selected
                }
                val report = HardwareGpuPolicy.failureSummary(
                    api, output.toString(), code,
                )
                val source = chosenIcd ?: "ICD predeterminado"
                log("[GPU-DIAG] $tool ($source): $report")
                val softwareRenderer = api == HardwareGraphicsApi.OPENGL &&
                    HardwareGpuPolicy.rejectSoftwareName(output.lineSequence()
                        .firstOrNull {
                            it.trim().startsWith("OpenGL renderer string:", ignoreCase = true)
                        }.orEmpty())
                candidatesText += when {
                    code == 126 || code == 127 -> "$tool: el comando no arrancó dentro de PRoot (código $code)"
                    code == 124 -> "$tool: agotó el tiempo dentro de PRoot"
                    softwareRenderer -> "$tool: detectó renderizador por CPU"
                    else -> "$tool: GPU no confirmada (código $code)"
                }
            }
        }
        val message = candidatesText.joinToString("; ")
        log(gpuBridgeDiagnostic())
        log("[GPU] Bloqueado: $message")
        throw WineNotReadyException(
            "Juego bloqueado: no se verificó aceleración por GPU dentro de Wine. " +
                "$message. Busca [GPU-DIAG] en el registro para ver el motivo de cada sondeo."
        )
    }

    private suspend fun runGameOnIo(
        prefixName: String,
        exeHost: File,
        args: List<String>,
        profile: GameProfileEntity?,
        is64Bit: Boolean,
        dllOverrides: List<String>,
        displayConfig: DisplayConfig?,
        onLog: (String) -> Unit,
        validatedGpu: VerifiedHardwareGpu? = null,
        panvk: PanvkDriverSandbox.Candidate? = null,
        panvkQa: Boolean = false,
        turnipQa: QaTurnip? = null,
    ): Int {
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }
        val r = resolvedOrThrow()
        val useHangover = !is64Bit && r.hangoverWine != null
        val name = if (useHangover) "$prefixName-a64" else prefixName
        val log = teeLog(name, onLog)
        // Both direct runGame() and launchGame() must have the same GPU gate.
        val selectedGpu = validatedGpu ?: requireHardwareGpu(name, profile?.renderer, log)
        if (!useHangover) r.box64?.let { log(describeBinary("box64", it)) }
        val loader = if (useHangover) r.hangoverWine!! else r.wine64!!
        log(describeBinary("wine", loader))
        log(describeNls())
        describeWineLibs().forEach { log(it) }
        val parent = exeHost.parentFile?.absolutePath ?: exeHost.absolutePath
        val gameBind: Pair<String, String> = parent to "/game"
        val inner = "/game/${exeHost.name}"
        // No modificar archivos del cliente de Valve: el saneador de DLL está
        // pensado para repacks, no para instaladores o launchers legítimos.
        if (panvkQa || turnipQa != null) {
            log("[GPU-QA] Se preservan las DLL del juego.")
        } else if (SteamLiteLibraryPolicy.isManagedStorageFile(resolver.context.filesDir, exeHost)) {
            // Steam Lite files are manifest/SHA-1 verified. Renaming any DLL
            // here invalidates the installation and breaks subsequent checks.
            log("[SANITIZE] Steam Lite: se preservan intactos los archivos administrados.")
        } else if (!exeHost.name.equals("Steam.exe", ignoreCase = true) &&
            !exeHost.name.equals("SteamSetup.exe", ignoreCase = true)
        ) {
            runCatching { disableWrongArchRedistDlls(exeHost, log) }
                .onFailure { log("[SANITIZE] no se pudo analizar la carpeta del juego: ${it.message}") }
        }
        runCatching { ensureDosDevices(resolver.prefixDir(name)) }
        ensureSyswow64(resolver.prefixDir(name), log)

        // 64 bits → Wine x86_64 bajo FEX (o box64); 32 bits → Wine arm64 Hangover.
        val emulator = if (is64Bit) (r.box64 ?: r.fex) else (r.box86 ?: r.fex ?: r.box64)
        // Escritorio virtual de Wine: en Xvfb los cambios de modo/ResizeBuffers
        // fallan y la ventana queda negra. Un desktop fijo (1280x720) estabiliza
        // el swapchain. El exe se pasa como ruta Windows (Z:\game\...).
        val desktop = displayConfig?.let { "${it.width}x${it.height}" } ?: "1280x720"
        // GPU estricta: la ruta rápida Bionic no comparte necesariamente el
        // mismo loader Vulkan del entorno PRoot. Hasta poder probar ambos por
        // separado, el juego usa el backend que sí se verificará abajo.
        val fast = false
        val winPath = if (fast) {
            "Z:" + exeHost.absolutePath.replace('/', '\\')
        } else {
            "Z:\\game\\${exeHost.name}"
        }
        val cmd = if (fast) {
            val rootfs = resolver.rootfsDir.absolutePath
            log("[FAST] lanzando sin PRoot")
            fastCommand(
                listOf(
                    "$rootfs/opt/wine/bin/wine", "explorer", "/desktop=shell,$desktop", winPath,
                ) + args,
            )
        } else {
            val cwd = if (panvk != null || turnipQa != null) "/game" else RuntimeResolver.WINLATOR_ROOT
            prootBase(name, listOf(gameBind), cwd).apply {
                (panvk?.guestDependencyDir ?: turnipQa?.dependencyDir)?.let {
                    addAll(listOf("/usr/bin/env", "LD_LIBRARY_PATH=$it"))
                }
                if (!useHangover && emulator != null) add(innerPathOf(emulator))
                add(innerPathOf(loader))
                add("explorer")
                add("/desktop=shell,$desktop")
                add(winPath)
                addAll(args)
            }
        }
        val vulkan = selectedGpu.api == HardwareGraphicsApi.VULKAN
        val dxvkInstalled = resolver.pick(RuntimeResolver.dxvkKind) != null
        val vkd3dInstalled = resolver.pick(RuntimeResolver.vkd3dKind) != null
        val effectiveOverrides = buildList {
            if (vulkan) {
                addAll(dllOverrides)
                if (dxvkInstalled) addAll(DXVK_OVERRIDES)
                if (vkd3dInstalled) addAll(VKD3D_OVERRIDES)
            }
        }
        val env = envFor(profile, effectiveOverrides).toMutableMap().apply {
            // Never inherit software-selected rendering from a game profile.
            remove("VK_ICD_FILENAMES")
            remove("VK_DRIVER_FILES")
            remove("VK_ADD_DRIVER_FILES")
            put("LIBGL_ALWAYS_SOFTWARE", "0")
            put("VK_LOADER_DRIVERS_DISABLE", "*lvp*,*lavapipe*,*swrast*")
            if (vulkan) {
                selectedGpu.icdPath?.let { put("VK_ICD_FILENAMES", it) }
                put("DXVK_FILTER_DEVICE_NAME", selectedGpu.deviceName)
                remove("GALLIUM_DRIVER")
                remove("MESA_LOADER_DRIVER_OVERRIDE")
                if (dxvkInstalled) log("[GPU] Filtro DXVK solicitado: ${selectedGpu.deviceName}; " +
                    "la selección efectiva se comprueba en el registro de DXVK.")
            } else {
                // WineD3D/OpenGL built-in, not native DXVK/VKD3D.
                put("WINEDLLOVERRIDES", (
                    REDIST_BUILTIN_OVERRIDES + MONO_DISABLE_OVERRIDES +
                        listOf("d3d9=b", "d3d10=b", "d3d10_1=b", "d3d11=b", "dxgi=b", "d3d12=b")
                    ).joinToString(";"))
                remove("DXVK_FILTER_DEVICE_NAME")
                remove("MESA_LOADER_DRIVER_OVERRIDE")
                remove("GALLIUM_DRIVER")
            }
            // WINEARCH se deja SIEMPRE en win64: el Wine WoW64 de WineHQ no
            // admite 'win32' (los juegos de 32 bits corren por WoW64 dentro del
            // prefijo de 64 bits). Forzarlo causaba "WINEARCH is set to 'win32'
            // but this is not supported in wow64 mode" y cuelgue en negro.
            put("WINEARCH", "win64")
            // Display por defecto para salida gráfica a servidores X externos
            put("DISPLAY", ":0")
            if (panvk != null || turnipQa != null) {
                putAll(isolatedGameWinePaths)
                put("VK_LOADER_LAYERS_DISABLE", "*")
                put("MESA_SHADER_CACHE_DISABLE", "true")
                put("DXVK_LOG_LEVEL", "info")
                put("DXVK_LOG_PATH", "none")
                val qa = panvkQa || turnipQa != null
                if (qa) put("DXVK_HUD", "devinfo,fps")
                val nativeDxvk = if (qa) "d3d11,dxgi=n" else "d3d9,d3d10core,d3d11,dxgi=n"
                put("WINEDLLOVERRIDES", (listOf(nativeDxvk) +
                    REDIST_BUILTIN_OVERRIDES + MONO_DISABLE_OVERRIDES).joinToString(";"))
            }
            if (turnipQa != null) {
                put("MESA_VK_WSI_DEBUG", "sw")
                put("MESA_VK_WSI_PRESENT_MODE", "immediate")
                put("VK_LOADER_DEBUG", "driver,warn,error")
            }
        }
        if (fast) fastEnv(name, env)
        // A second line of defense: if the game creates a CPU renderer even
        // after an apparently successful probe, stop it immediately.
        // In DXVK, "Found device" can list an unused CPU ICD, so only the
        // actually selected/created device is considered a fatal regression.
        if (turnipQa != null) log("[GPU-QA] Lanzando DOOM 64 con ${selectedGpu.deviceName}.")
        return runner.run(
            cmd,
            env,
            timeoutMillis = -1,
            forbiddenOutput = HardwareGpuPolicy::softwareRendererSelected,
            onLine = log,
        )
    }

    /**
     * Prueba de humo de Wine: crea un prefijo de test y ejecuta
     * `wine --version` y `wine cmd /c ver`. Devuelve el código de salida del
     * último comando (0 = correcto). Todo el flujo (box64, rootfs, Xvfb) es el
     * mismo que el de un juego, así que valida la cadena completa.
     */
    suspend fun testWine(onLog: (String) -> Unit = {}): Int {
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }
        val r = resolvedOrThrow()
        val log = teeLog(TEST_PREFIX, onLog)

        // --- [RUNTIME] Radiografía de la cadena Winlator ---
        log("[RUNTIME] rootfs      = ${resolver.rootfsDir}")
        log("[RUNTIME] bind        = ${resolver.rootfsDir} -> ${RuntimeResolver.WINLATOR_ROOT}")
        log("[RUNTIME] box64       = ${r.box64?.absolutePath ?: "MISSING"}")
        log("[RUNTIME] wine        = ${(r.wine64 ?: r.hangoverWine)?.absolutePath ?: "MISSING"}")
        log("[RUNTIME] WINEPREFIX  = ${RuntimeResolver.WINLATOR_PREFIX}")
        log("[RUNTIME] HOME        = ${RuntimeResolver.WINLATOR_HOME}")
        r.box64?.let { log(describeBinary("box64", it)) } ?: log("[BOX64] MISSING")
        (r.wine64 ?: r.hangoverWine)?.let { log(describeBinary("wine", it)) } ?: log("[WINE] MISSING")
        log(describeNls())
        describeWineLibs().forEach { log(it) }
        ensureWinlatorCompatPaths()

        // Etapa 1: box64 --version (valida que el emulador arranca solo).
        log("\n[BOX64] === box64 --version ===")
        val box64 = r.box64
        val box64Code = if (box64 == null) {
            log("[BOX64] MISSING: no hay box64 instalado"); -1
        } else {
            runner.run(
                prootBase(TEST_PREFIX, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
                    add(innerPathOf(box64)); add("--version")
                },
                envFor(null), timeoutMillis = 60_000, onLine = log,
            )
        }
        log("[BOX64] box64 --version -> $box64Code")

        // Etapa 2: wine --version (box64 + Wine, todavía sin prefijo).
        log("\n[WINE] === wine --version ===")
        val loader = r.wine64 ?: r.hangoverWine
        val versionCode = if (loader == null) {
            log("[WINE] MISSING: no hay wine instalado"); -1
        } else {
            runner.run(
                prootBase(TEST_PREFIX, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
                    (r.box64 ?: r.fex)?.let { add(innerPathOf(it)) }
                    add(innerPathOf(loader)); add("--version")
                },
                envFor(null), timeoutMillis = 120_000, onLine = log,
            )
        }
        log("[WINE] wine --version -> $versionCode")

        // Etapa 3: wineboot -i (crea el prefijo y arranca wineserver).
        log("\n[WINEBOOT] === wineboot -i ===")
        val bootCode = createPrefix(TEST_PREFIX, is64Bit = true) { line -> log("[WINEBOOT] $line") }
        log("[WINEBOOT] wineboot -i -> $bootCode")

        // Etapa 4: wine cmd /c ver (valida kernel32/ntdll + prefijo usable).
        log("\n[WINE] === wine cmd /c ver ===")
        val cmdCode = if (loader == null) -1 else {
            runner.run(
                prootBase(TEST_PREFIX, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
                    (r.box64 ?: r.fex)?.let { add(innerPathOf(it)) }
                    add(innerPathOf(loader)); add("cmd"); add("/c"); add("ver")
                },
                envFor(null), timeoutMillis = 180_000, onLine = log,
            )
        }
        log("[WINE] wine cmd /c ver -> $cmdCode")

        // Etapa 5: estado del prefijo.
        val driveC = File(resolver.prefixDir(TEST_PREFIX), "drive_c")
        log("[WINEPREFIX] ${RuntimeResolver.WINLATOR_PREFIX} (drive_c=${driveC.isDirectory})")

        val ok = box64Code == 0 && versionCode == 0 && bootCode == 0 && cmdCode == 0
        log(
            if (ok) "\n[✓] Cadena completa OK (box64=$box64Code wine=$versionCode wineboot=$bootCode cmd=$cmdCode)"
            else "\n[!] Fallo (box64=$box64Code wine=$versionCode wineboot=$bootCode cmd=$cmdCode)"
        )
        return if (ok) 0 else cmdCode
    }

    private val defaultPanvkDevice by lazy {
        val kernel = Os.uname()
        PanvkDriverSandbox.supportsDefaultDevice(
            Build.MODEL, Build.BOARD, Build.HARDWARE, Build.VERSION.SDK_INT, kernel.release, kernel.version,
        )
    }

    internal fun prefersDefaultPanvk(is64Bit: Boolean, renderer: String?): Boolean = is64Bit &&
        renderer.orEmpty().uppercase() in setOf("", "AUTO", "DXVK", "VULKAN") && defaultPanvkDevice

    /** Orquesta el arranque completo de un juego con su perfil. */
    suspend fun launchGame(
        prefixName: String,
        exeHost: File,
        is64Bit: Boolean = true,
        args: List<String> = emptyList(),
        profile: GameProfileEntity? = null,
        displayConfig: DisplayConfig? = null,
        testPanvk: Boolean = false,
        onLog: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        val testPrefix = if (testPanvk) {
            if (com.harvey.pcruntimeparaandroid.BuildConfig.BUILD_TYPE != "qa" || !is64Bit) {
                throw WineNotReadyException("La prueba PanVK requiere un juego x64 en la compilación QA.")
            }
            when {
                exeHost.name.equals("DOOM64_x64.exe", ignoreCase = true) -> RuntimeResolver.PANVK_DOOM_PREFIX
                exeHost.name.equals("avakinLife.exe", ignoreCase = true) &&
                    SteamLiteLibraryPolicy.mayLaunch(
                        resolver.context.filesDir, RuntimeResolver.PANVK_AVAKIN_APP_ID, exeHost,
                        SteamLiteEngine.installationSnapshot(),
                    ) -> RuntimeResolver.PANVK_AVAKIN_PREFIX
                else -> throw WineNotReadyException("La prueba PanVK requiere DOOM 64 o Avakin Life verificado en Steam Lite.")
            }
        } else null
        val panvk = if (testPrefix != null) {
            PanvkDriverSandbox(resolver).staged()
                ?: throw WineNotReadyException("Importa PanVK en Motores antes de iniciar la prueba.")
        } else null
        val gameArgs = if (testPrefix == RuntimeResolver.PANVK_AVAKIN_PREFIX) {
            args + listOf("-force-d3d11", "-screen-fullscreen", "0",
                "-screen-width", "960", "-screen-height", "540")
        } else args
        launchGameOnIo(
            testPrefix ?: prefixName, exeHost, is64Bit, gameArgs,
            if (panvk != null) null else profile, displayConfig, onLog, panvk, testPrefix != null,
        )
    }

    private suspend fun launchGameOnIo(
        prefixName: String,
        exeHost: File,
        is64Bit: Boolean,
        args: List<String>,
        profile: GameProfileEntity?,
        displayConfig: DisplayConfig?,
        onLog: (String) -> Unit,
        stagedPanvk: PanvkDriverSandbox.Candidate?,
        panvkQa: Boolean,
        turnipQa: QaTurnip? = null,
    ): Int {
        val engine = resolve()
        // 32 bits con Hangover usa un prefijo propio (Wine arm64 distinto).
        val useHangover = !is64Bit && engine.hangoverWine != null
        val effectiveName = if (useHangover) "$prefixName-a64" else prefixName
        val log = teeLog(effectiveName, onLog)
        val prefixHost = resolver.prefixDir(effectiveName)

        // Block CPU rendering BEFORE the potentially expensive wineboot,
        // syswow64 repairs, graphics overlays and audio initialization.
        val panvkSelection = when {
            stagedPanvk != null -> stagedPanvk to verifyPanvkGameGpu(stagedPanvk, engine)
            prefersDefaultPanvk(is64Bit, profile?.renderer) -> {
                try {
                    val candidate = PanvkDriverSandbox(resolver, bundled = true).bundledCandidate()
                    candidate to verifyPanvkGameGpu(candidate, engine, requireG72 = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("[PANVK] El controlador incluido no pasó la comprobación: ${e.message}")
                    null
                }
            }
            else -> null
        }
        val panvk = panvkSelection?.first
        val verifiedGpu = turnipQa?.gpu ?: panvkSelection?.second
            ?: requireHardwareGpu(effectiveName, profile?.renderer, log)
        if (panvk != null) {
            val mode = if (panvkQa) "prueba QA" else "predeterminado"
            log("[PANVK] Controlador $mode · ICD ${panvk.sha256.take(12)} · GPU ${verifiedGpu.deviceName}")
        }

        // 0) RootFS de FEX (solo 64 bits, si FEX está instalado).
        if (is64Bit && panvk == null && turnipQa == null) runCatching { ensureFexRootfsExtracted(onLog) }

        // 1) Prefijo Wine + caché Box64
        val dxvk = if (panvk == null && turnipQa == null) null else {
            resolveDxvkTools(log)
                ?: throw WineNotReadyException("No están disponibles las DLL x64 de DXVK.")
        }
        val testMarker = when {
            turnipQa != null -> ".turnip-qa-booted"
            panvkQa -> ".panvk-qa-booted"
            else -> null
        }
        val bootCode = if (dxvk != null) {
            prepareIsolatedGamePrefix(
                effectiveName, prefixHost, dxvk, panvk?.guestDependencyDir ?: turnipQa?.dependencyDir, testMarker, log,
            )
        } else createPrefix(prefixName, is64Bit = is64Bit, onLog = onLog)
        if (bootCode != 0) {
            log("Fallo al crear el prefijo (código $bootCode)")
            return bootCode
        }
        ensureBox64CacheDirs(prefixHost)
        copyArm64ecBackends(prefixHost)
        ensureFexConfig(prefixHost)
        ensureWinlatorCompatPaths()

        // 2) Overlays gráficos (DXVK/VKD3D) si hay motores activos
        if (testMarker == null) {
            try {
                ensureOverlays(effectiveName, onLog)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (panvk != null) throw e
                log("Overlays: ${e.message}")
            }
        }
        if (dxvk != null) {
            val system32 = File(prefixHost, "drive_c/windows/system32")
            val dlls = if (testMarker != null) listOf("d3d11.dll", "dxgi.dll") else
                listOf("d3d9.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll")
            for (dll in dlls) {
                val src = File(dxvk.dlls, dll)
                if (!src.isFile) throw WineNotReadyException("Falta $dll en el DXVK x64 activo.")
                val dest = File(system32, dll)
                if (testMarker != null || !dest.isFile || dest.length() != src.length()) src.copyTo(dest, overwrite = true)
            }
        }

        // 3) Overrides DLL derivados del modo de renderizado + motores activos
        val dllOverrides = resolveDllOverrides(profile)

        // 3.5) Servidor de audio PulseAudio (AAudio) para Wine.
        if (startAudio()) log("[AUDIO] PulseAudio listo (AAudio)") else log("[AUDIO] PulseAudio no arrancó")

        // 4) Ejecución
        val launchArgs = if (panvk != null && !panvkQa &&
            exeHost.name.equals("avakinLife.exe", ignoreCase = true) && "-force-d3d11" !in args
        ) args + "-force-d3d11" else args
        return runGameOnIo(
            prefixName, exeHost, launchArgs, profile, is64Bit,
            dllOverrides, displayConfig, onLog, verifiedGpu, panvk, panvkQa, turnipQa,
        )
    }

    private suspend fun verifyPanvkGameGpu(
        panvk: PanvkDriverSandbox.Candidate,
        engine: ResolvedEngine,
        requireG72: Boolean = false,
    ): VerifiedHardwareGpu {
        val androidGpu = DeviceDetector(resolver.context).detect().gpu
        if (androidGpu?.family != GpuFamily.MALI || engine.box64 == null ||
            resolver.pick(RuntimeResolver.dxvkKind) == null
        ) throw WineNotReadyException("PanVK requiere GPU Mali, Box64 y DXVK.")
        if (requireG72 && !androidGpu.renderer.orEmpty().contains("Mali-G72", ignoreCase = true)) {
            throw WineNotReadyException("Android no identificó la Mali-G72 validada.")
        }
        val env = envFor(null).toMutableMap().apply {
            keys.removeAll { it.startsWith("VK_") }
            remove("LD_PRELOAD")
            remove("DISPLAY")
            remove("WAYLAND_DISPLAY")
            put("VK_ICD_FILENAMES", panvk.manifest)
            put("VK_LOADER_LAYERS_DISABLE", "*")
        }
        val (code, output) = panvkProbeCommand(
            listOf("/usr/bin/vulkaninfo", "--summary"), env, panvk.guestDependencyDir,
        )
        val gpu = HardwareGpuPolicy.vulkan(output, code, requirePanvk = true)
            ?.takeIf { !requireG72 || it.deviceName.equals("Mali-G72 MC3", ignoreCase = true) }
            ?: throw WineNotReadyException("PanVK: " +
                HardwareGpuPolicy.failureSummary(HardwareGraphicsApi.VULKAN, output, code))
        return gpu.copy(icdPath = panvk.manifest)
    }

    private data class QaTurnip(val gpu: VerifiedHardwareGpu, val dependencyDir: String)

    private val isolatedGameWinePaths = mapOf(
        "WINEPREFIX" to "/prefix",
        "HOME" to "/prefix",
        "XDG_RUNTIME_DIR" to "/prefix",
        "DXVK_STATE_PATH" to "/prefix/.dxvk-state",
    )

    private suspend fun prepareIsolatedGamePrefix(
        prefixName: String,
        prefix: File,
        tools: DxvkSmoke,
        dependencyDir: String?,
        testMarker: String?,
        log: (String) -> Unit,
    ): Int = prefixBootstrapMutex.withLock {
        val marker = File(prefix, testMarker ?: ".wine-backend")
        val registry = File(prefix, "system.reg")
        val kernel = File(prefix, "drive_c/windows/system32/kernel32.dll")
        if (testMarker == null) {
            migrateLegacyPrefix(prefix)
            if (hasOtherSharedPrefixBackend()) {
                throw WineNotReadyException("El prefijo existente pertenece a otro backend de Wine.")
            }
        }
        if (registry.isFile && kernel.isFile && (marker.isFile || testMarker == null)) return@withLock 0

        ensureSyswow64(prefix, log)
        val command = prootBase(prefixName, emptyList(), "/").apply {
            addAll(listOf("/usr/bin/timeout", "-k", "2", "175"))
            dependencyDir?.let { addAll(listOf("/usr/bin/env", "LD_LIBRARY_PATH=$it")) }
            addAll(listOf(tools.box64, tools.wine, "wineboot", "-i"))
        }
        val env = envFor(null).toMutableMap().apply {
            putAll(isolatedGameWinePaths)
            put("WINEDEBUG", "-all")
            put("WINEDLLOVERRIDES", "mscoree,mshtml,winemenubuilder.exe=")
        }
        log("[WINEBOOT] Inicializando Wine x64 en /prefix.")
        val code = runner.run(command, env, timeoutMillis = 185_000, onLine = log)
        if (code != 0) return@withLock code
        if (!registry.isFile || !kernel.isFile) {
            throw WineNotReadyException("Wine terminó sin preparar system.reg y kernel32.dll.")
        }
        marker.writeText("x64")
        log("[PANVK] Prefijo Wine x64 listo.")
        0
    }

    // ------------------------------------------------------------------
    //  Entorno, caché Box64 y utilidades
    // ------------------------------------------------------------------

    /** Variables de entorno del kit, del perfil y de Box64. */
    fun envFor(
        profile: GameProfileEntity? = null,
        dllOverrides: List<String> = emptyList(),
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        // Usa el directorio de caché para PRoot-tmp (suele tener mejores permisos)
        val prootTmp = File(resolver.context.cacheDir, "proot-tmp")
        prootTmp.mkdirs()
        put("PROOT_TMP_DIR", prootTmp.absolutePath)
        // box64: silenciar el volcado de CADA dlsym/dlopen (inunda el log y
        // oculta los errores reales). Con 0 solo se registran fallos.
        put("BOX64_DLSYM_ERROR", "0")
        // NOTA: no se preloada libandroid-shmem.so en Wine/box64. Es una
        // biblioteca bionic y el RootFS es glibc, así que ld.so la rechaza
        // ("cannot be preloaded ... ignored"). La memoria compartida se cubre
        // con el bind de /dev/shm.

        // Permite enlaces simbólicos en sistemas de archivos que proot normalmente rechaza
        put("PROOT_LNK_ALLOW", "1")
        // Se permite la aceleración seccomp de PRoot (mucho más rápida que
        // ptrace). Si el kernel/sandbox la rechazara, PRoot cae a ptrace sólo.
        // Resuelve avisos de "program break not found" y ayuda a Wine con el
        // mapeo de memoria en el rango de 32 bits (necesario en muchos kernels).
        put("BOX64_MMAP32BIT", "1")
        // El PRoot de Termux (5.1.107.89) compila la ruta del loader como
        // absoluta de Termux; se reubica aquí y se fuerza con PROOT_LOADER*,
        // además de las bibliotecas dinámicas (libtalloc/libandroid-shmem).
        // Loader de PRoot: se prefiere el del dir nativo (apk_data_file) porque
        // a targetSdk >= 29 no se puede execve app_data_file.
        resolver.prootLoaderFile?.let { put("PROOT_LOADER", it.absolutePath) }
        val dist = resolver.prootDistDir
        if (dist.isDirectory) {
            val libexec = File(dist, "root/libexec/proot")
            if (!containsKey("PROOT_LOADER")) {
                File(libexec, "loader").takeIf { it.isFile }?.let {
                    put("PROOT_LOADER", it.absolutePath)
                }
            }
            File(libexec, "loader32").takeIf { it.isFile }?.let {
                put("PROOT_LOADER_32", it.absolutePath)
            }
            val libDir = listOf(
                File(dist, "root/lib"),
                File(dist, "lib"),
                File(dist, "usr/lib")
            ).firstOrNull { it.isDirectory }

            if (libDir != null) {
                put("LD_LIBRARY_PATH", libDir.absolutePath)
            }
        }
        // --- Entorno fiel a Winlator (rutas ABSOLUTAS a su contenedor) ---
        // El bind de prootBase monta nuestro rootfs en WINLATOR_ROOT, así que
        // estas rutas resuelven a los ficheros de nuestro rootfs.
        val wl = RuntimeResolver.WINLATOR_ROOT
        put("WINEPREFIX", RuntimeResolver.WINLATOR_PREFIX)
        put("WINEARCH", "win64")
        // Solo errores: los canales fixme/warn inundaban el log sin aportar.
        // -all: sin salida de depuración de Wine (cada línea cruza un pipe,
        // se escribe a disco y actualiza estado). Se puede reactivar por juego
        // añadiendo la variable WINEDEBUG=err+all en su perfil.
        put("WINEDEBUG", "-all")
        // esync/fsync dependen de eventfds/futex que PRoot no siempre expone;
        // desactivados por estabilidad (Wine cae a la sincronizacion normal).
        put("WINEESYNC", "0")
        put("WINEFSYNC", "0")
        put("BOX64_NOBANNER", "1")
        // Rendimiento del dynarec. Se pueden desactivar por juego con las
        // variables BOX64_* del perfil si algún título se comporta mal.
        put("BOX64_DYNAREC_BIGBLOCK", "3")
        put("BOX64_DYNAREC_FORWARD", "512")
        put("BOX64_DYNAREC_CALLRET", "1")
        put("BOX64_DYNAREC_SAFEFLAGS", "0")
        put("BOX64_DYNAREC_STRONGMEM", "0")
        // Silencia el trazado de librerias de box64 (nivel por defecto = 1).
        put("BOX64_LOG", "0")
        // Nota: se evitan flags BOX64_DYNAREC_* que rompían Wine 11 x86_64.

        // PATH idéntico al de Winlator (Wine en /opt/wine, box64 en /usr/local/bin).
        put("PATH", "$wl/opt/wine/bin:$wl/usr/local/bin:$wl/usr/bin:/usr/local/bin:/usr/bin:/bin")

        // Temp de Wine en su ruta compilada (resuelta por el bind).
        put("TMPDIR", "$wl/tmp")
        put("TMP", "$wl/tmp")
        put("TEMP", "$wl/tmp")
        put("HOME", RuntimeResolver.WINLATOR_HOME)
        put("USER", "xuser")

        // DISPLAY y XDG_RUNTIME_DIR (Xvfb embebido escucha en :0).
        put("DISPLAY", ":0")
        // Audio: PulseAudio (AAudio) escuchando en el socket del invitado.
        put("PULSE_SERVER", "unix:${PulseAudioManager.GUEST_SOCKET}")
        put("PULSE_LATENCY_MSEC", "60")
        put("XDG_RUNTIME_DIR", "$wl/tmp")

        // Librerías x86_64 invitadas (multiarch de Ubuntu + x86_64-unix de Wine).
        put("BOX64_LD_LIBRARY_PATH", "$wl/lib/x86_64-linux-gnu:/usr/lib/x86_64-linux-gnu:/lib/x86_64-linux-gnu:/usr/lib/wine/x86_64-unix:/usr/x86_64-linux-gnu/lib")

        // El Wine de Winlator espera su servidor de memoria compartida.
        put("ANDROID_SYSVSHM_SERVER", "$wl/tmp/shm")

        // Caché de shaders persistente (Mesa) y de estado (DXVK)
        put("MESA_SHADER_CACHE_PATH", "/shader-cache")
        put("MESA_DISK_CACHE_CREATE_DEVICE", "0")
        put("DXVK_STATE_PATH", "${RuntimeResolver.WINLATOR_PREFIX}/.dxvk-state")

        val fps = profile?.fpsLimit ?: 0
        // DXVK usa DXVK_FRAME_RATE para limitar FPS (DXVK_FPS_LIMIT no existe).
        if (fps > 0) put("DXVK_FRAME_RATE", fps.toString())

        val overrides = buildSet {
            addAll(dllOverrides)
            // Runtime VC++/UCRT siempre builtin: evita copias nativas de 32 bits
            // de repacks que rompen un exe x86_64 con c0000135.
            addAll(REDIST_BUILTIN_OVERRIDES)
            // Sin .NET/mono: evita el diálogo bloqueante de wine-mono.
            addAll(MONO_DISABLE_OVERRIDES)
            if (profile?.dxvkVersion != null) addAll(DXVK_OVERRIDES)
            if (profile?.vkd3dVersion != null) addAll(VKD3D_OVERRIDES)
        }
        if (overrides.isNotEmpty()) put("WINEDLLOVERRIDES", overrides.joinToString(";"))

        decodeEnvVars(profile?.envVarsJson).forEach { (k, v) -> put(k, v) }

        // Box64 por juego
        decodeEnvVars(profile?.box64EnvJson).forEach { (k, v) -> put(k, v) }
        if (profile?.box64Cache != false) {
            put("BOX64_CACHE", BOX64_CACHE_INNER)
            put("BOX64_TEMP_CACHE", BOX64_TEMP_CACHE_INNER)
        }
        val logLevel = profile?.box64LogLevel ?: 0
        if (logLevel > 0) put("BOX64_LOG", logLevel.toString())

        // Aportaciones de los plugins activos (ya tienen prioridad como extras).
        pluginEnvProvider?.invoke().orEmpty().forEach { (k, v) -> put(k, v) }

        // Silencio forzado de box64: su traza (Call to dlsym…) inunda el canal
        // de log y ralentiza la emulación. Se fuerza al final para que ninguna
        // otra fuente lo reactive durante las pruebas.
        put("BOX64_LOG", "0")
    }

    private suspend fun resolveDllOverrides(profile: GameProfileEntity?): List<String> {
        val mode = profile?.renderer?.uppercase()
        val dxvkActive = resolver.pick(RuntimeResolver.dxvkKind) != null
        val vkd3dActive = resolver.pick(RuntimeResolver.vkd3dKind) != null
        return buildList {
            if (mode == "DXVK" || (mode.isNullOrEmpty() && dxvkActive)) addAll(DXVK_OVERRIDES)
            if (mode == "VKD3D" || (mode.isNullOrEmpty() && vkd3dActive)) addAll(VKD3D_OVERRIDES)
        }
    }

    /**
     * Variable de entorno del modo de renderizado seleccionado en el perfil.
     *
     * - VULKAN: `VK_ICD_FILENAMES` apuntando al ICD de Mesa/Turnip instalado.
     * - OPENGL: Zink (GL sobre Vulkan) de Mesa.
     * - SOFTWARE: llvmpipe (software) forzado en libgl/glvnd.
     * - DXVK/VKD3D: base Vulkan + overrides aplicados aparte.
     */
    private suspend fun rendererEnv(renderer: String?): Map<String, String> =
        when (renderer?.uppercase()) {
            "VULKAN", "DXVK", "VKD3D" -> {
                val icd = findIcdInner() ?: return emptyMap()
                mapOf("VK_ICD_FILENAMES" to icd)
            }
            "OPENGL" -> mapOf(
                "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                "GALLIUM_DRIVER" to "zink",
            )
            "SOFTWARE" -> mapOf(
                "MESA_LOADER_DRIVER_OVERRIDE" to "llvmpipe",
                "GALLIUM_DRIVER" to "llvmpipe",
                "LIBGL_ALWAYS_SOFTWARE" to "1",
            )
            else -> emptyMap()
        }

    /**
     * The Mesa Turnip Vulkan ICD targets Qualcomm Adreno. A Mali device must
     * not silently load a Turnip manifest even if an old install remains.
     * An installed Mesa ICD is only a candidate: the real Vulkan hardware
     * device still MUST pass vulkaninfo before game launch.
     */
    private suspend fun findIcdInner(): String? {
        val family = DeviceDetector(resolver.context).detect().gpu?.family
        // The isolated PanVK probe does not establish X11 presentation or DXVK support.
        val kinds = if (family == GpuFamily.ADRENO) {
            listOf(RuntimeResolver.turnipKind, RuntimeResolver.mesaKind)
        } else listOf(RuntimeResolver.mesaKind)
        for (kind in kinds) {
            val version = resolver.pick(kind) ?: continue
            val dir = resolver.engineInstallDir(kind, version.version)
            val icdHost = findIcdFile(dir, depth = 8) ?: continue
            val candidate = innerPathOf(icdHost)
            if (HardwareGpuPolicy.rejectSoftwareName(candidate)) continue
            return candidate
        }
        return null
    }

    private fun findIcdFile(dir: File, depth: Int): File? {
        if (depth <= 0 || !dir.isDirectory) return null
        dir.listFiles()?.forEach { child ->
            if (child.isFile && child.name.endsWith(".json") && child.name.contains("icd", ignoreCase = true)) {
                return child
            }
        }
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                findIcdFile(child, depth - 1)?.let { return it }
            }
        }
        return null
    }

    /**
     * El Wine de Winlator tiene rutas compiladas de su contenedor
     * (`/data/data/com.winlator/files/rootfs/...`). Creamos al menos su `/tmp`
     * como enlace al `/tmp` del guest para que `wineserver` pueda crear su
     * carpeta temporal.
     */
    fun ensureWinlatorCompatPaths() {
        // Los enlaces de rutas compiladas ya NO son necesarios: prootBase monta
        // el rootfs completo en WINLATOR_ROOT. Solo garantizamos los directorios
        // que Wine espera dentro del rootfs (home de usuario y tmp).
        val root = resolver.rootfsDir
        runCatching { File(root, "home/xuser").mkdirs() }
        runCatching { File(root, "tmp").mkdirs() }
        runCatching { File(root, "usr/local/bin").mkdirs() }
    }

    /**
     * Puebla el `syswow64` del prefijo con las DLL de 32 bits (`i386-windows`)
     * si está vacío. Sin esto, Wine no puede cargar el `kernel32.dll` de 32 bits
     * (WoW64) y los juegos i386 fallan con `c0000135`.
     */
    private suspend fun ensureSyswow64(prefixHost: File, log: (String) -> Unit) = withContext(Dispatchers.IO) {
        syswow64Mutex.withLock {
            coroutineContext.ensureActive()
            val sysWow = File(prefixHost, "drive_c/windows/syswow64")
            val i386 = File(resolver.rootfsDir, "opt/wine/lib/wine/i386-windows")
            if (!i386.isDirectory) return@withLock
            val sources = i386.listFiles()?.filter { it.isFile }.orEmpty()
            if (sources.isEmpty()) return@withLock
            sysWow.mkdirs()
            var copied = 0
            var failed = 0
            for (source in sources) {
                coroutineContext.ensureActive()
                val target = File(sysWow, source.name)
                if (target.isFile && target.length() == source.length()) continue
                try {
                    source.copyTo(target, overwrite = true)
                    copied++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                    log("[WOW64] no se pudo copiar ${source.name}: ${e.message}")
                }
            }
            if (failed == 0) log("[WOW64] syswow64 listo: ${sources.size} DLL (${copied} copiadas)")
            else log("[WOW64] syswow64 incompleto: ${sources.size - failed}/${sources.size} DLL disponibles")
        }
    }

    /**
     * Asegura los enlaces de unidades del prefijo. El Wine de Winlator deja
     * `z:` apuntando a su rootfs compilado (`/data/data/com.winlator/...`), con
     * lo que Wine NO puede convertir rutas unix como `/game/...` a DOS (no hay
     * unidad para `/`) → `failed to open ... c0000135`. Se repunta `z:` a `/`
     * (la raíz real del PRoot), que es equivalente en contenido.
     */
    private fun ensureDosDevices(prefixHost: File) {
        val dd = File(prefixHost, "dosdevices")
        runCatching { dd.mkdirs() }
        val c = File(dd, "c:")
        if (!c.exists()) {
            runCatching { java.nio.file.Files.createSymbolicLink(c.toPath(), java.nio.file.Paths.get("../drive_c")) }
        }
        val z = File(dd, "z:")
        val target = runCatching {
            if (z.exists()) java.nio.file.Files.readSymbolicLink(z.toPath()).toString() else null
        }.getOrNull()
        if (target != "/") {
            runCatching { z.delete() }
            runCatching { java.nio.file.Files.createSymbolicLink(z.toPath(), java.nio.file.Paths.get("/")) }
        }
    }

    /**
     * FEX-Emu requiere un RootFS x86-64. Usamos el propio rootfs (ya contiene
     * las librerías amd64) escribiendo `$HOME/.fex-emu/Config.json`.
     */
    fun ensureFexConfig(prefixHost: File) {
        val dir = File(prefixHost, ".fex-emu")
        dir.mkdirs()
        val rootfs = if (resolver.fexRootfsExtracted()) "/tmp/fex-rootfs" else "/"
        runCatching {
            File(dir, "Config.json").writeText(
                "{\n" +
                    "  \"Config\": {\n" +
                    "    \"RootFS\": \"$rootfs\"\n" +
                    "  }\n" +
                    "}\n"
            )
        }
    }

    /**
     * Extrae la imagen squashfs del RootFS de FEX a `runtime/tmp/fex-rootfs`
     * usando `unsquashfs` (paquete `squashfs-tools`). Idempotente.
     */
    suspend fun ensureFexRootfsExtracted(onLog: (String) -> Unit = {}): Boolean {
        val dir = resolver.fexRootfsDir()
        if (File(dir, ".ok").isFile) return true
        val img = resolver.fexRootfsImageFile()
        if (!img.isFile) return false
        val log = teeLog("fex-rootfs", onLog)
        log("Extrayendo RootFS de FEX con unsquashfs (puede tardar)…")
        dir.mkdirs()
        val cmd = prootBase("fex-rootfs", emptyList(), "/tmp").apply {
            add("unsquashfs"); add("-f"); add("-d"); add("/tmp/fex-rootfs"); add("/tmp/fex-rootfs.sqsh")
        }
        val code = runner.run(cmd, envFor(null), timeoutMillis = -1, onLine = log)
        if (code == 0) {
            runCatching { File(dir, ".ok").writeText("ok") }
            runCatching { img.delete() }
            return true
        }
        log("[!] unsquashfs terminó con código $code")
        return false
    }

    /**
     * Hangover: el Wine arm64 busca sus backends de emulación en el prefijo
     * (`C:\windows\system32\libarm64ecfex.dll`, …). Se copian ahí antes de lanzar.
     */
    fun copyArm64ecBackends(prefixHost: File) {
        val src = File(resolver.rootfsDir, "usr/lib/wine/aarch64-windows")
        if (!src.isDirectory) return
        val dst = File(prefixHost, "drive_c/windows/system32")
        // `wow64.dll` lo busca init_wow64 en system32; el resto de builtins
        // (wow64win.dll, win32u.dll…) deben cargarse como builtin, no copiados.
        listOf(
            "wow64.dll",
            "libarm64ecfex.dll", "libwow64fex.dll", "wowbox64.dll",
        ).forEach { name ->
            val file = File(src, name)
            if (file.isFile) {
                dst.mkdirs()
                runCatching { file.copyTo(File(dst, name), overwrite = true) }
            }
        }
        // Limpia copias antiguas que forzaban carga "nativa" de builtins.
        listOf("wow64win.dll", "xtajit64.dll").forEach {
            runCatching { File(dst, it).delete() }
        }
    }

    /** Crea las carpetas de caché de Box64 dentro del prefijo. */
    fun ensureBox64CacheDirs(prefixHost: File) {
        val base = File(prefixHost, ".box64")
        File(base, "cache").mkdirs()
        File(base, "tmp").mkdirs()
        File(prefixHost, ".dxvk-state").mkdirs()
    }

    /** Últimas líneas del log persistente de un prefix. */
    suspend fun logFrom(prefixName: String, maxLines: Int = 300): List<String> =
        RuntimeLog.tail(resolver.logFileFor(prefixName), maxLines)

    /**
     * Decodifica un JSON de variables consistente con [com.harvey.pcruntimeparaandroid.data.ProfileEnvVars]:
     * array de objetos {"name","value"}, de pares ["K","V"] o de cadenas "K=V".
     */
    private fun decodeEnvVars(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val arr = JSONArray(json)
            buildMap {
                for (i in 0 until arr.length()) {
                    when (val item = arr.get(i)) {
                        is String -> item.split('=', limit = 2)
                            .takeIf { it.size == 2 }?.let { put(it[0].trim(), it[1].trim()) }
                        is JSONArray -> if (item.length() >= 2) put(item.getString(0), item.getString(1))
                        is JSONObject -> {
                            val name = item.optString("name")
                            val value = item.optString("value")
                            if (name.isNotBlank()) put(name.trim(), value.trim())
                        }
                        else -> { }
                    }
                }
            }
        }.getOrElse { emptyMap() }
    }

    private fun collectDllDirs(
        dir: File,
        depth: Int,
        x64: MutableList<File>,
        x86: MutableList<File>,
    ) {
        if (depth <= 0 || !dir.isDirectory) return
        when (dir.name) {
            "x64", "lib64", "system32" -> x64 += dir
            "x86", "x32", "syswow64" -> x86 += dir
        }
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) collectDllDirs(child, depth - 1, x64, x86)
        }
    }

    companion object {
        /** Prefijo usado por la prueba de humo de Wine. */
        const val TEST_PREFIX = "wine-test"

        /** Tope de tiempo para `wineboot -i` (bajo box64 es muy lento). */
        const val WINEBOOT_TIMEOUT_MS = 10 * 60 * 1000L

        const val BOX64_CACHE_INNER = "/prefix/.box64/cache"
        const val BOX64_TEMP_CACHE_INNER = "/prefix/.box64/tmp"
        val DXVK_OVERRIDES = listOf(
            "d3d9=native,builtin", "d3d10core=native,builtin",
            "d3d11=native,builtin", "dxgi=native,builtin",
        )
        val VKD3D_OVERRIDES = listOf("d3d12=native,builtin", "dxgi=native,builtin")

        /** Runtime VC++/UCRT forzado a builtin (misma arquitectura que Wine). */
        val REDIST_BUILTIN_OVERRIDES = listOf(
            "msvcp140=b", "msvcp140_1=b", "msvcp140_2=b",
            "vcruntime140=b", "vcruntime140_1=b",
            "concrt140=b", "ucrtbase=b",
        )

        /**
         * Desactiva mscoree (.NET): evita que Wine muestre el diálogo
         * "wine-mono is needed" al arrancar, que bloqueaba la sesión porque
         * todavía no hay entrada táctil para pulsar sus botones.
         */
        val MONO_DISABLE_OVERRIDES = listOf("mscoree=d")
    }
}

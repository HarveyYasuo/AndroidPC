package com.harvey.pcruntimeparaandroid.data.runtime

import android.os.Build
import android.system.Os
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.audio.PulseAudioManager
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    private val gpuRouter by lazy {
        GpuRouter(resolver.context, resolver.rootfsDir, resolver.rootfsMarkerFile())
    }

    /** True cuando la sesión actual se cerró a propósito vía killRun()/limpieza. */
    @Volatile
    private var manualStopRequested = false

    /** Arranca el servidor de audio (idempotente). */
    fun startAudio(): Boolean = runCatching { pulseAudio.start() }.getOrDefault(false)

    fun stopAudio() = runCatching { pulseAudio.stop() }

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
    suspend fun killRuntimeLeftovers() = killRuntimeLeftoversNow()

    /** Versión no suspendida para invocarla desde callbacks de cierre. */
    fun killRuntimeLeftoversNow() {
        // Cierre manual (killRun): no debe confundirse con un crash del juego.
        manualStopRequested = true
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
     * X. `-noreset` evita que el servidor se reinicie cuando wineserver cierra.
     * `-listen tcp` habilita el acceso por loopback (`DISPLAY=127.0.0.1:0`) que
     * necesita Wine en modo FAST, ya que sin PRoot libX11 no ve el socket
     * Unix en `runtime/tmp/.X11-unix`; `-ac` permite la conexión sin auth.
     */
    fun xserverCommand(config: DisplayConfig, allowDisableGlx: Boolean = false): List<String> {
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
            add("-listen"); add("tcp")
            add("-ac")
            add("-noreset")
            if (allowDisableGlx) {
                add("-extension"); add("GLX")
            }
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
    private fun describeWineLibs(loader: File? = null): List<String> {
        val root = resolver.rootfsDir
        // Solo se comprueba el layout que realmente usa el Wine resuelto: no se
        // reportan como "FALTA" ficheros de otras variantes soportadas
        // (opt/wine-devel, Hangover/apt, rootfs interno de Winlator) que esta
        // instalación no necesita.
        val relLoader = loader?.let { f ->
            runCatching {
                f.canonicalFile.toRelativeString(root.canonicalFile).replace(File.separatorChar, '/')
            }.getOrNull()
        }
        val wineRoot = when {
            relLoader?.startsWith("opt/wine-devel/") == true -> "opt/wine-devel"
            relLoader?.startsWith("opt/wine/") == true -> "opt/wine"
            else -> listOf("opt/wine", "opt/wine-devel").firstOrNull { File(root, it).isDirectory }
        }
        val wineRels = if (wineRoot != null) {
            listOf(
                "bin/wine",
                "bin/wineserver",
                "lib/wine/x86_64-windows/msvcrt.dll",
                "lib/wine/x86_64-windows/kernel32.dll",
                "lib/wine/x86_64-windows/ntdll.dll",
                "lib/wine/x86_64-unix/ntdll.so",
                "lib/wine/i386-windows/ntdll.dll",
                "share/wine/wine.inf",
            ).map { "$wineRoot/$it" }
        } else {
            // Wine arm64 de Hangover / paquete del sistema.
            listOf(
                "usr/bin/wine",
                "usr/lib/wine/aarch64-windows/wowbox64.dll",
                "usr/lib/wine/aarch64-windows/libarm64ecfex.dll",
                "usr/lib/wine/aarch64-windows/libwow64fex.dll",
                "usr/lib/wine/aarch64-windows/wow64.dll",
            )
        }
        val rels = wineRels + listOf(
            // Estado del rootfs base (detección de layout multiarch vs Winlator).
            "usr/bin/rm",
            "usr/lib/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "usr/lib/x86_64-linux-gnu/libX11.so.6",
            "usr/lib/x86_64-linux-gnu/libXext.so.6",
            "usr/lib/x86_64-linux-gnu/libfreetype.so.6",
            "usr/lib/x86_64-linux-gnu/libvulkan.so.1",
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
            runCatching { onLog(line) }
            // Espejo a logcat para poder depurar por adb: adb logcat -s WineOut.
            runCatching { android.util.Log.i("WineOut", "[$prefixName] $line") }
            RuntimeLog.append(file, line)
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
        createPrefixOnIo(prefixName, is64Bit, onLog)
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
        if (File(prefixHost, "drive_c").isDirectory) {
            val existing = runCatching { backendMarker.readText().trim() }.getOrDefault("")
            // Igual que 0.2.8: si el prefijo lo creó este backend, se reutiliza.
            if (existing == backend) return 0
            // Prefijo de OTRO backend: se invalida para no mezclar entornos.
            if (existing.isNotEmpty()) {
                runCatching { File(prefixHost, "drive_c").deleteRecursively() }
                runCatching { backendMarker.delete() }
            }
            // Marcador AUSENTE = boot anterior interrumpido: NO se borra (borrar
            // aquí dejaba el prefijo vacío en cada reintento) y se reintenta
            // `wineboot` encima, que ahora puede continuar y terminar.
        }
        val log = teeLog(name, onLog)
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
        describeWineLibs(loader).forEach { log(it) }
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
        log(gpuRouter.resolve("wine-desktop").summary())
        createPrefix(prefix, is64Bit = true, onLog = onLog)
        runCatching { ensureOverlays(prefix, onLog) }
        val audioReady = withContext(Dispatchers.IO) { startAudio() }
        if (audioReady) log("[AUDIO] PulseAudio listo (AAudio)")
        var desktopProcess: Process? = null
        try {
            val desktop = displayConfig?.let { "${it.width}x${it.height}" } ?: "1280x720"
            // Intento sin PRoot (más rápido): preflight `wine --version`. Si falla,
            // se usa el camino clásico con PRoot.
            val fast = fastPreflight(log)
            val env = if (fast) fastEnv(prefix, envFor(null).toMutableMap()) else envFor(null)
            // Primer y único cliente inicial: una app GUI persistente (notepad)
            // en segundo plano. Con X11 ya operativo crea una ventana visible y
            // mantiene viva la sesión; `explorer /desktop` vacío terminaba
            // dejando solo un escritorio negro.
            val cmd = if (fast) {
                val rootfs = resolver.rootfsDir.absolutePath
                fastCommand(listOf("$rootfs/opt/wine/bin/wine", "notepad"))
            } else {
                prootBase(prefix, emptyList(), RuntimeResolver.WINLATOR_ROOT).apply {
                    add(innerPathOf(r.box64!!))
                    add(innerPathOf(r.wine64 ?: r.hangoverWine!!))
                    add("explorer")
                    add("/desktop=shell,$desktop")
                }
            }
            log(
                "[WINE] escritorio de prueba: $desktop" +
                    if (fast) " (sin PRoot; sesión con notepad)" else " (PRoot)",
            )
            if (!hasDisplaySocket(env)) {
                log(
                    "[WINE] abortando: no hay servidor X para DISPLAY=${env["DISPLAY"]}. " +
                        "Sin pantalla, Wine relanza explorer.exe en bucle y agota la memoria.",
                )
                return -2
            }
            val proc = runCatching {
                ProcessBuilder(cmd).apply {
                    environment().clear()
                    environment().putAll(env)
                    redirectErrorStream(true)
                    redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                }.start()
            }.getOrElse { e ->
                log("[WINE] no se pudo lanzar explorer: ${e.message}")
                return 1
            }
            desktopProcess = proc
            // Drenar la salida en un hilo daemon para no llenar/bloquear el pipe.
            Thread {
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> if (line.isNotBlank()) log(line) }
                    }
                }
            }.apply {
                isDaemon = true
                name = "wine-desktop-log"
                start()
            }
            val startedAt = System.nanoTime()
            var missingSinceNanos: Long? = null
            while (currentCoroutineContext().isActive) {
                val wineserverAlive = isProcessNamedAlive("wineserver")
                val explorerAlive = isProcessNamedAlive("explorer.exe")
                // Durante el arranque en frío el cliente lanzado sigue vivo
                // mientras wineserver/services/explorer todavía se inicializan.
                val launcherAlive = proc.isAlive
                if (wineserverAlive || explorerAlive || launcherAlive) {
                    missingSinceNanos = null
                } else {
                    // Margen de gracia (~1.5 s) por si wineserver/explorer aún
                    // están arrancando tras lanzar el cliente.
                    val now = System.nanoTime()
                    val since = missingSinceNanos ?: now.also { missingSinceNanos = it }
                    if (now - since >= 1_500_000_000L) {
                        val elapsed = (now - startedAt) / 1_000_000
                        log("[WINE] sesión terminada (wineserver/explorer.exe ausentes tras ${elapsed}ms)")
                        return 1
                    }
                }
                delay(500)
            }
            return 0
        } finally {
            // Al cancelar/salir desde la UI se detiene el audio y se eliminan
            // todos los restos Wine/Xvfb sin depender de corrutinas canceladas.
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { desktopProcess?.takeIf { it.isAlive }?.destroy() }
                stopAudio()
                runCatching { killRuntimeLeftoversNow() }
            }
        }
    }

    /** ¿Sigue vivo algún proceso con [name] (comm en /proc) del mismo UID? */
    private fun isProcessNamedAlive(name: String): Boolean {
        val myUid = android.os.Process.myUid()
        val myPid = android.os.Process.myPid()
        return File("/proc").listFiles()?.any { p ->
            val pid = p.name.toIntOrNull() ?: return@any false
            if (pid == myPid) return@any false
            val comm = runCatching { File(p, "comm").readText().trim() }.getOrNull() ?: return@any false
            if (comm != name) return@any false
            val uid = runCatching {
                File(p, "status").readLines()
                    .firstOrNull { it.startsWith("Uid:") }
                    ?.split('\t', ' ')
                    ?.filter { it.isNotBlank() }
                    ?.getOrNull(1)
                    ?.toIntOrNull()
            }.getOrNull()
            uid == myUid
        } ?: false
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
    private var fastPreflightResult: Boolean? = null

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

    /**
     * Ruta de búsqueda de librerías **nativas arm64** para el Box64 Bionic.
     * Solo `bionic-libs/` (dedicada, dentro del rootfs) y `/system/lib64`
     * (Vulkan/EGL/OpenSL/AAudio del sistema): nunca los directorios glibc
     * del rootfs (`lib/aarch64-linux-gnu`, `usr/lib/aarch64-linux-gnu`),
     * cuyos `.so` crashean al dlopen() dentro del proceso Bionic por
     * choque de ABI (ver el filtro `elf_is_glibc_linked` en Box64).
     * Las librerías x86_64 del invitado siguen yendo por
     * `BOX64_LD_LIBRARY_PATH` en [fastEnv].
     */
    private fun fastLibs(): String {
        val rootfs = resolver.rootfsDir.absolutePath
        val bionicLibs = File(resolver.rootfsDir, "bionic-libs")
        runCatching { bionicLibs.mkdirs() }
        return "${bionicLibs.absolutePath}:/system/lib64"
    }

    /** Entorno para Wine sin PRoot: todas las rutas son las reales del host. */
    private fun fastEnv(
        prefixName: String,
        base: MutableMap<String, String>,
        profile: GameProfileEntity? = null,
        exeHost: File? = null,
        renderer: String? = null,
    ): MutableMap<String, String> {
        val rootfs = resolver.rootfsDir.absolutePath
        val tmp = File(resolver.runtimeDir, "tmp").absolutePath
        val prefix = resolver.prefixDir(prefixName).absolutePath
        base["WINEPREFIX"] = prefix
        base["WINEDATADIR"] = "$rootfs/opt/wine/share/wine"
        base["WINEDLLPATH"] = "$rootfs/opt/wine/lib/wine"
        base["WINELOADER"] = "$rootfs/opt/wine/bin/wine"
        base["WINESERVER"] = "$rootfs/opt/wine/bin/wineserver"
        base["HOME"] = "$rootfs/home/xuser"
        // Sin PRoot libX11 busca el display en /tmp/.X11-unix (no en
        // runtime/tmp/.X11-unix), así que se usa el TCP de Xvfb (-listen tcp)
        // en loopback y sin Xauthority (-ac).
        base["DISPLAY"] = "127.0.0.1:0"
        base["XAUTHORITY"] = ""
        // Fase 9.3: sin LANG, el glibc invitado llama a nl_langinfo(CODESET) y
        // Bionic devuelve un nombre de día ("Saturday"); Wine lo interpreta
        // como charset y aborta el boot del prefijo. C.UTF-8 existe en Bionic.
        base["LANG"] = "C.UTF-8"
        base["LC_ALL"] = "C.UTF-8"
        // fontconfig compila la ruta /etc/fonts/fonts.conf, que en FAST no
        // existe (el rootfs cuelga de app_data). Sin esto Wine no encuentra
        // ninguna fuente y falla al crear el driver gráfico. Solo se define si
        // el rootfs trae realmente la configuración.
        resolver.fastFontConfigPath()?.let { base["FONTCONFIG_PATH"] = it }
        resolver.fastFontConfigFile()?.let { base["FONTCONFIG_FILE"] = it }
        base["TMPDIR"] = tmp
        // Fase 9.3: wineserver hardcodes /tmp/.wine-<uid> and Android has
        // no /tmp; Box64 remaps guest /tmp paths to BOX64_TMPDIR.
        runCatching { File(tmp).mkdirs() }
        base["BOX64_TMPDIR"] = tmp
        // En FAST no existe /prefix (montaje de PRoot): usar el prefijo real.
        base["BOX64_CACHE"] = File(prefix, ".box64/cache").absolutePath
        base["BOX64_TEMP_CACHE"] = File(prefix, ".box64/tmp").absolutePath
        base["TMP"] = tmp
        base["TEMP"] = tmp
        base["XDG_RUNTIME_DIR"] = tmp
        base["PATH"] = "$rootfs/opt/wine/bin:$rootfs/usr/local/bin:$rootfs/usr/bin:/system/bin:/system/xbin"
        // LD_LIBRARY_PATH queda solo con librerías Bionic (nunca
        // aarch64-linux-gnu glibc); las x86_64 del invitado van por Box64.
        base["LD_LIBRARY_PATH"] = fastLibs()
        base["BOX64_LD_LIBRARY_PATH"] =
            "${resolver.fastBox64LibraryPath()}:$rootfs/opt/wine/lib/wine/x86_64-unix"
        base["PULSE_SERVER"] = "unix:$tmp/.sound/PS0"
        base["MESA_SHADER_CACHE_PATH"] = resolver.shaderCacheHost.absolutePath
        base["DXVK_STATE_PATH"] = File(prefix, ".dxvk-state").absolutePath
        // Mismo enrutamiento GPU que envFor(), con rutas reales del host.
        applyGpuRouting(
            base,
            profile,
            hostPaths = true,
            exeHost = exeHost,
            renderer = renderer ?: profile?.renderer,
        )
        // En FAST no existe /engines ni la raíz / del rootfs: traducir los
        // ICDs de Vulkan a rutas reales del host y, si su library_path apunta
        // a una ruta de PRoot (/engines/... o /usr/...), generar un JSON
        // ajustado en runtime/tmp junto al ICD original.
        fastTranslateVulkanIcds(tmp, base)
        val shmDir = File(tmp, "shm")
        runCatching { shmDir.mkdirs() }
        base["ANDROID_SYSVSHM_SERVER"] = shmDir.absolutePath
        base["BOX64_SYSVSHM_DIR"] = shmDir.absolutePath
        listOf(
            "PROOT_TMP_DIR", "PROOT_LOADER", "PROOT_LOADER_32",
            "PROOT_LNK_ALLOW", "PROOT_NO_SECCOMP", "PROOT_SHM",
        ).forEach { base.remove(it) }
        // Fase 9.3: BOX64_MMAP32BIT=1 (que envFor pone para el camino PRoot)
        // hace que explorer.exe reciba WM_CLOSE y salga a los ~25 s en FAST
        // (verificado en diagnóstico aislado con/sin la variable). Fuera.
        base.remove("BOX64_MMAP32BIT")
        // Diagnóstico temporal de pantalla en FAST: desactivar primero todos
        // los canales (Wine activa FIXME/ERR por defecto) y dejar solo
        // errores reales de winediag y x11drv.
        base["WINEDEBUG"] = "-all,err+winediag,err+x11drv"
        return base
    }

    /** Traduce una ruta del layout de PRoot a su ruta real en el host para FAST. */
    private fun fastHostPathForGuestPath(path: String): String {
        val normalized = path.replace('\\', '/')
        val enginesRoot = resolver.enginesHost.absolutePath
        if (normalized == "/engines") return enginesRoot
        if (normalized.startsWith("/engines/")) {
            return File(enginesRoot, normalized.removePrefix("/engines/")).absolutePath
        }
        val rootfs = resolver.rootfsDir.absolutePath
        val rootfsPrefixes = listOf(
            "/usr/", "/lib/", "/lib64/", "/bin/", "/sbin/", "/etc/", "/opt/", "/var/",
        )
        if (rootfsPrefixes.any { normalized.startsWith(it) }) {
            return rootfs + normalized
        }
        return path
    }

    /**
     * Ajusta un ICD JSON para FAST. Si el fichero referenciado por
     * VK_ICD_FILENAMES está en una ruta de PRoot se traduce al host; si su
     * `library_path` también apunta a PRoot, se escribe una copia en
     * `runtime/tmp/vulkan-icd/` con la ruta real del host.
     */
    private fun fastTranslateIcdJson(path: String, tmp: String): String {
        val hostPath = fastHostPathForGuestPath(path)
        val hostFile = File(hostPath)
        if (!hostFile.isFile || !hostFile.name.endsWith(".json", ignoreCase = true)) {
            return hostPath
        }
        return runCatching {
            val obj = JSONObject(hostFile.readText())
            val lib = obj.optString("library_path", "")
            if (lib.isBlank()) return hostPath
            val mappedLib = fastHostPathForGuestPath(lib)
            if (mappedLib == lib) return hostPath
            obj.put("library_path", mappedLib)
            val outDir = File(tmp, "vulkan-icd").apply { mkdirs() }
            val digest = Integer.toHexString(hostFile.absolutePath.hashCode())
            val out = File(outDir, "$digest-${hostFile.name}")
            out.writeText(obj.toString(2))
            out.absolutePath
        }.getOrDefault(hostPath)
    }

    private fun fastTranslateVulkanIcds(tmp: String, base: MutableMap<String, String>) {
        for (key in listOf(GpuRouter.VK_ICD_FILENAMES, GpuRouter.VK_DRIVER_FILES)) {
            val raw = base[key] ?: continue
            if (raw.isBlank()) continue
            val translated = raw.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(":") { fastTranslateIcdJson(it, tmp) }
            base[key] = translated
        }
    }

    /**
     * Un perfil "pide escritorio virtual" cuando define explícitamente alguna
     * de estas variables en su lista de entorno (WINE_DESKTOP, etc.) con un
     * valor activo. Si no se pide, FAST evita el `wine reg add` de ~6 s.
     */
    private fun wantsVirtualDesktop(profile: GameProfileEntity?): Boolean {
        val vars = decodeEnvVars(profile?.envVarsJson)
        val keys = listOf("WINE_DESKTOP", "WINE_VIRTUAL_DESKTOP", "VIRTUAL_DESKTOP")
        for ((key, value) in vars) {
            if (keys.none { it.equals(key, ignoreCase = true) }) continue
            val raw = value.trim()
            if (raw.isEmpty()) continue
            val lower = raw.lowercase()
            if (lower in setOf("0", "false", "no", "off", "none", "disabled")) continue
            return true
        }
        return false
    }

    /**
     * Fija el escritorio virtual `shell` con el tamaño de Xvfb para que
     * services.exe cree el único explorer con esa geometría. Se ejecuta
     * `wine reg add` en cada inicio de sesión FAST aunque exista el marcador
     * `.wine-desktop`, porque ese arranque de Wine dispara wineserver,
     * services.exe y explorer.exe para la espera en /proc.
     */
    private suspend fun ensureWineDesktopRegistry(
        prefixName: String,
        desktop: String,
        env: Map<String, String>,
        log: (String) -> Unit,
    ) {
        val prefixHost = resolver.prefixDir(prefixName)
        val marker = File(prefixHost, ".wine-desktop")
        val rootfs = resolver.rootfsDir.absolutePath
        val code = runCatching {
            runner.run(
                fastCommand(
                    listOf(
                        "$rootfs/opt/wine/bin/wine", "reg", "add",
                        "HKCU\\Software\\Wine\\Explorer\\Desktops",
                        "/v", "shell", "/t", "REG_SZ", "/d", desktop, "/f",
                    ),
                ),
                env,
                timeoutMillis = 30_000,
            ) { line -> if (line.isNotBlank()) log("[DESKTOP] $line") }
        }.getOrElse { e ->
            log("[DESKTOP] no se pudo fijar el tamaño: ${e.message}")
            -1
        }
        if (code == 0) {
            runCatching { marker.writeText(desktop) }
        } else {
            log("[DESKTOP] reg add devolvió $code; se continúa con el escritorio por defecto")
        }
    }

    /**
     * Comprueba que el socket X de `DISPLAY=:N` existe antes de lanzar Wine.
     *
     * El servidor X embebido vive en `runtime/tmp/.X11-unix`: PRoot monta ese
     * directorio como `/tmp`, y en modo rápido Box64 lo usa como
     * `BOX64_TMPDIR`. Si Xvfb no arrancó, Wine inicia su shell
     * (`explorer.exe /desktop`) una y otra vez; en un móvil eso termina en
     * OOM y reinicio. Mejor abortar con un mensaje claro.
     */
    private fun hasDisplaySocket(env: Map<String, String>): Boolean {
        val display = env["DISPLAY"] ?: return true
        if (!display.startsWith(":")) return true // servidor remoto/TCP
        val number = display.removePrefix(":").substringBefore('.').toIntOrNull() ?: return true
        val embedded = File(resolver.runtimeDir, "tmp/.X11-unix/X$number")
        if (embedded.exists()) return true
        return File("/tmp/.X11-unix/X$number").exists()
    }

    /** `libbox64bionic.so` (Bionic) → <invocación>, sin PRoot ni loader. */
    private fun fastCommand(invocation: List<String>): MutableList<String> {
        val box64 = resolver.nativeBinary("libbox64bionic.so")
            ?: throw RuntimeKitException("Falta libbox64bionic.so (Bionic)")
        return mutableListOf(box64.absolutePath).apply { addAll(invocation) }
    }

    /**
     * Comprueba que los binarios del modo FAST están presentes sin lanzar
     * procesos extra (`box64 --version`/`wine --version` añadían ~1-2 s por
     * arranque). Si falta algo, se usa PRoot como siempre.
     */
    private suspend fun fastPreflight(log: (String) -> Unit): Boolean {
        fastPreflightResult?.let { return it }
        val ready = fastLaunchReady()
        fastPreflightResult = ready
        if (!ready) log("[FAST] preflight fallido: faltan libbox64bionic.so/rootfs; usando PRoot")
        return ready
    }

    /**
     * Desactiva servicios auxiliares de Wine que no hacen falta para jugar y
     * consumen mucha RAM bajo Box64 (Eventlog/svchost, PlugPlay y los drivers
     * de bus/Bluetooth/HID que lanzan winedevice.exe). Se aplica una sola vez
     * por prefijo; si el prefijo se recrea, el marcador desaparece y se repite.
     */
    private suspend fun ensureAuxServicesTuned(prefixName: String, log: (String) -> Unit) {
        val prefixHost = resolver.prefixDir(prefixName)
        val marker = File(prefixHost, ".aux-services-tuned")
        if (marker.isFile) return
        val code = runCatching { importRegistry(prefixName, AUX_SERVICE_EDITS) }.getOrElse { e ->
            log("[AUX] no se pudieron aplicar los ajustes de servicios: ${e.message}")
            -1
        }
        if (code == 0) {
            runCatching { marker.writeText("1") }
            log("[AUX] servicios auxiliares desactivados (Eventlog, PlugPlay, winebth/bus/hid)")
        } else {
            log("[AUX] reg import devolvió $code; se continúa sin desactivar servicios")
        }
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

        // 1. Limpiar repositorios duplicados y configurar fuentes para Ubuntu Noble (24.04)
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
                deb [arch=arm64] http://ports.ubuntu.com/ubuntu-ports noble main restricted universe multiverse
                deb [arch=arm64] http://ports.ubuntu.com/ubuntu-ports noble-updates main restricted universe multiverse
                deb [arch=arm64] http://ports.ubuntu.com/ubuntu-ports noble-security main restricted universe multiverse
                
                # Fuentes oficiales para AMD64 (Invitado x86_64)
                deb [arch=amd64] http://archive.ubuntu.com/ubuntu noble main restricted universe multiverse
                deb [arch=amd64] http://archive.ubuntu.com/ubuntu noble-updates main restricted universe multiverse
                deb [arch=amd64] http://archive.ubuntu.com/ubuntu noble-security main restricted universe multiverse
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
            listOf("apt-get", "update") to "Actualizando catálogos de software (Ubuntu)...",
            // SALTADO: apt-get upgrade (causa Permission denied en enlaces duros de paquetes core en PRoot)
            listOf("apt-get", "install", "-y", "--no-install-recommends", 
                "-o", "Dpkg::Options::=--force-confold", "-o", "Dpkg::Options::=--force-confdef",
                "libc6:amd64", "libvulkan1:amd64",
                "libx11-6:amd64", "libxext6:amd64", "libxinerama1:amd64", "libxcursor1:amd64",
                "libx11-6:amd64", "libxext6:amd64", "libxinerama1:amd64", "libxcursor1:amd64",
                "libxrandr2:amd64", "libxi6:amd64", "libxcomposite1:amd64", "libxfixes3:amd64",
                "libxrender1:amd64", "libxxf86vm1:amd64", "libfreetype6:amd64", "libfontconfig1:amd64",
                "libgl1:amd64", "libegl1:amd64", "libgbm1:amd64", "xauth", "x11-utils",
                // Audio de Wine (mmdevapi dlopen-ea libpulse/libasound) y dbus.
                "libpulse0:amd64", "libasound2t64:amd64", "libdbus-1-3:amd64",
                // Librerías NATIVAS arm64 para el Wine arm64 de Hangover (X11, GL/EGL,
                // Vulkan y Mesa para render, incl. drivers de software/DRI).
                "libx11-6", "libxext6", "libxinerama1", "libxcursor1", "libxrandr2",
                "libxi6", "libxcomposite1", "libxfixes3", "libxrender1", "libxxf86vm1",
                "libxkbcommon0", "libegl1", "libgles2", "libgl1", "libglx-mesa0",
                "libgl1-mesa-dri", "libgbm1", "libvulkan1", "mesa-vulkan-drivers",
                "vulkan-tools",
                "libfreetype6", "libfontconfig1", "squashfs-tools",
                // NO se instala el paquete `xvfb`: `/usr/bin/Xvfb` es un bind de
                // PRoot (nuestro libxvfb.so) y dpkg falla al intentar reemplazarlo
                // ("unable to make backup link ... Operation not permitted").
                // PERO sí sus dependencias: el Xvfb nativo enlaza con
                // libunwind.so.8 (libunwind8) y usa libxfont2/libfontenc1/libpixman.
                "xserver-common", "libunwind8", "libxfont2", "libfontenc1", "libpixman-1-0")
                to "Instalando librerías gráficas (x86_64 y arm64), Vulkan/Mesa, servidor X y utilidades..."
        )

        for ((args, msg) in steps) {
            log("\n\n[PASO] $msg")
            log("Comando: ${args.joinToString(" ")}")
            val cmd = prootBase("system-setup", emptyList(), "/").apply { addAll(args) }
            var res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)

            // Refresco + reintento único para instalaciones de apt: es el fallo típico
            // cuando el índice de arm64 (ports.ubuntu.com) no cargó y saltan
            // "Unable to locate package libxfont2 / libfontenc1 / libpixman-1-0".
            if (res != 0 && args.size > 1 && args[0] == "apt-get" && args[1] == "install") {
                log("\n[!] La instalación falló; refrescando catálogos y reintentando una vez…")
                runCatching {
                    runner.run(
                        prootBase("system-setup", emptyList(), "/").apply { add("apt-get"); add("update") },
                        env,
                        timeoutMillis = -1,
                        onLine = log,
                    )
                }
                res = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
            }

            if (res != 0 && args[1] != "update") {
                log("\n[!] ERROR CRÍTICO en el paso: $msg (Código $res)")
                log("[i] Si el error es «Unable to locate package», revisa la conexión al repositorio arm64 (ports.ubuntu.com).")
                return res
            }
        }
        return 0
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

    private suspend fun runGameOnIo(
        prefixName: String,
        exeHost: File,
        args: List<String>,
        profile: GameProfileEntity?,
        is64Bit: Boolean,
        dllOverrides: List<String>,
        displayConfig: DisplayConfig?,
        onLog: (String) -> Unit,
    ): Int {
        runCatching { installer.repairExecutableBits() }
            .onFailure { if (it is CancellationException) throw it }
        manualStopRequested = false
        val r = resolvedOrThrow()
        val useHangover = !is64Bit && r.hangoverWine != null
        val name = if (useHangover) "$prefixName-a64" else prefixName
        val log = teeLog(name, onLog)
        preparePanvkRoute(log)
        val loader = if (useHangover) r.hangoverWine!! else r.wine64!!
        // La radiografía del kit ([diag]) solo se emite en testWine/first-boot;
        // repetirla en cada lanzamiento solo llenaba el log con ruido.
        val parent = exeHost.parentFile?.absolutePath ?: exeHost.absolutePath
        val gameBind: Pair<String, String> = parent to "/game"
        val inner = "/game/${exeHost.name}"
        runCatching { disableWrongArchRedistDlls(exeHost, log) }
            .onFailure { log("[SANITIZE] no se pudo analizar la carpeta del juego: ${it.message}") }
        runCatching { ensureDosDevices(resolver.prefixDir(name)) }
        ensureSyswow64(resolver.prefixDir(name), log)
        ensureAuxServicesTuned(name, log)

        // 64 bits → Wine x86_64 bajo FEX (o box64); 32 bits → Wine arm64 Hangover.
        val emulator = if (is64Bit) (r.box64 ?: r.fex) else (r.box86 ?: r.fex ?: r.box64)
        // Escritorio virtual de Wine: en Xvfb los cambios de modo/ResizeBuffers
        // fallan y la ventana queda negra. Un desktop fijo (1280x720) estabiliza
        // el swapchain. El exe se pasa como ruta Windows (Z:\game\...).
        val desktop = displayConfig?.let { "${it.width}x${it.height}" } ?: "1280x720"
        // FAST (sin PRoot) queda pospuesto: el build Bionic no completa el
        // arranque de DOOM y el camino PRoot + Box64 glibc con Rust core ya es
        // funcional. Se mantiene el código FAST para retomarlo más adelante.
        val fast = false
        val winPath = if (fast) {
            "Z:" + exeHost.absolutePath.replace('/', '\\')
        } else {
            "Z:\\game\\${exeHost.name}"
        }
        // Si DXVK/VKD3D están instalados, forzar su uso (native) aunque el
        // perfil no lo especifique; si no, Wine carga wined3d builtin.
        val dxvkInstalled = runCatching { resolver.pick(RuntimeResolver.dxvkKind) }.getOrNull() != null
        val vkd3dInstalled = runCatching { resolver.pick(RuntimeResolver.vkd3dKind) }.getOrNull() != null
        val effectiveOverrides = buildList {
            addAll(dllOverrides)
            if (dxvkInstalled) addAll(DXVK_OVERRIDES)
            if (vkd3dInstalled) addAll(VKD3D_OVERRIDES)
        }
        if (dxvkInstalled) log("[OVERLAY] DXVK instalado: d3d9/10/11/dxgi = native")
        val env = envFor(profile, effectiveOverrides).toMutableMap().apply {
            runCatching { rendererEnv(profile?.renderer) }.getOrDefault(emptyMap()).forEach { (k, v) -> put(k, v) }
            // WINEARCH se deja SIEMPRE en win64: el Wine WoW64 de WineHQ no
            // admite 'win32' (los juegos de 32 bits corren por WoW64 dentro del
            // prefijo de 64 bits). Forzarlo causaba "WINEARCH is set to 'win32'
            // but this is not supported in wow64 mode" y cuelgue en negro.
            put("WINEARCH", "win64")
            // Display por defecto para salida gráfica a servidores X externos
            put("DISPLAY", ":0")
        }
        // Reafirma el enrutamiento tras rendererEnv() para que el ICD elegido
        // (o el override manual) no quede pisado por una sola variable.
        val gameKey = profile?.gameId ?: exeHost.name
        val renderer = effectiveRenderer(profile)
        val gpuRoute = applyGpuRouting(
            env,
            profile,
            hostPaths = false,
            exeHost = exeHost,
            renderer = renderer,
        )
        if (fast) fastEnv(name, env, profile, exeHost, renderer)
        log(gpuRoute.summary())
        val cmd = if (fast) {
            val rootfs = resolver.rootfsDir.absolutePath
            // Evita el segundo explorer.exe en FAST: services.exe crea el
            // escritorio principal y aquí se lanza directamente el ejecutable
            // del juego para mantener la sesión. El reg add solo se hace si el
            // perfil pide escritorio virtual (ahorra ~6 s de arranque).
            if (wantsVirtualDesktop(profile)) {
                ensureWineDesktopRegistry(name, desktop, env, log)
                log("[FAST] lanzando sin PRoot (escritorio virtual solicitado por el perfil)")
            } else {
                log("[FAST] lanzando sin PRoot (sin escritorio virtual; se omite reg add)")
            }
            fastCommand(listOf("$rootfs/opt/wine/bin/wine", winPath) + args)
        } else {
            val profileLibraryPath = decodeEnvVars(profile?.box64EnvJson)["LD_LIBRARY_PATH"]
                ?.trim()?.takeIf { it.isNotEmpty() }
            prootBase(name, listOf(gameBind), RuntimeResolver.WINLATOR_ROOT).apply {
                // Solo el invitado Wine/juego recibe el deps/ de PanVK; Xvfb no.
                // No se concatena el LD_LIBRARY_PATH del host PRoot (proot-dist/root/lib).
                gpuRoute.guestDependencyDir?.let { deps ->
                    val guestLibraryPath = if (profileLibraryPath != null) {
                        "$deps:$profileLibraryPath"
                    } else {
                        deps
                    }
                    add("/usr/bin/env")
                    add("LD_LIBRARY_PATH=$guestLibraryPath")
                }
                if (!useHangover && emulator != null) add(innerPathOf(emulator))
                add(innerPathOf(loader))
                add("explorer")
                add("/desktop=shell,$desktop")
                add(winPath)
                addAll(args)
            }
        }
        if (!hasDisplaySocket(env)) {
            log(
                "[WINE] abortando: no hay servidor X para DISPLAY=${env["DISPLAY"]}. " +
                    "Sin pantalla, Wine relanza explorer.exe en bucle y agota la memoria.",
            )
            return -2
        }
        val exitCode = runner.run(cmd, env, timeoutMillis = -1, onLine = log)
        val killedBySignal = exitCode == 137 || exitCode == 143
        if (gpuRoute.hardwareIcd && !gpuRoute.manualOverride &&
            !manualStopRequested && !killedBySignal && exitCode != 0
        ) {
            gpuRouter.recordFailure(gameKey, gpuRoute.icdGuestPath)
        }
        return exitCode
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
        log(gpuRouter.resolve("wine-test").summary())
        r.box64?.let { log(describeBinary("box64", it)) } ?: log("[BOX64] MISSING")
        (r.wine64 ?: r.hangoverWine)?.let { log(describeBinary("wine", it)) } ?: log("[WINE] MISSING")
        log(describeNls())
        describeWineLibs(r.wine64 ?: r.hangoverWine).forEach { log(it) }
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

    /** Orquesta el arranque completo de un juego con su perfil. */
    suspend fun launchGame(
        prefixName: String,
        exeHost: File,
        is64Bit: Boolean = true,
        args: List<String> = emptyList(),
        profile: GameProfileEntity? = null,
        displayConfig: DisplayConfig? = null,
        onLog: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        launchGameOnIo(prefixName, exeHost, is64Bit, args, profile, displayConfig, onLog)
    }

    private suspend fun launchGameOnIo(
        prefixName: String,
        exeHost: File,
        is64Bit: Boolean,
        args: List<String>,
        profile: GameProfileEntity?,
        displayConfig: DisplayConfig?,
        onLog: (String) -> Unit,
    ): Int {
        val engine = resolve()
        // 32 bits con Hangover usa un prefijo propio (Wine arm64 distinto).
        val useHangover = !is64Bit && engine.hangoverWine != null
        val effectiveName = if (useHangover) "$prefixName-a64" else prefixName
        val log = teeLog(effectiveName, onLog)
        val prefixHost = resolver.prefixDir(effectiveName)

        // 0) RootFS de FEX (solo 64 bits, si FEX está instalado).
        if (is64Bit) runCatching { ensureFexRootfsExtracted(onLog) }

        // 1) Prefijo Wine + caché Box64
        val bootCode = createPrefix(prefixName, is64Bit = is64Bit, onLog = onLog)
        if (bootCode != 0) {
            log("Fallo al crear el prefijo (código $bootCode)")
            return bootCode
        }
        ensureBox64CacheDirs(prefixHost)
        copyArm64ecBackends(prefixHost)
        ensureFexConfig(prefixHost)
        ensureWinlatorCompatPaths()

        // 2) Overlays gráficos (DXVK/VKD3D) si hay motores activos
        runCatching { ensureOverlays(effectiveName, onLog) }
            .onFailure { e -> log("Overlays: ${e.message}") }

        // 3) Overrides DLL derivados del modo de renderizado + motores activos
        val dllOverrides = resolveDllOverrides(profile)

        // 3.5) Servidor de audio PulseAudio (AAudio) para Wine.
        if (startAudio()) log("[AUDIO] PulseAudio listo (AAudio)") else log("[AUDIO] PulseAudio no arrancó")

        // 4) Ejecución
        return try {
            runGame(prefixName, exeHost, args, profile, is64Bit, dllOverrides, displayConfig, onLog)
        } finally {
            stopAudio()
        }
    }

    // ------------------------------------------------------------------
    //  Entorno, caché Box64 y utilidades
    // ------------------------------------------------------------------

    /**
     * Helper compartido por envFor() (PRoot) y fastEnv() (host): inyecta el
     * mismo ICD de GpuRouter, respetando siempre el override manual del perfil.
     */
    private fun applyGpuRouting(
        env: MutableMap<String, String>,
        profile: GameProfileEntity?,
        hostPaths: Boolean,
        exeHost: File? = null,
        renderer: String? = profile?.renderer,
    ): GpuRoute = gpuRouter.applyToEnv(
        env = env,
        gameId = profile?.gameId ?: exeHost?.name,
        manualVars = decodeEnvVars(profile?.box64EnvJson),
        hostPaths = hostPaths,
        renderer = renderer,
    )

    /**
     * Valida en PRoot el bundle PanVK-kbase empaquetado y deja el ICD listo
     * para la rama MALI de GpuRouter. Solo se activa en los dispositivos y
     * kernels exactos ya validados; si falla, GpuRouter cae a lvp.
     */
    private suspend fun preparePanvkRoute(log: (String) -> Unit) {
        val startNanos = System.nanoTime()
        val uname = runCatching { Os.uname() }.getOrNull()
        if (uname == null || !PanvkDriverSandbox.supportsDefaultDevice(
                Build.MODEL, Build.BOARD, Build.HARDWARE, Build.VERSION.SDK_INT,
                uname.release, uname.version,
            )
        ) {
            gpuRouter.clearValidatedPanvk()
            return
        }
        val vulkanInfo = File(resolver.rootfsDir, "usr/bin/vulkaninfo")
        if (!vulkanInfo.isFile) {
            gpuRouter.clearValidatedPanvk()
            log("[PANVK] Falta /usr/bin/vulkaninfo en el rootfs (paquete vulkan-tools). " +
                "Vuelve a ejecutar 'Preparar RootFS'; fallback directo a lvp sin PRoot.")
            return
        }
        val fingerprint = Build.FINGERPRINT ?: ""
        val kernelRelease = uname.release
        val kernelVersion = uname.version
        val rootfsVersion = runCatching {
            resolver.rootfsMarkerFile().takeIf { it.isFile }?.readText()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: resolver.rootfsDir.lastModified().toString()
        }.getOrDefault("unknown")
        val bundleId = PanvkDriverSandbox.BUNDLED_HASH
        val assetSha256 = BuildConfig.PANVK_ASSET_SHA256
        val sandbox = PanvkDriverSandbox(resolver, bundled = true)

        val cachedDevice = gpuRouter.cachedPanvkDeviceName(
            fingerprint, kernelRelease, kernelVersion, rootfsVersion, bundleId, assetSha256,
        )
        if (cachedDevice != null) {
            val fast = sandbox.existingBundledCandidateFast()
            val hostManifest = fast?.let {
                File(resolver.enginesHost, it.manifest.removePrefix("/engines/"))
            }
            if (fast != null && hostManifest?.isFile == true) {
                gpuRouter.setValidatedPanvk(
                    hostManifest, fast.manifest, cachedDevice, fast.guestDependencyDir,
                )
                val ms = (System.nanoTime() - startNanos) / 1_000_000
                log("[PANVK] Cache HIT: $cachedDevice · panvk (${bundleId.take(12)}) en $ms ms")
                return
            }
        }

        val candidate = try {
            sandbox.bundledCandidate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            gpuRouter.clearValidatedPanvk()
            log("[PANVK] Bundle no disponible: ${e.message}")
            return
        }
        val hostManifest = File(resolver.enginesHost, candidate.manifest.removePrefix("/engines/"))
        if (!hostManifest.isFile) {
            gpuRouter.clearValidatedPanvk()
            log("[PANVK] Falta el manifiesto del bundle: ${candidate.manifest}")
            return
        }
        val probeEnv = envFor(null).toMutableMap().apply {
            keys.removeAll { it.startsWith("VK_") }
            remove("LD_PRELOAD")
            remove("DISPLAY")
            remove("WAYLAND_DISPLAY")
            remove(GpuRouter.DXVK_FILTER_DEVICE_NAME)
            put(GpuRouter.VK_ICD_FILENAMES, candidate.manifest)
            put(GpuRouter.VK_DRIVER_FILES, candidate.manifest)
            put(GpuRouter.VK_LOADER_LAYERS_DISABLE, "*")
            put("VK_LOADER_DEBUG", "error,warn,driver")
            put("LIBGL_ALWAYS_SOFTWARE", "0")
            put("MESA_SHADER_CACHE_DISABLE", "true")
        }
        val probeCmd = prootBase("system-setup", emptyList(), "/").apply {
            add("/usr/bin/timeout"); add("-k"); add("2"); add("15")
            candidate.guestDependencyDir?.let {
                add("/usr/bin/env"); add("LD_LIBRARY_PATH=$it")
            }
            add("/usr/bin/vulkaninfo"); add("--summary")
        }
        val output = StringBuilder()
        val code = runCatching {
            runner.run(probeCmd, probeEnv, timeoutMillis = 20_000) { line ->
                if (output.length < 64_000) output.appendLine(line)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            log("[PANVK] Sondeo no ejecutable: ${e.javaClass.simpleName}: ${e.message}")
            -1
        }
        val deviceName = if (code == 0) parsePanvkDeviceName(output.toString()) else null
        if (deviceName != null) {
            gpuRouter.setValidatedPanvk(hostManifest, candidate.manifest, deviceName, candidate.guestDependencyDir)
            gpuRouter.savePanvkProbe(
                fingerprint, kernelRelease, kernelVersion, rootfsVersion, bundleId,
                assetSha256, deviceName,
            )
            val ms = (System.nanoTime() - startNanos) / 1_000_000
            log("[PANVK] Sondeo PRoot OK: $deviceName · panvk (${candidate.sha256.take(12)}) en $ms ms")
        } else {
            gpuRouter.clearValidatedPanvk()
            val sample = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
                .toList().takeLast(4).joinToString(" | ").take(280)
            val ms = (System.nanoTime() - startNanos) / 1_000_000
            log("[PANVK] Sondeo rechazado (exit=$code) en $ms ms; fallback lvp. $sample")
        }
    }

    private fun parsePanvkDeviceName(output: String): String? {
        val blocks = output.split(Regex("(?m)^GPU\\d+:"))
        for (block in blocks.drop(1)) {
            val name = Regex("""(?m)^\s*deviceName\s*=\s*(.+?)\s*$""")
                .find(block)?.groupValues?.get(1)?.trim() ?: continue
            val driver = Regex("""(?m)^\s*driverName\s*=\s*(.+?)\s*$""")
                .find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val driverId = Regex("""(?m)^\s*driverID\s*=\s*(.+?)\s*$""")
                .find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val type = Regex("""(?m)^\s*deviceType\s*=\s*(.+?)\s*$""")
                .find(block)?.groupValues?.get(1)?.trim().orEmpty()
            if (!name.contains("Mali-G72", ignoreCase = true)) continue
            if (!driver.equals("panvk", ignoreCase = true) &&
                !driverId.contains("PANVK", ignoreCase = true)
            ) continue
            if (!type.contains("INTEGRATED_GPU", ignoreCase = true) &&
                !type.contains("DISCRETE_GPU", ignoreCase = true)
            ) continue
            return name
        }
        return null
    }

    /** Renderer efectivo: "Auto"/sin perfil usa DXVK/VKD3D si están activos. */
    private suspend fun effectiveRenderer(profile: GameProfileEntity?): String? {
        val explicit = profile?.renderer?.trim()
        if (!explicit.isNullOrEmpty() && !explicit.equals("Auto", ignoreCase = true)) return explicit
        val dxvk = runCatching { resolver.pick(RuntimeResolver.dxvkKind) }.getOrNull() != null
        val vkd3d = runCatching { resolver.pick(RuntimeResolver.vkd3dKind) }.getOrNull() != null
        return if (dxvk || vkd3d) "DXVK" else explicit
    }

    /** Bandera de GpuRouter usada para decidir `Xvfb -extension GLX`. */
    suspend fun gpuAllowDisableGlx(profile: GameProfileEntity?): Boolean =
        gpuRouter.resolve(
            gameId = profile?.gameId,
            manualVars = decodeEnvVars(profile?.box64EnvJson),
            renderer = effectiveRenderer(profile),
        ).allowDisableGlx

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
        // DynaCache: los bloques .box64 de HOME/.cache/box64 se cargan
        // descomprimiendo (zlib) cada chunk en un mmap anónimo privado por
        // proceso; con la compresión por defecto eso duplica ~15-20 MB de
        // código ya traducido en CADA proceso auxiliar de Wine. Por defecto
        // queda en 0 para priorizar RAM; el interruptor de caché del perfil lo
        // activa a 1 por juego (BOX64_DYNACACHE en box64EnvJson tiene prioridad).
        put("BOX64_DYNACACHE", if (profile?.box64Cache == true) "1" else "0")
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
            // Sin winemenubuilder: proceso auxiliar transitorio que consume
            // decenas de MB en cada arranque solo para crear accesos directos.
            addAll(AUX_DISABLE_OVERRIDES)
            if (profile?.dxvkVersion != null) addAll(DXVK_OVERRIDES)
            if (profile?.vkd3dVersion != null) addAll(VKD3D_OVERRIDES)
        }
        if (overrides.isNotEmpty()) put("WINEDLLOVERRIDES", overrides.joinToString(";"))

        decodeEnvVars(profile?.envVarsJson).forEach { (k, v) -> put(k, v) }

        // Box64 por juego (puede sobreescribir p. ej. BOX64_DYNACACHE=1)
        decodeEnvVars(profile?.box64EnvJson).forEach { (k, v) -> put(k, v) }
        val logLevel = profile?.box64LogLevel ?: 0
        if (logLevel > 0) put("BOX64_LOG", logLevel.toString())

        // Aportaciones de los plugins activos (ya tienen prioridad como extras).
        pluginEnvProvider?.invoke().orEmpty().forEach { (k, v) -> put(k, v) }

        // Silencio forzado de box64: su traza (Call to dlsym…) inunda el canal
        // de log y ralentiza la emulación. Se fuerza al final para que ninguna
        // otra fuente lo reactive durante las pruebas.
        put("BOX64_LOG", "0")
        applyGpuRouting(this, profile, hostPaths = false)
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

    /** Busca el primer JSON de ICD (Mesa/Turnip) del motor instalado y lo expone como `/engines/...`. */
    private suspend fun findIcdInner(): String? {
        for (kind in listOf(RuntimeResolver.turnipKind, RuntimeResolver.mesaKind)) {
            val version = resolver.pick(kind) ?: continue
            val dir = resolver.engineInstallDir(kind, version.version)
            val icdHost = findIcdFile(dir, depth = 8) ?: continue
            return innerPathOf(icdHost)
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
            // Evita 1048 stats de destino en cada lanzamiento si ya se copió
            // esta misma versión del rootfs.
            val readyMarker = File(prefixHost, ".syswow64-ready")
            val stamp = "${i386.absolutePath}:${sources.size}"
            if (readyMarker.isFile && runCatching { readyMarker.readText() }.getOrDefault("") == stamp) {
                return@withLock
            }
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
            if (failed == 0) {
                runCatching { readyMarker.writeText(stamp) }
                log("[WOW64] syswow64 listo: ${sources.size} DLL (${copied} copiadas)")
            } else {
                log("[WOW64] syswow64 incompleto: ${sources.size - failed}/${sources.size} DLL disponibles")
            }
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

        /** Desactiva procesos auxiliares innecesarios para el juego. */
        val AUX_DISABLE_OVERRIDES = listOf(
            "winemenubuilder.exe=d",
            "winebth=d", "winebth.sys=d",
            "winebus=d", "winebus.sys=d",
            "winehid=d", "winehid.sys=d",
        )

        /** Servicios Wine que no se usan en sesión de juego (Start=4: disabled). */
        val AUX_SERVICE_EDITS = listOf(
            RegistryEdit("HKLM\\System\\CurrentControlSet\\Services\\Eventlog", "Start", RegistryType.DWORD, "4"),
            RegistryEdit("HKLM\\System\\CurrentControlSet\\Services\\PlugPlay", "Start", RegistryType.DWORD, "4"),
            RegistryEdit("HKLM\\System\\CurrentControlSet\\Services\\winebth", "Start", RegistryType.DWORD, "4"),
            RegistryEdit("HKLM\\System\\CurrentControlSet\\Services\\winebus", "Start", RegistryType.DWORD, "4"),
            RegistryEdit("HKLM\\System\\CurrentControlSet\\Services\\winehid", "Start", RegistryType.DWORD, "4"),
        )
    }
}

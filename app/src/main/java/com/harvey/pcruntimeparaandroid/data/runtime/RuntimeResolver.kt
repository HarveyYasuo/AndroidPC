package com.harvey.pcruntimeparaandroid.data.runtime

import android.content.Context
import com.harvey.pcruntimeparaandroid.data.db.EngineVersionEntity
import com.harvey.pcruntimeparaandroid.data.engine.EngineRepository
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.FileInputStream

/** Estado del kit de ejecución detectado en disco. */
data class WineStatus(
    val rootfsReady: Boolean,
    val rootfsPath: String?,
    val prootReady: Boolean,
    val box64Version: String?,
    val wineVersion: String?,
    val mesaReady: Boolean,
    /** Indica si el sistema amd64 (libc6:amd64) está instalado en el rootfs. */
    val amd64Ready: Boolean,
    /** Ruta real donde se resuelve el binario Box64 (null si no existe). */
    val box64Path: String? = null,
    /** Rutas comprobadas para Wine (wine64/wine/wineboot) encontradas. */
    val wine64Path: String? = null,
    val winebootPath: String? = null,
    /** Líneas de diagnóstico del kit Wine (ELF, librerías) para la UI. */
    val kitDiag: List<String> = emptyList(),
) {
    val isLaunchable: Boolean
        get() = rootfsReady && prootReady && box64Version != null && wineVersion != null
}

/** Binarios y sistema resueltos desde los motores instalados. */
data class ResolvedEngine(
    val stage: String,
    val version: String?,
    val box64: File?,
    val wine64: File?,
    val box86: File? = null,
    val wine: File? = null,
    val wineboot: File?,
    /** Wine arm64 (Hangover) para apps de **32 bits**, nativo, sin box64. */
    val hangoverWine: File? = null,
    /** FEX-Emu (`/usr/bin/FEX`): emulador alternativo a box64 para x86_64. */
    val fex: File? = null,
) {
    val ready: Boolean
        get() = (wine64 != null && (box64 != null || fex != null)) || hangoverWine != null
}

/**
 * Describe el layout del entorno de ejecución y resuelve los binarios de los
 * motores instalados:
 *
 * - `filesDir/runtime/rootfs` — sistema GNU/Linux (glibc) expuesto vía PRoot.
 * - `filesDir/runtime/proot`  — usuario PRoot (nativo ARM64 sin root).
 * - `filesDir/engines/<kind>/<version>/...` — versiones instaladas por el Gestor.
 *
 * Con PRoot se recoloca: el rootfs como `/`, el directorio de motores en
 * `/engines`, el prefijo en `/prefix` y el juego en `/game`.
 */
class RuntimeResolver(
    val context: Context,
    private val engineRepository: EngineRepository,
) {

    private val files get() = context.filesDir

    val runtimeDir: File get() = File(files, "runtime")
    val rootfsDir: File get() = File(runtimeDir, "rootfs")

    /** Árbol completo del PRoot de Android (binario + loader desacoplado). */
    val prootDistDir: File get() = File(runtimeDir, "proot-dist")

    /** Binario del PRoot de Android dentro del árbol (loader resuelto relativo a él). */
    fun prootDistBinaryFile(): File =
        listOf(File(prootDistDir, "root/bin/proot"), File(prootDistDir, "root/bin/proot-userland"))
            .firstOrNull { it.isFile } ?: File(prootDistDir, "root/bin/proot")

    /** Directorio de librerías nativas del APK (`apk_data_file`). */
    val nativeLibDir: File get() = File(context.applicationInfo.nativeLibraryDir)

    /**
     * Binario nativo empaquetado como `lib*.so`. A partir de targetSdk 29 el
     * dominio `untrusted_app_29` **prohíbe `execve()` sobre `app_data_file`**,
     * pero **sí permite ejecutar** `apk_data_file` (nativeLibraryDir). Por eso
     * los binarios que el kernel ejecuta directamente (PRoot, su loader, box64
     * y Xvfb) van empaquetados en `jniLibs`; el resto del rootfs (DLLs de Wine,
     * utilidades) sigue en `app_data_file` y se mapea/ejecuta por mmap, que sí
     * está permitido.
     */
    fun nativeBinary(name: String): File? = File(nativeLibDir, name).takeIf { it.isFile }

    /**
     * Binario PRoot ejecutable: se prefiere el empaquetado en el dir nativo
     * (`libproot.so`) para funcionar con targetSdk >= 29; si no existe, el
     * árbol descargado o el binario suelto.
     */
    val prootFile: File
        get() {
            nativeBinary("libproot.so")?.let { return it }
            val dist = prootDistBinaryFile()
            if (dist.isFile) return dist
            return File(runtimeDir, "proot")
        }

    /** Loader de PRoot (`PROOT_LOADER`), preferentemente el del dir nativo. */
    val prootLoaderFile: File?
        get() = nativeBinary("libproot_loader.so")
            ?: File(prootDistDir, "root/libexec/proot/loader").takeIf { it.isFile }

    /**
     * ¿Está el runtime completo y jugable? (todos los componentes clave
     * instalados). Se usa para el indicador de estado verde/grís de la UI.
     */
    fun isReadyToPlay(): Boolean =
        rootfsUsable() && prootUsable() && wlRootfsUsable() && wineAndroidUsable() &&
            box64WinlatorUsable()

    /** box64 nativo (se monta sobre `/usr/bin/box64`). */
    val box64NativeBinary: File? get() = nativeBinary("libbox64.so")

    /** Xvfb nativo (se monta sobre `/usr/bin/Xvfb`). */
    val xvfbNativeBinary: File? get() = nativeBinary("libxvfb.so")
    val prefixesDir: File get() = File(files, "prefixes")
    val logsDir: File get() = File(files, "logs")
    /** Caché de shaders compartida, expuesta como `/shader-cache` en PRoot. */
    val shaderCacheHost: File get() = File(files, "shader-cache")

    /** Directorio del framebuffer del servidor X embebido (host). */
    val xdisplayDir: File get() = File(runtimeDir, "tmp/xdisplay")
    val enginesMount: String get() = "/engines"

    /**
     * Prefijo Wine. Igual que Winlator, todas las apps comparten UN único
     * prefijo (`prefixes/winlator`) para no repetir el lentísimo `wineboot -i`
     * por juego. Los prefijos de servicio (`xserver`, `system-setup`) van aparte.
     */
    fun prefixDir(name: String): File =
        if (name == "xserver" || name == "system-setup") File(prefixesDir, name)
        else File(prefixesDir, SHARED_PREFIX_NAME)

    /** Fichero de log persistente de un prefix/juego. */
    fun logFileFor(prefixName: String): File = File(logsDir, "$prefixName.log")

    /** Marcador de qué versión de kit de binarios (Wine + Box64) está instalada. */
    fun runtimeKitMarkerFile(): File = File(runtimeDir, "runtime-kit.version")

    /** Marcador de qué versión de RootFS está instalada. */
    fun rootfsMarkerFile(): File = File(runtimeDir, "rootfs.version")

    /** Marcador de qué versión de PRoot está instalada. */
    fun prootMarkerFile(): File = File(runtimeDir, "proot.version")

    /** Marcador de qué versión de Box86 está instalada. */
    fun box86MarkerFile(): File = File(runtimeDir, "box86.version")

    /** Marcador de la versión de WineHQ (binarios + datos) instalada. */
    fun wineBinMarkerFile(): File = File(runtimeDir, "wine-bin.version")

    /** Marcador de la versión de librerías de WineHQ instalada. */
    fun wineLibMarkerFile(): File = File(runtimeDir, "wine-lib.version")

    /** Marcador de la versión de librerías i386 (WoW64) instalada. */
    fun wineI386MarkerFile(): File = File(runtimeDir, "wine-i386.version")

    /** Librerías i386 de WineHQ presentes (`syswow64`/WoW64 funcional). */
    fun wineI386Usable(): Boolean =
        File(rootfsDir, "opt/wine-devel/lib/wine/i386-windows/ntdll.dll").isFile

    /** Marcador de la versión de Hangover (Wine arm64 + wowbox64). */
    fun hangoverMarkerFile(): File = File(runtimeDir, "hangover.version")

    /** Marcador de la versión de los backends x86/x64 de Hangover. */
    fun hangoverFexMarkerFile(): File = File(runtimeDir, "hangover-fex.version")

    /** Wine arm64 de Hangover y backend x86 presente. */
    fun hangoverWineUsable(): Boolean =
        isAarch64Elf(File(rootfsDir, "usr/bin/wine")) &&
            File(rootfsDir, "usr/lib/wine/aarch64-windows/wowbox64.dll").isFile

    /** Backend Arm64EC (x64) y WoW64 (x86) presentes. */
    fun hangoverFexUsable(): Boolean {
        val dir = File(rootfsDir, "usr/lib/wine/aarch64-windows")
        return File(dir, "libarm64ecfex.dll").isFile &&
            (File(dir, "wowbox64.dll").isFile || File(dir, "libwow64fex.dll").isFile)
    }

    /** Hangover completo: Wine arm64 + backend x64 (Arm64EC) + x86 (WoW64). */
    fun hangoverUsable(): Boolean = hangoverWineUsable() && hangoverFexUsable()

    /** Marcador de la versión de FEX-Emu instalada. */
    fun fexMarkerFile(): File = File(runtimeDir, "fex.version")

    /** FEX-Emu presente (`/usr/bin/FEX`), emulador alternativo a box64. */
    fun fexUsable(): Boolean = File(rootfsDir, "usr/bin/FEX").isFile

    /** Binario del intérprete FEX. */
    fun fexBinary(): File = File(rootfsDir, "usr/bin/FEX")

    /** Marcador de la versión del RootFS de FEX. */
    fun fexRootfsMarkerFile(): File = File(runtimeDir, "fex-rootfs.version")

    /** Imagen squashfs del RootFS de FEX (descargada). */
    fun fexRootfsImageFile(): File = File(runtimeDir, "tmp/fex-rootfs.sqsh")

    /** Directorio del RootFS de FEX una vez extraído. */
    fun fexRootfsDir(): File = File(runtimeDir, "tmp/fex-rootfs")

    /** True si el RootFS de FEX está extraído y listo. */
    fun fexRootfsExtracted(): Boolean = File(fexRootfsDir(), ".ok").isFile

    /** Componente instalado: imagen descargada o RootFS extraído. */
    fun fexRootfsUsable(): Boolean = fexRootfsExtracted() || fexRootfsImageFile().isFile

    /** Marcador de la versión de box64 de Winlator instalada. */
    fun box64WinlatorMarkerFile(): File = File(runtimeDir, "box64-winlator.version")

    /** Box64 presente (el de Winlator sobrescribe `/usr/bin/box64`). */
    fun box64WinlatorUsable(): Boolean = File(rootfsDir, "usr/bin/box64").isFile

    /** Marcador del rootfs+Wine de Winlator. */
    fun wlRootfsMarkerFile(): File = File(runtimeDir, "wl-rootfs.version")

    /** Raíz del rootfs de Winlator recreado dentro del nuestro. */
    fun winlatorRootDir(): File = File(rootfsDir, "data/data/com.winlator/files/rootfs")

    /** Wine parcheado de Winlator (x86_64) y sus libs presentes. */
    fun wlRootfsUsable(): Boolean =
        isX86_64Elf(File(rootfsDir, "opt/wine/bin/wine")) &&
            File(rootfsDir, "opt/wine/lib/wine/x86_64-unix/ntdll.so").isFile

    /** Marcador del Wine 10.10 recompilado para Android 15+/SDK 35. */
    fun wineAndroidMarkerFile(): File = File(runtimeDir, "wine-android.version")

    /** Wine 10.10 parcheado (sin execmod) presente en `/opt/wine`. */
    fun wineAndroidUsable(): Boolean =
        File(rootfsDir, "opt/wine/lib/wine/x86_64-unix/ntdll.so").isFile &&
            File(rootfsDir, "opt/wine/lib/wine/x86_64-windows/ntdll.dll").isFile

    /** WineHQ 11.1 (loader + datos NLS/`wine.inf`) presente en `/opt/wine-devel`. */
    fun wineBinUsable(): Boolean =
        File(rootfsDir, "opt/wine-devel/bin/wine").isFile &&
            File(rootfsDir, "opt/wine-devel/share/wine/nls/locale.nls").isFile

    /** Librerías de WineHQ con la parte PE real (msvcrt.dll no es un stub). */
    fun wineLibUsable(): Boolean =
        File(rootfsDir, "opt/wine-devel/lib/wine/x86_64-windows/msvcrt.dll").length() > 100_000

    // ------------------------------------------------------------------
    //  Estado del kit (para diagnóstico en la UI)
    // ------------------------------------------------------------------

    suspend fun status(): WineStatus {
        val resolved = resolveEngine()
        try { prootFile.setExecutable(true, true) } catch (e: SecurityException) { }
        
        val hasLd = File(rootfsDir, "lib64/ld-linux-x86-64.so.2").exists()
        val hasLibc = File(rootfsDir, "usr/lib/x86_64-linux-gnu/libc.so.6").exists()
        // Detección más relajada para amd64 (vía ruta de Ubuntu si falla el symlink en /lib64)
        val hasLibcAlt = File(rootfsDir, "lib/x86_64-linux-gnu/libc.so.6").exists()
        
        return WineStatus(
            rootfsReady = rootfsUsable(),
            rootfsPath = rootfsDir.absolutePath,
            prootReady = prootUsable(),
            box64Version = resolved.version,
            wineVersion = resolved.wine64?.name,
            mesaReady = File(rootfsDir, "usr/lib").exists(),
            amd64Ready = hasLd || hasLibc || hasLibcAlt,
            box64Path = resolved.box64?.absolutePath,
            wine64Path = resolved.wine64?.absolutePath,
            winebootPath = resolved.wineboot?.absolutePath,
            kitDiag = kitDiagnostics(),
        )
    }

    /** Diagnóstico ELF del kit Wine dentro del rootfs (ayuda a localizar
     *  dlopen/execve rotos: arquitecturas, bits +x, librerías presentes). */
    private fun kitDiagnostics(): List<String> = buildList {
        fun getElfInfo(rel: String): String? {
            val f = File(rootfsDir, rel)
            if (!f.exists() || f.isDirectory) return null
            
            val arch = runCatching {
                readHead(f, 20).let { b ->
                    when {
                        b.size < 20 -> "fich corto"
                        b[0] != 0x7f.toByte() || b[1] != 'E'.code.toByte() -> "no-ELF"
                        else -> when ((b[18].toInt() and 0xff) or (b[19].toInt() and 0xff).shl(8)) {
                            62 -> "x86-64"
                            183 -> "aarch64"
                            else -> "mach=${b[18].toInt() and 0xff}"
                        }
                    }
                }
            }.getOrElse { "err" }
            val x = if (f.canExecute()) "+x" else "-x"
            return "$rel: $arch $x ${f.length()}B"
        }

        fun addDiagnostic(label: String, vararg paths: String) {
            for (path in paths) {
                getElfInfo(path)?.let {
                    add(it)
                    return
                }
            }
            add("${paths.firstOrNull() ?: label}: FALTA")
        }

        addDiagnostic("box64", "usr/bin/box64")
        addDiagnostic("box86", "usr/bin/box86")
        addDiagnostic("wine", "usr/bin/wine")
        addDiagnostic("wine64", "usr/bin/wine64", "usr/lib/wine/wine64")
        addDiagnostic("wineboot", "usr/bin/wineboot")
        addDiagnostic("lscpu", "usr/bin/lscpu", "bin/lscpu")
        addDiagnostic("ntdll", "usr/lib/wine/x86_64-unix/ntdll.so", "usr/lib/x86_64-linux-gnu/wine/x86_64-unix/ntdll.so")
        addDiagnostic("ld-linux", "lib64/ld-linux-x86-64.so.2", "usr/lib64/ld-linux-x86-64.so.2", "lib/x86_64-linux-gnu/ld-linux-x86-64.so.2")
        addDiagnostic("libc", "usr/lib/x86_64-linux-gnu/libc.so.6", "lib/x86_64-linux-gnu/libc.so.6")
        addDiagnostic("libX11", "usr/lib/x86_64-linux-gnu/libX11.so.6")

        val prootLib = File(prootDistDir, "root/lib/libandroid-shmem.so")
        add("shmem-lib: ${if (prootLib.exists()) "✓ " + prootLib.absolutePath else "✗ FALTA en proot-dist"}")

        val xvfb = File(rootfsDir, "usr/bin/Xvfb")
        val xvfbNative = xvfbNativeBinary
        add(
            "Xvfb: " + when {
                xvfb.isFile -> "✓ punto de montaje (bind de libxvfb.so)"
                xvfbNative != null -> "✓ nativo listo (se creará el punto de montaje)"
                else -> "✗ falta libxvfb.so"
            }
        )

        add("dns: ${if (File(rootfsDir, "etc/resolv.conf").exists()) "✓ resolv.conf" else "✗ falta resolv.conf"}")
        
        val tmpHost = File(runtimeDir, "tmp")
        add("tmp-host: ${if (tmpHost.exists()) "✓ " + (if (tmpHost.canWrite()) "rwx" else "ro") else "✗ falta"}")

        val x64LibDir = File(rootfsDir, "usr/lib/x86_64-linux-gnu")
        add("x86_64-lib: ${x64LibDir.listFiles()?.size?.let { "$it fichs" } ?: "FALTA"}")

        val wineLibDir = File(rootfsDir, "usr/lib/wine/x86_64-unix")
        add("libwine: ${wineLibDir.listFiles()?.size?.let { "$it fichs" } ?: "FALTA"}")
        val ld = File(rootfsDir, "lib64").listFiles().orEmpty().map { it.name }
        add("lib64: " + (ld.take(8).joinToString(", ") { it }))
    }

    /** El rootfs se considera válido si contiene los directorios base de un sistema. */
    fun rootfsUsable(): Boolean {
        if (!rootfsDir.isDirectory) return false
        // Debe tener coreutils y shell reales: un rootfs extraído a medias NO es usable.
        if (!File(rootfsDir, "usr/bin/rm").isFile) return false
        if (!File(rootfsDir, "bin/sh").exists() && !File(rootfsDir, "usr/bin/sh").exists()) return false
        if (!File(rootfsDir, "proc").exists()) return false
        // Ubuntu usa usrmerge: /bin y /lib son symlinks. Si son carpetas reales
        // (extracción antigua incorrecta), el rootfs está duplicado (varios GB).
        val binLink = runCatching { java.nio.file.Files.isSymbolicLink(File(rootfsDir, "bin").toPath()) }
            .getOrDefault(false)
        val libLink = runCatching { java.nio.file.Files.isSymbolicLink(File(rootfsDir, "lib").toPath()) }
            .getOrDefault(false)
        return binLink && libLink
    }

    /** PRoot listo si el fichero existe y marca de ejecución se puede activar. */
    fun prootUsable(): Boolean =
        prootFile.isFile && prootFile.canExecute()

    /** Binario Xvfb del RootFS (servidor X embebido). */
    fun xvfbBinary(): File = File(rootfsDir, "usr/bin/Xvfb")

    /**
     * El Xvfb real es `libxvfb.so` (jniLibs), que PRoot monta con
     * `-b <libxvfb.so>:/usr/bin/Xvfb`. Ese destino debe **existir** para que el
     * bind funcione, pero ya no se instala el paquete `xvfb` por apt (dpkg no
     * podía reemplazar el bind). Se crea un fichero vacío como punto de montaje.
     */
    fun ensureXvfbMountPoint(): Boolean {
        val f = xvfbBinary()
        if (f.isFile) return true
        return runCatching {
            f.parentFile?.mkdirs()
            f.createNewFile()
            f.setExecutable(true, false)
            true
        }.getOrDefault(false)
    }

    /** True si hay Xvfb: el del RootFS o el nativo que se monta encima. */
    fun xvfbUsable(): Boolean = xvfbBinary().isFile || xvfbNativeBinary != null

    /** True si [local] vive dentro del rootfs (se resuelve contra `/` real, no `/engines`). */
    fun isInsideRootfs(local: File): Boolean {
        val path = local.absolutePath
        val root = rootfsDir.absolutePath
        return path == root || path.startsWith(root + File.separator)
    }

    /**
     * Rutas de librerías x86_64 del rootfs para `BOX64_LD_LIBRARY_PATH` en modo
     * FAST (sin PRoot). No incluye `aarch64-linux-gnu`: las librerías glibc
     * arm64 nunca deben entrar en el `LD_LIBRARY_PATH` del proceso Bionic.
     */
    fun fastBox64LibraryPath(): String = listOf(
        File(rootfsDir, "usr/lib/x86_64-linux-gnu"),
        File(rootfsDir, "lib/x86_64-linux-gnu"),
        File(rootfsDir, "usr/lib"),
        File(rootfsDir, "lib"),
    ).joinToString(":") { it.absolutePath }

    /** Directorio fontconfig del rootfs para FAST, solo si existe. */
    fun fastFontConfigPath(): String? =
        File(rootfsDir, "etc/fonts").takeIf { it.isDirectory }?.absolutePath

    /** Fichero fonts.conf del rootfs para FAST, solo si existe. */
    fun fastFontConfigFile(): String? =
        File(rootfsDir, "etc/fonts/fonts.conf").takeIf { it.isFile }?.absolutePath

    private suspend fun installedVersions(): List<EngineVersionEntity> =
        engineRepository.observeInstalled().first()

    suspend fun pick(kindId: String): EngineVersionEntity? {
        val list = installedVersions().filter { it.kind == kindId }
        return list.firstOrNull { it.isActive } ?: list.firstOrNull()
    }

    fun engineInstallDir(kind: String, version: String): File =
        engineRepository.engineDir(kind, version)

    /** Directorio raíz de motores del host, que se monta en `/engines`. */
    val enginesHost: File get() = engineRepository.enginesRoot

    // ---------------------------------------------------------
    // Binarios de los motores
    // ---------------------------------------------------------

    suspend fun resolveEngine(): ResolvedEngine {
        val box64Engine = pick(box64Kind)
        val box86Engine = pick(box86Kind)
        val wineEngine = pick(wineKind)
        
        val boxBin = box64Engine?.let { v ->
            findExecutableIn(engineInstallDir(box64Kind, v.version), listOf("box64"))
        } ?: findBinaryInRootfs(listOf("box64"))
        
        val box86Bin = box86Engine?.let { v ->
            findExecutableIn(engineInstallDir(box86Kind, v.version), listOf("box86"))
        } ?: findBinaryInRootfs(listOf("box86"))

        // El kit publica Wine 11 x86_64 como `usr/bin/wine`. Se prefiere ese
        // (compatible con box64) y solo se cae a `wine64` de apt como reserva.
        // Se exige ELF x86_64 para no seleccionar nunca el Wine arm64 nativo.
        // Hangover (Wine arm64): solo para apps de **32 bits** (trae i386-windows
        // y aarch64-windows; NO tiene x86_64-windows).
        val hangoverWine = File(rootfsDir, "usr/bin/wine")
            .takeIf { hangoverUsable() }
        // Wine x86_64 (WineHQ y, si no, kit/apt): para apps de **64 bits**,
        // ejecutado bajo box64.
        // Wine parcheado de Winlator (el que va casado con box64).
        val wlWine = File(rootfsDir, "opt/wine/bin/wine")
            .takeIf { it.isFile && isX86_64Elf(it) }
        val winehqWine = File(rootfsDir, "opt/wine-devel/bin/wine")
            .takeIf { it.isFile && isX86_64Elf(it) }
        val wineFromEngine = wineEngine?.let { v ->
            findExecutableIn(engineInstallDir(wineKind, v.version), listOf("wine", "wine64"))
                ?.takeIf { isX86_64Elf(it) }
        }
        val kitWine = findBinaryInRootfs(listOf("wine"))?.takeIf { isX86_64Elf(it) }
        val aptWine64 = findBinaryInRootfs(listOf("wine64"))?.takeIf { isX86_64Elf(it) }
        val wine64Bin = wlWine ?: winehqWine ?: wineFromEngine ?: kitWine ?: aptWine64
        val wineBin = wine64Bin
        // FEX-Emu como emulador preferido para el Wine x86_64.
        val fexBin = if (fexUsable()) File(rootfsDir, "usr/bin/FEX") else null

        val winebootBin = wineEngine?.let { v ->
            findExecutableIn(engineInstallDir(wineKind, v.version), listOf("wineboot"))
        } ?: findBinaryInRootfs(listOf("wineboot")) ?: wine64Bin ?: wineBin
        
        return ResolvedEngine(
            stage = "motores",
            version = boxBin?.let { if (box64Engine != null) "v${box64Engine.version}" else "rootfs" },
            box64 = boxBin,
            wine64 = wine64Bin,
            box86 = box86Bin,
            wine = wineBin,
            wineboot = winebootBin,
            hangoverWine = hangoverWine,
            fex = fexBin,
        )
    }

    private fun findExecutableIn(root: File, names: List<String>): File? =
        findFirstNamed(root, names, depth = 14)

    private data class BinaryLookupEntry(val file: File?)

    private val binaryCacheLock = Any()
    private val binaryCache = HashMap<String, BinaryLookupEntry>()
    private var binaryCacheEpoch: String? = null

    /** Epoch barata para invalidar la caché de búsquedas del rootfs. */
    private fun binaryCacheEpoch(): String {
        val marker = rootfsMarkerFile()
        val version = runCatching {
            if (marker.isFile) marker.readText().trim() else ""
        }.getOrDefault("")
        val markerStamp = runCatching { marker.lastModified() }.getOrDefault(0L)
        val rootStamp = runCatching { rootfsDir.lastModified() }.getOrDefault(0L)
        val usrBinStamp = runCatching { File(rootfsDir, "usr/bin").lastModified() }.getOrDefault(0L)
        val wineBinStamp = runCatching { File(rootfsDir, "opt/wine/bin").lastModified() }.getOrDefault(0L)
        return "$version|$markerStamp|$rootStamp|$usrBinStamp|$wineBinStamp"
    }

    /**
     * Busca binarios en el rootfs: primero en las rutas estándar de
     * `/usr/bin`, `/usr/local/bin`, Wine, etc., y después por barrido acotado.
     * Cachea en memoria aciertos y ausencias por (rootfs, names).
     */
    private fun findBinaryInRootfs(names: List<String>): File? {
        if (!rootfsDir.isDirectory) return null
        val epoch = binaryCacheEpoch()
        val key = "${rootfsDir.absolutePath}|${names.sorted().joinToString(",")}"
        synchronized(binaryCacheLock) {
            if (binaryCacheEpoch != epoch) {
                binaryCache.clear()
                binaryCacheEpoch = epoch
            } else {
                val cached = binaryCache[key]
                if (cached != null) {
                    val file = cached.file
                    if (file == null || file.exists()) return file
                    binaryCache.remove(key)
                }
            }
        }
        val found = findBinaryInRootfsUncached(names)
        synchronized(binaryCacheLock) {
            if (binaryCacheEpoch == epoch) {
                binaryCache[key] = BinaryLookupEntry(found)
            }
        }
        return found
    }

    private fun findBinaryInRootfsUncached(names: List<String>): File? {
        for (dir in ROOTFS_BIN_DIRS) {
            names.forEach { name ->
                File(rootfsDir, "$dir/$name").takeIf { it.isFile }?.let { return it }
            }
        }
        return findFirstNamed(rootfsDir, names, depth = 7, pruneRootfsData = true)
    }

    /** Busca recursivamente el primer fichero llamado igual a cualquiera de [names]. */
    private fun findFirstNamed(
        dir: File,
        names: List<String>,
        depth: Int,
        pruneRootfsData: Boolean = false,
    ): File? {
        if (!dir.isDirectory || depth <= 0) return null
        val children = dir.listFiles() ?: return null
        for (child in children) {
            if (child.isFile && child.name in names) return child
        }
        for (child in children) {
            if (!child.isDirectory) continue
            if (pruneRootfsData) {
                if (child.name in ROOTFS_SKIP_SEARCH_DIRS) continue
                // Evita recorrer dos veces usr/{bin,lib,sbin} vía symlinks raíz.
                val isLink = runCatching {
                    java.nio.file.Files.isSymbolicLink(child.toPath())
                }.getOrDefault(false)
                if (isLink) continue
            }
            findFirstNamed(child, names, depth - 1, pruneRootfsData)?.let { return it }
        }
        return null
    }

    /** Firma ELF x86_64 (e_machine = 62). Evita seleccionar binarios arm64. */
    private fun isX86_64Elf(file: File): Boolean = isElf(file, 62)

    /** Firma ELF aarch64 (e_machine = 183). */
    private fun isAarch64Elf(file: File): Boolean = isElf(file, 183)

    private fun isElf(file: File, machine: Int): Boolean = runCatching {
        readHead(file, 20).let { b ->
            b.size >= 20 &&
                b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() &&
                ((b[18].toInt() and 0xff) or ((b[19].toInt() and 0xff) shl 8)) == machine
        }
    }.getOrDefault(false)

    companion object {
        /**
         * Ruta absoluta que Winlator compila dentro de su Wine
         * (`/data/data/com.winlator/files/rootfs`). Se monta el rootfs aquí con
         * un bind de PRoot para que esas rutas resuelvan.
         */
        const val WINLATOR_ROOT = "/data/data/com.winlator/files/rootfs"

        /** Nombre del prefijo Wine único y compartido por todas las apps. */
        const val SHARED_PREFIX_NAME = "winlator"

        /** HOME del usuario de Winlator dentro del contenedor. */
        const val WINLATOR_HOME = "$WINLATOR_ROOT/home/xuser"

        /** Prefijo Wine de Winlator. */
        const val WINLATOR_PREFIX = "$WINLATOR_HOME/.wine"

        const val box64Kind = "box64"
        const val box86Kind = "box86"
        const val wineKind = "wine"
        const val dxvkKind = "dxvk"
        const val vkd3dKind = "vkd3d-proton"
        const val mesaKind = "mesa"
        const val turnipKind = "turnip"

        /** Rutas habituales de binarios dentro de un rootfs GNU/Linux. */
        private val ROOTFS_BIN_DIRS = listOf(
            "usr/bin", "bin", "usr/local/bin",
            "opt/wine/bin", "opt/wine-devel/bin", "usr/lib/wine",
            "usr/games", "usr/sbin", "sbin", "opt", "usr/local/sbin",
        )
        /** Directorios de datos/módulos que no contienen los binarios de runtime. */
        private val ROOTFS_SKIP_SEARCH_DIRS = setOf(
            "home", "tmp", "var", "etc", "share", "include", "src",
            "doc", "man", "locale", "lib", "lib32", "lib64", "libx32",
            "libexec", "cache", "data", "proc", "sys", "dev", "mnt",
            "media", "run", "srv", "boot",
        )
    }
}
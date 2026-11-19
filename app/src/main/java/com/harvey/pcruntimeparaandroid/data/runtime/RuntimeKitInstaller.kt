package com.harvey.pcruntimeparaandroid.data.runtime

import android.content.Context
import com.harvey.pcruntimeparaandroid.data.engine.DOWNLOAD_MAX_ATTEMPTS
import com.harvey.pcruntimeparaandroid.data.engine.DOWNLOAD_RETRY_DELAY_MS
import com.harvey.pcruntimeparaandroid.data.engine.EngineInstallProgress
import com.harvey.pcruntimeparaandroid.data.engine.HTTP_PARTIAL_CONTENT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import com.harvey.pcruntimeparaandroid.data.net.DOWNLOAD_USER_AGENT
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Descarga e instala un componente del kit de ejecución
 * ([RuntimeSetupComponent]):
 *
 *  - `ROOTFS` — extrae el sistema GNU/Linux glibc (árbol con `bin/`, `lib/`,
 *    `usr/`, …) a `runtime/rootfs`, reemplazando el contenido gestionado.
 *  - `PROOT`  — coloca el binario PRoot (estático ARM64) en `runtime/proot`
 *    y lo marca como ejecutable.
 *  - `KIT`    — superpone el árbol `usr/` (Wine + Box64) sobre el rootfs.
 *
 * Todos comparten el mismo flujo: descarga con progreso → verificación
 * SHA-256 → despliegue atómico en un directorio temporal → copia final.
 * Cualquier fallo limpia los restos temporales.
 */
class RuntimeKitInstaller(
    private val context: Context,
    private val resolver: RuntimeResolver,
) {

    private val cancelled = ConcurrentHashMap<String, AtomicBoolean>()
    /** Evita que reparación y preparación de permisos recorran simultáneamente el mismo runtime. */
    private val executableBitsMutex = Mutex()

    val kitMarkerFile: File get() = resolver.runtimeKitMarkerFile()
    val rootfsMarkerFile: File get() = resolver.rootfsMarkerFile()
    val prootMarkerFile: File get() = resolver.prootMarkerFile()
    val box86MarkerFile: File get() = resolver.box86MarkerFile()
    val wineBinMarkerFile: File get() = resolver.wineBinMarkerFile()
    val wineLibMarkerFile: File get() = resolver.wineLibMarkerFile()
    val wineI386MarkerFile: File get() = resolver.wineI386MarkerFile()
    val hangoverMarkerFile: File get() = resolver.hangoverMarkerFile()
    val hangoverFexMarkerFile: File get() = resolver.hangoverFexMarkerFile()
    val fexMarkerFile: File get() = resolver.fexMarkerFile()
    val fexRootfsMarkerFile: File get() = resolver.fexRootfsMarkerFile()
    val box64WinlatorMarkerFile: File get() = resolver.box64WinlatorMarkerFile()
    val wlRootfsMarkerFile: File get() = resolver.wlRootfsMarkerFile()
    val wineAndroidMarkerFile: File get() = resolver.wineAndroidMarkerFile()

    fun markerFor(kind: RuntimeSetupComponent): File = when (kind) {
        RuntimeSetupComponent.ROOTFS -> rootfsMarkerFile
        RuntimeSetupComponent.PROOT -> prootMarkerFile
        RuntimeSetupComponent.KIT -> kitMarkerFile
        RuntimeSetupComponent.BOX86 -> box86MarkerFile
        RuntimeSetupComponent.WINE_BIN -> wineBinMarkerFile
        RuntimeSetupComponent.WINE_LIB -> wineLibMarkerFile
        RuntimeSetupComponent.WINE_I386 -> wineI386MarkerFile
        RuntimeSetupComponent.HANGOVER -> hangoverMarkerFile
        RuntimeSetupComponent.HANGOVER_FEX -> hangoverFexMarkerFile
        RuntimeSetupComponent.FEX -> fexMarkerFile
        RuntimeSetupComponent.FEXROOTFS -> fexRootfsMarkerFile
        RuntimeSetupComponent.BOX64_WINLATOR -> box64WinlatorMarkerFile
        RuntimeSetupComponent.WL_ROOTFS -> wlRootfsMarkerFile
        RuntimeSetupComponent.WINE_ANDROID -> wineAndroidMarkerFile
    }

    fun installedVersion(release: RuntimeKitRelease): String? {
        val marker = markerFor(release.kind)
        if (!marker.isFile) return null
        return runCatching { marker.readText().trim().ifBlank { null } }.getOrNull()
    }

    fun isInstalled(release: RuntimeKitRelease): Boolean =
        installedVersion(release) == release.version && release.let(::binariesPresent)

    /** True si los binarios del kit siguen presentes en el rootfs
     *  (el marcador puede quedar obsoleto si el rootfs se reinstaló). */
    private fun binariesPresent(release: RuntimeKitRelease): Boolean =
        when (release.kind) {
            RuntimeSetupComponent.KIT -> {
                // El kit publica `/usr/bin/wine` (Wine 11 x86_64). Esa ruta (y
                // no `wine64`, que puede ser el de apt) es la que debe existir.
                val rootfs = resolver.rootfsDir
                val box = File(rootfs, "usr/bin/box64")
                val wine = File(rootfs, "usr/bin/wine")
                box.isFile && wine.isFile
            }
            RuntimeSetupComponent.ROOTFS -> resolver.rootfsUsable()
            RuntimeSetupComponent.PROOT -> resolver.prootUsable()
            RuntimeSetupComponent.BOX86 -> File(resolver.rootfsDir, "usr/bin/box86").isFile
            RuntimeSetupComponent.WINE_BIN -> resolver.wineBinUsable()
            RuntimeSetupComponent.WINE_LIB -> resolver.wineLibUsable()
            RuntimeSetupComponent.WINE_I386 -> resolver.wineI386Usable()
            RuntimeSetupComponent.HANGOVER -> resolver.hangoverWineUsable()
            RuntimeSetupComponent.HANGOVER_FEX -> resolver.hangoverFexUsable()
            RuntimeSetupComponent.FEX -> resolver.fexUsable()
            RuntimeSetupComponent.FEXROOTFS -> resolver.fexRootfsUsable()
            RuntimeSetupComponent.BOX64_WINLATOR -> resolver.box64WinlatorUsable()
            RuntimeSetupComponent.WL_ROOTFS -> resolver.wlRootfsUsable()
            RuntimeSetupComponent.WINE_ANDROID -> resolver.wineAndroidUsable()
        }

    fun cancel(release: RuntimeKitRelease) {
        val flag = cancelled.computeIfAbsent(release.id) { AtomicBoolean() }
        flag.set(true)
    }

    /**
     * Repara los bits de ejecución del rootfs sin reinstalar: algunos
     * sistemas de ficheros/extracciones pierden el bit y el execve/dlopen
     * falla con "Permission denied". Solo escanea si detecta bits perdidos.
     */
    suspend fun repairExecutableBits() = withContext(Dispatchers.IO) {
        executableBitsMutex.withLock {
            val rootfs = resolver.rootfsDir
            val main = File(rootfs, "usr/bin/box64")
            val needsRepair = if (main.isFile) {
                val ntdll = File(rootfs, "usr/lib/wine/x86_64-unix/ntdll.so")
                !main.canExecute() || (ntdll.isFile && !ntdll.canExecute())
            } else {
                File(rootfs, "bin/sh").let { it.isFile && !it.canExecute() }
            }
            if (needsRepair) markExecutableBlocking(rootfs)
            ensureActiveForRepair()

            val prootDist = resolver.prootDistDir
            if (prootTreeNeedsRepair(prootDist)) {
                markProotTreeExecutable(prootDist)
            }

            // Wine de WineHQ extraído del .deb: el bit +x se pierde al escribir con
            // streams, así que se restaura aquí solo si falta en los ejecutables.
            val wineDevel = File(rootfs, "opt/wine-devel")
            if (listOf("bin/wine", "bin/wine64", "bin/wine-preloader")
                    .map { File(wineDevel, it) }.any { it.isFile && !it.canExecute() }) {
                markExecutableBlocking(wineDevel)
            }
            // Hangover (Wine arm64): lo mismo para wine/wine-preloader.
            val hangover = File(rootfs, "usr/lib/wine/aarch64-unix")
            if (listOf("wine", "wine-preloader").map { File(hangover, it) }
                    .any { it.isFile && !it.canExecute() }) {
                markExecutableBlocking(hangover)
            }
        }
    }

    private suspend fun ensureActiveForRepair() = currentCoroutineContext().ensureActive()

    /** Texto de la fase según el tipo de componente. */
    private fun targetStage(kind: RuntimeSetupComponent): String = when (kind) {
        RuntimeSetupComponent.ROOTFS -> "Descargando sistema glibc…"
        RuntimeSetupComponent.PROOT -> "Descargando PRoot…"
        RuntimeSetupComponent.KIT -> "Descargando binarios Wine + Box9…"
        RuntimeSetupComponent.BOX86 -> "Descargando binario Box86…"
        RuntimeSetupComponent.WINE_BIN -> "Descargando Wine 11.1 (binarios y datos)…"
        RuntimeSetupComponent.WINE_LIB -> "Descargando librerías de Wine 11.1…"
        RuntimeSetupComponent.WINE_I386 -> "Descargando librerías de 32 bits (WoW64)…"
        RuntimeSetupComponent.HANGOVER -> "Descargando Hangover (Wine arm64 + WoW64)…"
        RuntimeSetupComponent.HANGOVER_FEX -> "Descargando backends x86/x64 de Hangover…"
        RuntimeSetupComponent.FEX -> "Descargando FEX-Emu…"
        RuntimeSetupComponent.FEXROOTFS -> "Descargando RootFS x86-64 de FEX…"
        RuntimeSetupComponent.BOX64_WINLATOR -> "Descargando Box64 de Winlator…"
        RuntimeSetupComponent.WL_ROOTFS -> "Descargando runtime de Winlator (Wine)…"
        RuntimeSetupComponent.WINE_ANDROID -> "Descargando Wine 10.10 para Android 15+…"
    }

    internal fun cachedArchive(release: RuntimeKitRelease): File =
        File(context.cacheDir, "dl-${release.id}-${release.version}.part")

    /**
     * Instala el componente [release]. Para `KIT` devuelve el rootfs; para
     * `ROOTFS` el rootfs; para `PROOT` el binario colocado.
     */
    suspend fun install(
        release: RuntimeKitRelease,
        onProgress: (EngineInstallProgress) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val key = release.id
        cancelled.put(key, AtomicBoolean(false))
        android.util.Log.i("KitInstall", "INICIO ${release.kind} v${release.version} url=${release.url}")
        if (release.url.isBlank()) {
            throw RuntimeKitException(
                "El componente «${release.kind.label}» aún no tiene un artefacto publicado en el catálogo."
            )
        }
        val stage = targetStage(release.kind)
        val tmpDir = File(resolver.runtimeDir, ".component-${release.id}-${System.currentTimeMillis()}")
        var archive: File? = null
        var completed = false
        try {
            // Fichero parcial ESTABLE: si se corta la red o se cierra la app, se
            // reanuda desde aquí en el siguiente intento (HTTP Range).
            archive = cachedArchive(release)
            onProgress(EngineInstallProgress(kind = release.id, version = release.version, stage = stage))
            download(release, archive) { written, total ->
                throwIfCancelled(key)
                onProgress(
                    EngineInstallProgress(
                        kind = release.id,
                        version = release.version,
                        stage = stage,
                        fraction = if (total > 0) (written.toFloat() / total).coerceIn(0f, 1f) else null,
                        writtenBytes = written,
                        totalBytes = total.takeIf { it > 0 },
                    )
                )
            }

            onProgress(EngineInstallProgress(kind = release.id, version = release.version, stage = "Verificando SHA-256", fraction = 1f))
            throwIfCancelled(key)
            if (release.sizeBytes > 0 && archive.length() != release.sizeBytes) {
                // Parcial inservible: se borra para que el reintento empiece de cero.
                archive.delete()
                throw RuntimeKitException(
                    "Descarga incompleta (${archive.length()} de ${release.sizeBytes} bytes). Vuelve a intentarlo."
                )
            }
            if (release.sha256.isNotBlank()) {
                val actual = sha256(archive)
                if (!actual.equals(release.sha256, ignoreCase = true)) {
                    // Un parcial corrupto no se puede reanudar: si se dejara, el
                    // siguiente intento se quedaría atascado pidiendo un rango ya
                    // completo. Se borra para reintentar desde cero.
                    archive.delete()
                    throw RuntimeKitException(
                        "Checksum incorrecto.\nEsperado: ${release.sha256}\nObtenido: $actual"
                    )
                }
            }

            onProgress(
                EngineInstallProgress(
                    kind = release.id,
                    version = release.version,
                    stage = "Instalando ${release.kind.label}…",
                    fraction = 1f,
                )
            )
            throwIfCancelled(key)

            val result = when (release.kind) {
                RuntimeSetupComponent.ROOTFS -> installRootfs(archive, tmpDir)
                RuntimeSetupComponent.PROOT -> installProot(archive, tmpDir)
                RuntimeSetupComponent.KIT, RuntimeSetupComponent.BOX86 -> installKit(archive, tmpDir)
                RuntimeSetupComponent.WINE_BIN -> installWineDeb(archive, tmpDir, listOf("bin", "share"))
                RuntimeSetupComponent.WINE_LIB, RuntimeSetupComponent.WINE_I386 ->
                    installWineDeb(archive, tmpDir, listOf("lib"))
                RuntimeSetupComponent.HANGOVER -> installHangover(archive, tmpDir)
                RuntimeSetupComponent.HANGOVER_FEX -> installHangoverFex(archive, tmpDir)
                RuntimeSetupComponent.FEX -> installFex(archive, tmpDir)
                RuntimeSetupComponent.FEXROOTFS -> installFexRootfsImage(archive, tmpDir)
                RuntimeSetupComponent.BOX64_WINLATOR -> installBox64Winlator(archive, tmpDir)
                RuntimeSetupComponent.WL_ROOTFS -> installWinlatorRootfs(archive, tmpDir)
                RuntimeSetupComponent.WINE_ANDROID -> installWineAndroid(archive, tmpDir)
            }
            // Verificación final: una extracción parcial no debe sellar el componente
            // como instalado (antes podía quedar "instalado" pero a medias).
            if (!binariesPresent(release)) {
                throw RuntimeKitException(
                    "La instalación de ${release.kind.label} quedó incompleta (faltan binarios clave). Vuelve a intentarlo.",
                )
            }
            markerFor(release.kind).writeText(release.version)
            completed = true
            android.util.Log.i("KitInstall", "OK ${release.kind} v${release.version} -> ${result.absolutePath}")
            result
        } catch (e: Exception) {
            android.util.Log.e("KitInstall", "FALLO ${release.kind} v${release.version}: ${e.message}", e)
            throw e
        } finally {
            // El .part solo se borra si terminó: si no, se conserva para reanudar.
            if (completed) archive?.delete()
            tmpDir.deleteRecursively()
            cancelled.remove(key)
        }
    }

    // ------------------------------------------------------------------
    //  Despliegue por tipo
    // ------------------------------------------------------------------

    private suspend fun installKit(archive: File, tmpDir: File): File {
        extract(archive, tmpDir)
        val src = tmpDir
        src.listFiles()?.forEach { child ->
            val target = File(resolver.rootfsDir, child.name)
            if (child.isDirectory) {
                target.mkdirs()
                overlay(child, target)
            } else {
                target.parentFile?.mkdirs()
                child.copyTo(target, overwrite = true)
            }
        }
        markExecutable(resolver.rootfsDir)
        return resolver.rootfsDir
    }

    /**
     * Extrae rutas concretas (`bin`, `lib`, `share`) del paquete `.deb` de
     * WineHQ, conservando su layout `/opt/wine-devel/…` dentro del rootfs: el
     * loader de Wine resuelve `lib/wine` y `share/wine` relativos a su propia
     * ruta. Formato: `ar` → `data.tar.zst` → tar.
     *
     * El Wine del kit venía sin la parte PE (stubs de 3,5 KB); estas librerías
     * de WineHQ sí las traen completas.
     */
    private suspend fun installWineDeb(archive: File, tmpDir: File, subpaths: List<String>): File {
        val rootfs = resolver.rootfsDir
        extractDebTree(archive, tmpDir, sourcePrefix = "opt/wine-devel", destRoot = rootfs, subpaths = subpaths)
        // El tar no conserva el bit +x al escribirse con streams.
        markExecutable(File(rootfs, "opt/wine-devel"))
        return File(rootfs, "opt/wine-devel")
    }

    /**
     * Hangover: el artefacto es un `.tar` sin comprimir con los `.deb` dentro
     * (`hangover-wine` arm64 y `hangover-wowbox64`). Se extraen a `/usr` del
     * rootfs: Wine arm64 nativo + `wowbox64.dll` (backend x86/x86_64).
     */
    private suspend fun installHangover(archive: File, tmpDir: File): File {
        tmpDir.mkdirs()
        val extracted = File(tmpDir, "hangover").apply { mkdirs() }
        BufferedInputStream(FileInputStream(archive)).use { ins ->
            TarArchiveInputStream(ins).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/').removePrefix("./")
                    if (name.isNotEmpty() && !name.contains('/') && !entry.isDirectory) {
                        FileOutputStream(File(extracted, name)).use { out -> tar.copyTo(out) }
                    }
                    entry = tar.nextEntry
                }
            }
        }
        val rootfs = resolver.rootfsDir
        val wineDeb = extracted.listFiles { f ->
            f.name.startsWith("hangover-wine_") && f.name.endsWith(".deb")
        }?.firstOrNull() ?: throw RuntimeKitException("Hangover: falta hangover-wine*.deb")
        val boxDeb = extracted.listFiles { f ->
            f.name.startsWith("hangover-wowbox64_") && f.name.endsWith(".deb")
        }?.firstOrNull() ?: throw RuntimeKitException("Hangover: falta hangover-wowbox64*.deb")

        extractDebTree(wineDeb, tmpDir, "usr", rootfs, listOf("bin", "lib/wine"))
        extractDebTree(boxDeb, tmpDir, "usr", rootfs, listOf("lib/wine"))

        // Wine arm64 nativo: el bit +x se pierde al extraer con streams. Es
        // imprescindible en /usr/bin (wine) y en /usr/lib/wine/aarch64-unix
        // (wine-preloader y wine), que Wine re-ejecuta al arrancar.
        File(rootfs, "usr/bin").listFiles()?.forEach { runCatching { it.setExecutable(true, false) } }
        markExecutable(File(rootfs, "usr/lib/wine/aarch64-unix"))
        return File(rootfs, "usr")
    }

    /**
     * Backends de Hangover (`hangover_11.16_dlls.tar`, sin comprimir): copia los
     * `.dll` (Arm64EC/WoW64/wowbox64) a `/usr/lib/wine/aarch64-windows`.
     */
    private fun installHangoverFex(archive: File, tmpDir: File): File {
        tmpDir.mkdirs()
        val dest = File(resolver.rootfsDir, "usr/lib/wine/aarch64-windows").apply { mkdirs() }
        BufferedInputStream(FileInputStream(archive)).use { ins ->
            TarArchiveInputStream(ins).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/').removePrefix("./")
                    if (!entry.isDirectory && name.endsWith(".dll") && !name.contains('/')) {
                        FileOutputStream(File(dest, name)).use { out -> tar.copyTo(out) }
                    }
                    entry = tar.nextEntry
                }
            }
        }
        dest.listFiles()?.forEach { runCatching { it.setExecutable(true, false) } }
        return dest
    }

    /**
     * FEX-Emu (`.deb`): extrae `/usr/bin/FEX*`, los thunks en
     * `/usr/lib/aarch64-linux-gnu/fex-emu` y `/usr/share/fex-emu` al rootfs.
     */
    private fun installFex(archive: File, tmpDir: File): File {
        val rootfs = resolver.rootfsDir
        extractDebTree(
            archive, tmpDir, "usr", rootfs,
            listOf("bin", "lib/aarch64-linux-gnu/fex-emu", "share/fex-emu"),
        )
        File(rootfs, "usr/bin").listFiles { f -> f.name.startsWith("FEX") }
            ?.forEach { runCatching { it.setExecutable(true, false) } }
        return File(rootfs, "usr")
    }

    /**
     * Box64 de Winlator (`.tzst` = tar.zst): extrae el binario y lo instala en
     * `/usr/bin/box64` (reemplaza al del kit/main), marcándolo ejecutable.
     */
    private fun installBox64Winlator(archive: File, tmpDir: File): File {
        tmpDir.mkdirs()
        var found: File? = null
        BufferedInputStream(FileInputStream(archive)).use { ins ->
            ZstdCompressorInputStream(ins).use { zstd ->
                TarArchiveInputStream(zstd).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val name = entry.name.replace('\\', '/').removePrefix("./")
                        if (!entry.isDirectory && name.endsWith("bin/box64")) {
                            val out = File(tmpDir, "box64")
                            FileOutputStream(out).use { o -> tar.copyTo(o) }
                            found = out
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
        val bin = found ?: throw RuntimeKitException("El paquete de box64 no contiene el binario")
        val dest = File(resolver.rootfsDir, "usr/bin/box64")
        dest.parentFile?.mkdirs()
        bin.copyTo(dest, overwrite = true)
        dest.setExecutable(true, true)
        // El box64 de Winlator apunta a su propio loader; se reescribe PT_INTERP
        // al del rootfs (misma longitud o menor).
        runCatching { patchElfInterp(dest, "/lib/ld-linux-aarch64.so.1") }
        return dest
    }

    /**
     * Runtime de Winlator (`rootfs.tzst` = tar.zst): superpone su árbol
     * (`usr/`, `/opt/wine`, `/etc`…) sobre el rootfs, conservando symlinks y el
     * bit de ejecución. Aporta el Wine parcheado que funciona con box64.
     */
    private fun installWinlatorRootfs(archive: File, tmpDir: File): File {
        tmpDir.mkdirs()
        // Wine va a `/opt/wine` (donde arranca bien). Sus rutas compiladas
        // (`/data/data/com.winlator/files/rootfs/opt/...`) se resuelven con
        // enlaces creados en ensureWinlatorCompatPaths.
        val wlBase = resolver.rootfsDir
        wlBase.mkdirs()
        BufferedInputStream(FileInputStream(archive)).use { ins ->
            ZstdCompressorInputStream(ins).use { zstd ->
                TarArchiveInputStream(zstd).use { tar ->
                    var e = tar.nextEntry
                    while (e != null) {
                        val name = e.name.replace('\\', '/').removePrefix("./")
                        if (name.startsWith("opt/") || name.startsWith("usr/lib/x86_64-linux-gnu/")) {
                            val target = safeResolve(wlBase, name)
                            when {
                                e.isDirectory -> target.mkdirs()
                                e.isSymbolicLink -> {
                                    target.parentFile?.mkdirs()
                                    target.deleteRecursively()
                                    runCatching {
                                        java.nio.file.Files.createSymbolicLink(
                                            target.toPath(),
                                            java.nio.file.Paths.get(e.linkName),
                                        )
                                    }
                                }
                                e.isLink -> {
                                    val link = e.linkName?.replace('\\', '/')?.removePrefix("./")
                                    if (!link.isNullOrBlank()) {
                                        val src = safeResolve(wlBase, link)
                                        target.parentFile?.mkdirs()
                                        runCatching { java.nio.file.Files.createLink(target.toPath(), src.toPath()) }
                                            .recover { runCatching { src.copyTo(target, overwrite = true) } }
                                    }
                                }
                                else -> {
                                    target.parentFile?.mkdirs()
                                    FileOutputStream(target).use { out -> tar.copyTo(out) }
                                    if ((e.mode and 0b111) != 0) target.setExecutable(true, true)
                                }
                            }
                        }
                        e = tar.nextEntry
                    }
                }
            }
        }
        return wlBase
    }

    /**
     * Wine 10.10 recompilado para Android 15+/targetSdk 35 (`.tgz` con
     * `bin/`, `lib/`, `share/`): se extrae **sobre `/opt/wine`** conservando
     * symlinks/hardlinks y el bit +x. Además limpia el prefijo compartido para
     * que `wineboot` lo regenere con el Wine nuevo (evita restos de DLL
     * antiguas en `system32`).
     */
    private suspend fun installWineAndroid(archive: File, tmpDir: File): File {
        val dest = File(resolver.rootfsDir, "opt/wine")
        dest.mkdirs()
        extract(archive, dest)
        markExecutable(dest)
        // El prefijo pudo crearse con el Wine anterior; se recrea para que use
        // el ntdll parcheado del lib dir.
        runCatching { resolver.prefixDir("winlator").deleteRecursively() }
        return dest
    }

    /** Reescribe el PT_INTERP de un ELF aarch64 por [newInterp]. */
    private fun patchElfInterp(file: File, newInterp: String) {
        val bytes = file.readBytes()
        if (bytes.size < 64 || bytes[0] != 0x7f.toByte() || bytes[1] != 'E'.code.toByte()) return
        if (bytes[4].toInt() != 2 || bytes[5].toInt() != 1) return // ELF64 + LE
        fun u16(o: Int) = (bytes[o].toInt() and 0xff) or ((bytes[o + 1].toInt() and 0xff) shl 8)
        fun u64(o: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = v or ((bytes[o + i].toLong() and 0xff) shl (8 * i))
            return v
        }
        val phoff = u64(32).toInt()
        val phentsize = u16(54)
        val phnum = u16(56)
        for (i in 0 until phnum) {
            val base = phoff + i * phentsize
            val type = (bytes[base].toInt() and 0xff) or ((bytes[base + 1].toInt() and 0xff) shl 8)
            if (type == 3) { // PT_INTERP
                val off = u64(base + 8).toInt()
                val sz = u64(base + 32).toInt()
                val nb = newInterp.toByteArray(Charsets.UTF_8)
                if (nb.size + 1 <= sz) {
                    System.arraycopy(nb, 0, bytes, off, nb.size)
                    for (j in nb.size until sz) bytes[off + j] = 0
                    file.writeBytes(bytes)
                }
                return
            }
        }
    }

    /**
     * RootFS de FEX (squashfs): se guarda tal cual en `runtime/tmp/fex-rootfs.sqsh`
     * (montado como `/tmp` en el contenedor). La extracción con `unsquashfs`
     * se hace al lanzar (necesita el rootfs arrancado).
     */
    private fun installFexRootfsImage(archive: File, tmpDir: File): File {
        val dest = resolver.fexRootfsImageFile()
        dest.parentFile?.mkdirs()
        runCatching { dest.delete() }
        archive.copyTo(dest, overwrite = true)
        return dest
    }

    /**
     * Extrae de un `.deb` (`ar` → `data.tar.zst` → tar) las entradas bajo
     * `<sourcePrefix>/<subpath>/…` a `<destRoot>/<sourcePrefix>/…`.
     */
    private fun extractDebTree(
        archive: File,
        tmpDir: File,
        sourcePrefix: String,
        destRoot: File,
        subpaths: List<String>,
    ) {
        tmpDir.mkdirs()
        val dataTar = File(tmpDir, "data.tar.pkg")
        var dataName = ""
        ArArchiveInputStream(BufferedInputStream(FileInputStream(archive))).use { ar ->
            var entry = ar.nextEntry
            while (entry != null) {
                if (entry.name.startsWith("data.tar")) {
                    dataName = entry.name
                    FileOutputStream(dataTar).use { out -> ar.copyTo(out) }
                    break
                }
                entry = ar.nextEntry
            }
        }
        if (!dataTar.isFile || dataName.isBlank()) {
            throw RuntimeKitException("El paquete no contiene data.tar")
        }

        val prefix = "$sourcePrefix/"
        BufferedInputStream(FileInputStream(dataTar)).use { buffered ->
            // El .deb puede comprimir data.tar con zstd (WineHQ) o xz (Hangover).
            val decompressed = when {
                dataName.endsWith(".zst") -> ZstdCompressorInputStream(buffered)
                dataName.endsWith(".xz") -> XZCompressorInputStream(buffered)
                dataName.endsWith(".gz") -> GzipCompressorInputStream(buffered)
                else -> buffered
            }
            decompressed.use { stream ->
                TarArchiveInputStream(stream).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val name = entry.name.replace('\\', '/').removePrefix("./")
                        val idx = name.indexOf(prefix)
                        if (idx >= 0) {
                            val rel = name.substring(idx + prefix.length)
                            if (rel.isNotEmpty() && subpaths.any { rel == it || rel.startsWith("$it/") }) {
                                val target = File(destRoot, "$sourcePrefix/$rel")
                                when {
                                    entry.isDirectory -> target.mkdirs()
                                    entry.isSymbolicLink -> {
                                        val link = entry.linkName
                                        if (!link.isNullOrBlank()) {
                                            target.parentFile?.mkdirs()
                                            runCatching {
                                                java.nio.file.Files.createSymbolicLink(
                                                    target.toPath(),
                                                    java.nio.file.Paths.get(link),
                                                )
                                            }
                                        }
                                    }
                                    else -> {
                                        target.parentFile?.mkdirs()
                                        FileOutputStream(target).use { out -> tar.copyTo(out) }
                                    }
                                }
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
        dataTar.delete()
    }

    /** Superpone el sistema base sin borrar la superp capa existente:
     *  los binarios del kit (usr/…) se conservan aunque se instale el
     *  rootfs después. */
    private suspend fun installRootfs(archive: File, tmpDir: File): File {
        val rootfs = resolver.rootfsDir
        // Base limpia: evita conservar un /bin o /lib reales (duplicados) de una
        // extracción previa incorrecta.
        runCatching { rootfs.deleteRecursively() }
        rootfs.mkdirs()
        extract(archive, tmpDir)
        // Overlay recursivo (preserva symlinks y no sigue el symlink `bin`
        // convirtiéndolo en directorio real de forma incorrecta).
        overlay(tmpDir, rootfs)
        // usrmerge: /bin, /sbin y /lib deben ser symlinks a usr/*. Si quedaron
        // como carpetas vacías, los shebang `#!/bin/sh` fallan en PRoot.
        listOf("bin" to "usr/bin", "sbin" to "usr/sbin", "lib" to "usr/lib").forEach { (name, target) ->
            val f = File(rootfs, name)
            val isLink = runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
            if (!isLink && f.isDirectory && f.listFiles()?.isEmpty() != false && File(rootfs, target).isDirectory) {
                runCatching {
                    f.deleteRecursively()
                    java.nio.file.Files.createSymbolicLink(f.toPath(), java.nio.file.Paths.get(target))
                }
            }
        }
        // El copiado pierde los bits de permiso: hay que devolver +x a los
        // binarios/loaders o PRoot no podrá ejecutarlos ("not found").
        markExecutable(rootfs)
        ensureBaseDirs(rootfs)
        return rootfs
    }

    /**
     * El artefacto de PRoot puede ser un tarball (se extrae y se busca el
     * binario) o un fichero binario suelto. Lo normaliza para el runtime.
     *
     * La build de Termux (5.1.107.89) trae el loader desacoplado en
     * `root/libexec/proot/` (su ruta compilada es la absoluta de Termux, por
     * eso la app la sobreescribe con `PROOT_LOADER*`) y sus bibliotecas en
     * `root/lib/`: el árbol completo debe quedarse íntegro en
     * `runtime/proot-dist/` y el binario se ejecuta desde ahí. Un binario
     * suelto sigue colocándose en `runtime/proot`.
     */
    private fun installProot(archive: File, tmpDir: File): File {
        val extracted = tryExtractSingleBinary(archive, tmpDir)
        return if (extracted != null) {
            val target = resolver.prootFile
            target.parentFile?.mkdirs()
            extracted.copyTo(target, overwrite = true)
            target.setExecutable(true, true)
            target
        } else {
            val treeDir = resolver.prootDistDir
            treeDir.deleteRecursively()
            treeDir.mkdirs()
            val extractedTree = runCatching {
                extract(archive, treeDir)
                true
            }.getOrDefault(false)
            val binary = if (extractedTree) findInTree(treeDir, listOf("proot", "proot-userland")) else null
            when {
                binary != null -> {
                    markProotTreeExecutable(treeDir)
                    resolver.prootDistBinaryFile()
                }
                isElf(archive) -> {
                    val target = resolver.prootFile
                    target.parentFile?.mkdirs()
                    archive.copyTo(target, overwrite = true)
                    target.setExecutable(true, true)
                    target
                }
                else -> throw RuntimeKitException("No se encontró el binario PRoot en el paquete")
            }
        }
    }

    /** Firma ELF (`\x7fELF`) de un binario suelto. */
    private fun isElf(file: File): Boolean =
        runCatching {
            readHead(file, 4).toList() ==
                listOf(0x7f.toByte(), 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
        }.getOrDefault(false)

    /** Marca como ejecutables el binario, su loader y librerías dentro del árbol de PRoot. */
    private fun markProotTreeExecutable(treeDir: File) {
        findInTree(treeDir, listOf("proot", "proot-userland"))?.setExecutable(true, true)
        File(treeDir, "root/libexec/proot").listFiles()?.filter { it.isFile }?.forEach { it.setExecutable(true, true) }
        File(treeDir, "root/lib").listFiles()?.filter { it.isFile }?.forEach { it.setExecutable(true, true) }
    }

    private fun prootTreeNeedsRepair(treeDir: File): Boolean {
        val binary = listOf(
            File(treeDir, "root/bin/proot"),
            File(treeDir, "root/bin/proot-userland"),
        ).firstOrNull { it.isFile }
        if (binary?.canExecute() == false) return true

        return listOf(File(treeDir, "root/libexec/proot"), File(treeDir, "root/lib"))
            .any { directory -> directory.listFiles()?.any { it.isFile && !it.canExecute() } == true }
    }

    /** Busca el primer archivo con uno de los nombres [names] bajo [dir]. */
    private fun findInTree(dir: File, names: List<String>): File? {
        if (!dir.isDirectory) return null
        dir.listFiles()?.forEach { child ->
            if (child.isFile && child.name in names) return child
        }
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) findInTree(child, names)?.let { return it }
        }
        return null
    }

    /** Intenta extraer el archivo; devuelve el único binario del tarball si lo hay. */
    private fun tryExtractSingleBinary(archive: File, tmpDir: File): File? {
        if (!tmpDir.exists()) tmpDir.mkdirs()
        return runCatching {
            extract(archive, tmpDir)
            val files = tmpDir.listFiles { f -> f.isFile }.orEmpty()
            if (files.size == 1) files.first() else null
        }.getOrElse { null }
    }

    /** Directorios mínimos que exige `rootfsUsable()` en el rootfs. */
    private fun ensureBaseDirs(rootfs: File) {
        // lib64 NO debe crearse como directorio, ya que Ubuntu Noble lo usa como symlink
        // o lo gestiona dpkg-divert. Crearlo como dir rompe la instalación de libc6:amd64.
        listOf("bin", "lib", "proc", "dev", "sys", "tmp", "etc", "usr").forEach { name ->
            File(rootfs, name).mkdirs()
        }
    }

    // ------------------------------------------------------------------
    //  Descarga con progreso y cancelación
    // ------------------------------------------------------------------

    /**
     * Descarga con **reanudación** (HTTP `Range`) y reintentos: si la conexión se
     * corta —o el usuario cierra la app— el fichero `.part` se conserva y el
     * siguiente intento continúa donde se quedó.
     */
    private fun download(release: RuntimeKitRelease, destination: File, onProgress: (Long, Long) -> Unit): Long {
        val sources = buildList {
            if (release.url.isNotBlank()) add(release.url)
            release.mirrors.filterTo(this) { it.isNotBlank() }
        }
        if (sources.isEmpty()) {
            throw RuntimeKitException("No hay URL de descarga para ${release.kind.label}")
        }
        var lastError: Exception? = null
        for ((index, source) in sources.withIndex()) {
            try {
                return downloadFrom(source, release, destination, onProgress)
            } catch (e: RuntimeKitCancelledException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w(
                    "RuntimeKit",
                    "espejo ${index + 1}/${sources.size} falló (${release.kind.id}): ${e.message}",
                )
            }
        }
        throw RuntimeKitException(
            "No se pudo descargar ${release.kind.label} de ningún espejo (${sources.size}): ${lastError?.message}",
            lastError,
        )
    }

    private fun downloadFrom(
        url: String,
        release: RuntimeKitRelease,
        destination: File,
        onProgress: (Long, Long) -> Unit,
    ): Long {
        // Un .part completo (p. ej. de un intento interrumpido justo al final)
        // no debe reanudarse: pedir `Range` en el EOF provoca 416/400 y deja la
        // instalación bloqueada. Se reutiliza tal cual (el SHA-256 se valida
        // después) o se descarta si sobra.
        val expected = release.sizeBytes
        if (expected > 0 && destination.isFile) {
            val len = destination.length()
            if (len == expected) return len
            if (len > expected) destination.delete()
        }
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < DOWNLOAD_MAX_ATTEMPTS) {
            attempt++
            val already = if (destination.isFile) destination.length() else 0L
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(com.harvey.pcruntimeparaandroid.data.net.MediaFireResolver.resolve(url)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 120_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", DOWNLOAD_USER_AGENT)
                    if (already > 0) setRequestProperty("Range", "bytes=$already-")
                }
                val code = connection.responseCode
                if (already > 0 && (code == 400 || code == 416)) {
                    // El servidor no acepta reanudar desde ahí (MediaFire suele
                    // devolver 400 y GitHub 416): se reinicia desde cero.
                    destination.delete()
                    throw RuntimeKitException("Reanudación rechazada ($code); se reinicia desde cero")
                }
                if (code !in 200..299) throw RuntimeKitException("Error de descarga HTTP $code")
                // 206 = el servidor acepta continuar desde el byte pedido.
                val resuming = already > 0 && code == HTTP_PARTIAL_CONTENT
                if (already > 0 && !resuming) destination.delete()
                if (resuming) {
                    // El servidor debe empezar EXACTAMENTE donde se pidió: un
                    // desajuste aquí deja un fichero con el tamaño correcto pero
                    // corrupto (y el checksum falla al final).
                    val start = connection.getHeaderField("Content-Range").orEmpty()
                        .substringAfter("bytes ", "")
                        .substringBefore("-")
                        .trim()
                        .toLongOrNull()
                    if (start != null && start != already) {
                        destination.delete()
                        throw RuntimeKitException("Reanudación desajustada (pedido $already, servidor $start)")
                    }
                }
                val base = if (resuming) already else 0L
                val reported = connection.contentLengthLong
                val total = if (reported > 0) reported + base else -1L
                connection.inputStream.use { input ->
                    FileOutputStream(destination, resuming).use { out ->
                        input.copyBounded(out, { written, _ -> onProgress(base + written, total) }, total)
                    }
                }
                if (total > 0 && destination.length() < total) {
                    throw RuntimeKitException("Descarga incompleta (${destination.length()} de $total bytes)")
                }
                return destination.length()
            } catch (e: RuntimeKitCancelledException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt >= DOWNLOAD_MAX_ATTEMPTS) break
                try {
                    Thread.sleep(DOWNLOAD_RETRY_DELAY_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } finally {
                connection?.disconnect()
            }
        }
        throw RuntimeKitException(
            "Error de red al descargar ${release.kind.label} tras $DOWNLOAD_MAX_ATTEMPTS intentos: ${lastError?.message}",
            lastError,
        )
    }

    private fun InputStream.copyBounded(out: FileOutputStream, onProgress: (Long, Long) -> Unit, total: Long): Long {
        val buffer = ByteArray(16 * 1024)
        var written = 0L
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            written += n
            onProgress(written, total)
        }
        return written
    }

    // ------------------------------------------------------------------
    //  Extracción (tar.gz) y helpers
    // ------------------------------------------------------------------

    private fun extract(archive: File, dest: File) {
        dest.mkdirs()
        BufferedInputStream(FileInputStream(archive)).use { buffered ->
            GzipCompressorInputStream(buffered).use { gzip ->
                TarArchiveInputStream(gzip).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val target = safeResolve(dest, entry.name)
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else if (entry.isSymbolicLink) {
                            entry.linkName?.takeIf { it.isNotBlank() }?.let { link ->
                                target.parentFile?.mkdirs()
                                // El destino puede existir de una extracción anterior.
                                runCatching { target.deleteRecursively() }
                                runCatching { java.nio.file.Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(link)) }
                                    .recover {
                                        runCatching { target.delete() }
                                        java.nio.file.Files.copy(
                                            tar, target.toPath(),
                                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                        )
                                    }
                            }
                        } else if (entry.isLink) {
                            // Hardlink: crear enlace al destino (o copiar). Si no se
                            // maneja, commons-compress da 0 bytes → binario vacío.
                            val link = entry.linkName?.takeIf { it.isNotBlank() }
                            if (link != null) {
                                val src = safeResolve(dest, link)
                                target.parentFile?.mkdirs()
                                runCatching { java.nio.file.Files.createLink(target.toPath(), src.toPath()) }
                                    .recover { runCatching { src.copyTo(target, overwrite = true) } }
                            }
                        } else {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { out -> tar.copyTo(out) }
                            // Conserva el bit de ejecución del tar: sin él, el
                            // kernel devuelve EACCES al ejecutar binarios e
                            // intérpretes (ld-linux) desde el rootfs.
                            if ((entry.mode and 0b111) != 0) {
                                target.setExecutable(true, true)
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
    }

    /** Fusiona [src] sobre [dst] (overlay): los archivos de src pisan a dst. */
    private fun overlay(src: File, dst: File) {
        src.listFiles()?.forEach { child ->
            val target = File(dst, child.name)
            if (isSymlink(child)) {
                target.parentFile?.mkdirs()
                val link = readLink(child)
                if (link != null) {
                    target.deleteRecursively()
                    runCatching {
                        java.nio.file.Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(link))
                    }.recover {
                        child.copyTo(target, overwrite = true)
                    }
                } else {
                    child.copyTo(target, overwrite = true)
                }
            } else if (child.isDirectory) {
                target.mkdirs()
                overlay(child, target)
            } else if (child.isFile) {
                target.parentFile?.mkdirs()
                child.copyTo(target, overwrite = true)
            }
        }
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun readLink(file: File): String? =
        runCatching { java.nio.file.Files.readSymbolicLink(file.toPath()).toString() }.getOrNull()

    /**
     * Establece el bit de ejecución en todos los archivos del rootfs:
     * binarios, intérpretes (ld-linux*) y librerías de Wine (dir
     * lib/wine: las .so x86_64 se mapean con PROT_EXEC via box64 y en
     * Android sin +x el mmap/dlopen falla con EACCES).
     *
     * El barrido es idempotente: [repairExecutableBits] solo lo lanza si
     * detecta que el bit se perdió en el binario principal.
     */
    suspend fun markExecutable(rootfs: File) = withContext(Dispatchers.IO) {
        executableBitsMutex.withLock { markExecutableBlocking(rootfs) }
    }

    private suspend fun markExecutableBlocking(rootfs: File) {
        val pending = ArrayDeque<File>()
        pending.add(rootfs)
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val dir = pending.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                when {
                    child.isDirectory -> pending.add(child)
                    child.isFile -> {
                        if (!child.setExecutable(true, true) && !child.canExecute()) {
                            throw RuntimeKitException("No se pudo habilitar ejecución en ${child.name}")
                        }
                    }
                }
            }
        }
    }

    private fun safeResolve(dest: File, name: String): File {
        val cleaned = name.replace('\\', '/')
        if (cleaned.startsWith("/")) throw RuntimeKitException("Ruta absoluta no permitida en el paquete")
        val parts = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw RuntimeKitException("Ruta insegura en el paquete")
        val resolved = parts.fold(dest) { acc, part -> File(acc, part) }
        if (!resolved.canonicalPath.startsWith(dest.canonicalPath)) {
            throw RuntimeKitException("Ruta insegura en el paquete")
        }
        return resolved
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun throwIfCancelled(key: String) {
        if (cancelled[key]?.get() == true) throw RuntimeKitCancelledException()
    }
}

class RuntimeKitException(message: String, cause: Throwable? = null) : Exception(message, cause)

class RuntimeKitCancelledException : Exception("Instalación cancelada")

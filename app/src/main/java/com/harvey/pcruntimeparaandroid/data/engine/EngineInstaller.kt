package com.harvey.pcruntimeparaandroid.data.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Descarga, verifica y descomprime componentes de forma atómica.
 *
 * Flujo:
 *  1. Descarga el artefacto a un fichero temporal con progreso parcial.
 *  2. Verifica su suma SHA-256 cuando el catálogo la expone.
 *  3. Descomprime a un directorio temporal (`engines/.tmp-*`).
 *  4. Renombra el directorio temporal al destino final `engines/<kind>/<version>`.
 *
 * Cualquier fallo intermedio limpia los restos, de modo que el estado
 * instalado siempre es completo.
 */
class EngineInstaller(private val context: Context) {

    val enginesRoot: File
        get() = File(context.filesDir, "engines").apply { mkdirs() }

    fun engineDir(kind: String, version: String): File = File(enginesRoot, "$kind/$version")

    fun isInstalled(kind: String, version: String): Boolean = engineDir(kind, version).exists()

    /** Bytes ocupados en disco por una versión instalada (0 si no existe). */
    fun installedSize(kind: String, version: String): Long {
        val dir = engineDir(kind, version)
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private val cancelled = ConcurrentHashMap<String, AtomicBoolean>()

    fun cancel(kind: String, version: String) {
        val flag = cancelled.computeIfAbsent(key(kind, version)) { AtomicBoolean() }
        flag.set(true)
    }

    /**
     * Instala (descarga + verifica + descomprime) la [release].
     * Devuelve el [File] del directorio de instalación.
     */
    suspend fun install(release: EngineRelease, onProgress: (EngineInstallProgress) -> Unit): File =
        withContext(Dispatchers.IO) {
            val key = key(release.kind, release.version)
            cancelled.put(key, AtomicBoolean(false))

            val target = engineDir(release.kind, release.version)
            val tmpDir = File(enginesRoot, ".tmp-${release.kind}-${release.version}-${System.currentTimeMillis()}")
            var archive: File? = null
            var completed = false
            try {
                if (target.exists()) throw EngineException("La versión ${release.version} ya está instalada")

                // Parcial estable: si se corta la red o se cierra la app, se reanuda (HTTP Range).
                archive = cachedArchive(context, release)

                onProgress(EngineInstallProgress(release.kind, release.version, "Descargando ${release.url}", null))
                val downloadFraction = download(release, archive) { written, total ->
                    throwIfCancelled(key)
                    val fraction = if (total > 0) (written.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                    onProgress(
                        EngineInstallProgress(
                            kind = release.kind,
                            version = release.version,
                            stage = "Descargando ${release.format.label}",
                            fraction = fraction,
                            writtenBytes = written,
                            totalBytes = total.takeIf { it > 0 },
                        )
                    )
                }

                if (release.sizeBytes > 0 && archive.length() != release.sizeBytes) {
                    // Parcial inservible: se borra para que el reintento empiece de cero.
                    archive.delete()
                    throw EngineException("Descarga incompleta (${archive.length()} de ${release.sizeBytes} bytes)")
                }

                if (release.sha256.isNotBlank()) {
                    onProgress(EngineInstallProgress(release.kind, release.version, "Verificando suma SHA-256", 1f))
                    throwIfCancelled(key)
                    val actual = sha256(archive)
                    if (!actual.equals(release.sha256, ignoreCase = true)) {
                        // Un parcial corrupto no se puede reanudar: se borra para
                        // reintentar desde cero (si no, quedaría atascado).
                        archive.delete()
                        throw EngineException(
                            "Checksum incorrecto.\nEsperado: ${release.sha256}\nObtenido: $actual"
                        )
                    }
                }

                onProgress(EngineInstallProgress(release.kind, release.version, "Descomprimiendo paquete", 1f))
                throwIfCancelled(key)
                extract(release.format, archive, tmpDir)

                throwIfCancelled(key)

                target.parentFile?.mkdirs()
                if (!tmpDir.renameTo(target)) {
                    if (!tmpDir.copyRecursively(target, overwrite = true)) {
                        throw EngineException("No se pudo mover el paquete a su destino")
                    }
                }

                File(target, ENGINE_MANIFEST).writeText(
                    buildString {
                        appendLine("kind=${release.kind}")
                        appendLine("version=${release.version}")
                        appendLine("url=${release.url}")
                        appendLine("sha256=${release.sha256}")
                        appendLine("size=${downloadFraction.toLong()}")
                    }
                )
                completed = true
                target
            } finally {
                // El .part solo se borra si terminó: si no, se conserva para reanudar.
                if (completed) archive?.delete()
                tmpDir.deleteRecursively()
                cancelled.remove(key)
            }
        }

    // ------------------------------------------------------------------
    //  Descarga con progreso y cancelación
    // ------------------------------------------------------------------

    /**
     * Descarga con **reanudación** (HTTP `Range`) y reintentos: conserva el `.part`
     * ante cortes de red o si el usuario cierra la app.
     */
    private fun download(release: EngineRelease, destination: File, onProgress: (Long, Long) -> Unit): Long {
        val sources = buildList {
            if (release.url.isNotBlank()) add(release.url)
            release.mirrors.filterTo(this) { it.isNotBlank() }
        }
        if (sources.isEmpty()) throw EngineException("No hay URL de descarga para ${release.kind} ${release.version}")
        // Si el .part ya está completo (intento interrumpido al final), se
        // reutiliza: pedir `Range` en el EOF provoca 416/400.
        val expected = release.sizeBytes
        if (expected > 0 && destination.isFile) {
            val len = destination.length()
            if (len == expected) return len
            if (len > expected) destination.delete()
        }
        var lastError: Exception? = null
        for ((index, source) in sources.withIndex()) {
            try {
                return downloadFrom(source, destination, onProgress)
            } catch (e: EngineCancelledException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w(
                    "EngineInstaller",
                    "espejo ${index + 1}/${sources.size} falló (${release.kind} ${release.version}): ${e.message}",
                )
            }
        }
        throw EngineException(
            "No se pudo descargar ${release.kind} ${release.version} de ningún espejo (${sources.size}): ${lastError?.message}",
        )
    }

    private fun downloadFrom(url: String, destination: File, onProgress: (Long, Long) -> Unit): Long {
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
                    setRequestProperty("User-Agent", com.harvey.pcruntimeparaandroid.data.net.DOWNLOAD_USER_AGENT)
                    if (already > 0) setRequestProperty("Range", "bytes=$already-")
                }
                val code = connection.responseCode
                if (already > 0 && (code == 400 || code == 416)) {
                    // MediaFire devuelve 400 y GitHub 416 si el rango empieza en
                    // el EOF: se borra el parcial y el siguiente intento empieza
                    // desde cero.
                    destination.delete()
                    throw EngineException("Reanudación rechazada ($code); se reinicia desde cero")
                }
                if (code !in 200..299) throw EngineException("Error de descarga HTTP $code")
                // 206 = el servidor acepta continuar desde el byte pedido.
                val resuming = already > 0 && code == HTTP_PARTIAL_CONTENT
                if (already > 0 && !resuming) destination.delete()
                if (resuming) {
                    // El servidor debe empezar EXACTAMENTE donde se pidió: un
                    // desajuste deja un fichero del tamaño correcto pero corrupto.
                    val start = connection.getHeaderField("Content-Range").orEmpty()
                        .substringAfter("bytes ", "")
                        .substringBefore("-")
                        .trim()
                        .toLongOrNull()
                    if (start != null && start != already) {
                        destination.delete()
                        throw EngineException("Reanudación desajustada (pedido $already, servidor $start)")
                    }
                }
                val base = if (resuming) already else 0L
                val reported = connection.contentLengthLong
                val total = if (reported > 0) reported + base else -1L
                connection.inputStream.use { input ->
                    java.io.FileOutputStream(destination, resuming).use { out ->
                        input.copyBounded(out, { written, _ -> onProgress(base + written, total) }, total)
                    }
                }
                if (total > 0 && destination.length() < total) {
                    throw EngineException("Descarga incompleta (${destination.length()} de $total bytes)")
                }
                return destination.length()
            } catch (e: EngineCancelledException) {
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
        throw EngineException("Error de red al descargar tras $DOWNLOAD_MAX_ATTEMPTS intentos: ${lastError?.message}")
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
    //  Extracción (tar.gz / tar.zst / zip) con guardas de ruta
    // ------------------------------------------------------------------

    private fun extract(format: EngineRelease.ArchiveFormat, archive: File, dest: File) {
        dest.mkdirs()
        val input = BufferedInputStream(FileInputStream(archive))
        when (format) {
            EngineRelease.ArchiveFormat.TAR_GZ ->
                extractTar(GzipCompressorInputStream(input), dest)
            EngineRelease.ArchiveFormat.TAR_ZST ->
                extractTar(ZstdCompressorInputStream(input), dest)
            EngineRelease.ArchiveFormat.ZIP -> {
                ZipArchiveInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (!zip.canReadEntryData(entry)) continue
                        val isDir = entry.isDirectory || entry.name.endsWith("/")
                        val target = safeResolve(dest, entry.name)
                        if (isDir) target.mkdirs()
                        else {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { out -> zip.copyTo(out) }
                        }
                    }
                }
            }
        }
    }

    private fun extractTar(decompressed: InputStream, dest: File) {
        decompressed.use { dec ->
            TarArchiveInputStream(dec).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    val target = safeResolve(dest, entry.name)
                    if (entry.isDirectory) target.mkdirs()
                    else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out -> tar.copyTo(out) }
                    }
                    entry = tar.nextEntry
                }
            }
        }
    }

    private fun safeResolve(dest: File, name: String): File {
        val cleaned = name.replace('\\', '/')
        if (cleaned.startsWith("/")) throw EngineException("Ruta absoluta no permitida en el paquete")
        val parts = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw EngineException("Ruta insegura en el paquete")
        val resolved = parts.fold(dest) { acc, part -> File(acc, part) }
        if (!resolved.canonicalPath.startsWith(dest.canonicalPath)) {
            throw EngineException("Ruta insegura en el paquete")
        }
        return resolved
    }

    // ------------------------------------------------------------------
    //  SHA-256
    // ------------------------------------------------------------------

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
        if (cancelled[key]?.get() == true) throw EngineCancelledException()
    }

    private fun key(kind: String, version: String): String = "$kind::$version"

    companion object {
        internal fun cachedArchive(context: Context, release: EngineRelease): File =
            File(context.cacheDir, "dl-${release.kind}-${release.version}.part")

        private const val ENGINE_MANIFEST = ".engine-manifest"
    }
}

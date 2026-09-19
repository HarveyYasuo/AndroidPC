package com.harvey.pcruntimeparaandroid.data.files

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.Deflater

/**
 * Gestión de archivos de juegos: instalación, importación, exportación y borrado.
 * Rutas internas → [gamesDir] (juegos), [iconsDir] (miniaturas), [fetchDir] (copias de lanzamiento).
 */
class GameFilesManager(private val context: Context) {

    val gamesDir: File get() = File(context.filesDir, "games").apply { mkdirs() }
    val externalDir: File get() = File(context.filesDir, "external")
    val iconsDir: File get() = File(context.filesDir, "icons")
    val fetchDir: File get() = File(context.filesDir, "fetch")

    data class FileEntry(
        val name: String,
        val sizeBytes: Long,
        val isDir: Boolean,
        val path: String,
    )

    /** Instala un .exe o .zip desde un URI (documento SAF). Devuelve el archivo copiado o null. */
    suspend fun installExe(uri: Uri, displayName: String? = null): File? = withContext(Dispatchers.IO) {
        val name = displayName ?: contentDisplayName(uri) ?: (uri.lastPathSegment ?: "juego.exe")
        val base = name.substringBeforeLast('.').ifBlank { "Juego" }
        val ext = name.substringAfterLast('.', "").lowercase()
        val destDir = File(gamesDir, sanitize(base)).apply { mkdirs() }
        val stream = context.contentResolver.openInputStream(uri) ?: return@withContext null
        if (ext == "zip") {
            stream.use { extractZip(it, destDir) }
            null
        } else {
            val target = File(destDir, sanitize(name))
            stream.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            }
            target
        }
    }

    /**
     * Importa una carpeta entera (SAF tree) copiándola dentro de [gamesDir].
     * Devuelve el nº de archivos.
     *
     * [onProgress] recibe `(done, total)`:
     *  - `total == 0` → fase de **análisis**: `done` = archivos encontrados hasta
     *    ahora (así se ve actividad desde el primer momento, sin parecer colgado).
     *  - `total > 0` → fase de **copia**: `done/total` es el porcentaje real.
     *
     * Se hace un inventario (una sola pasada) en lugar de contar y luego copiar
     * (dos pasadas), que duplicaba las consultas SAF y retrasaba el primer
     * progreso.
     */
    suspend fun importFolder(uri: Uri, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int =
        withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, uri) ?: return@withContext 0
            val dest = File(gamesDir, sanitize(root.name ?: "Importado")).apply { mkdirs() }

            val files = ArrayList<Pair<DocumentFile, String>>()
            collectFiles(root, "", files) { n -> onProgress(n, 0) }

            val total = files.size
            if (total == 0) {
                onProgress(0, 1)
                return@withContext 0
            }
            onProgress(0, total)
            var copied = 0
            files.forEach { (doc, rel) ->
                runCatching { copyFile(doc, File(dest, rel)) }
                copied++
                if (copied % 5 == 0 || copied == total) onProgress(copied, total)
            }
            copied
        }

    /** Recorre el árbol SAF y guarda (documento, ruta relativa) de cada archivo. */
    private fun collectFiles(
        doc: DocumentFile,
        relBase: String,
        out: MutableList<Pair<DocumentFile, String>>,
        onCount: (Int) -> Unit,
    ) {
        doc.listFiles().forEach { child ->
            val name = sanitize(child.name ?: "archivo")
            val rel = if (relBase.isEmpty()) name else "$relBase/$name"
            if (child.isDirectory) {
                collectFiles(child, rel, out, onCount)
            } else {
                out.add(child to rel)
                if (out.size % 20 == 0) onCount(out.size)
            }
        }
    }

    /** Copia un documento SAF a un fichero interno, creando los directorios. */
    private fun copyFile(doc: DocumentFile, dest: File) {
        dest.parentFile?.mkdirs()
        context.contentResolver.openInputStream(doc.uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
        }
    }

    /** Mueve una carpeta (SAF tree) a interno: copia + borrado de origen. */
    suspend fun moveToInternal(uri: Uri, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int =
        withContext(Dispatchers.IO) {
            val copied = importFolder(uri, onProgress)
            runCatching { DocumentFile.fromTreeUri(context, uri)?.listFiles()?.forEach { it.delete() } }
            copied
        }

    /** Exporta un juego a una carpeta destino (SAF tree), con meta `.pcr.json`. */
    suspend fun exportGame(game: GameEntity, destUri: Uri, onProgress: (Int) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, destUri) ?: return@withContext false
            val folder = root.createDirectory(sanitize(game.name)) ?: return@withContext false
            var copied = 0
            if (game.isContentUri) {
                context.contentResolver.openInputStream(Uri.parse(game.uri))?.use { input ->
                    val doc = folder.createFile("application/octet-stream", sanitize(game.fileName))
                    doc?.let { context.contentResolver.openOutputStream(it.uri)?.use { out -> input.copyTo(out) } }
                }
                copied = 1
            } else {
                val host = Uri.parse(game.uri).path?.let { File(it) } ?: return@withContext false
                val src = host.parentFile ?: host
                copyFileTreeToDoc(src, folder) {
                    copied++
                    onProgress(copied)
                }
            }
            writeMeta(folder, game.name, game.fileName, game.is64Bit)
            copied > 0
        }

    /** Exporta una carpeta interna (por nombre) al destino seleccionado. */
    suspend fun exportFolder(name: String, destUri: Uri, onProgress: (Int) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, destUri) ?: return@withContext false
            val folder = root.createDirectory(sanitize(name)) ?: return@withContext false
            val src = File(gamesDir, name)
            if (!src.exists()) return@withContext false
            var copied = 0
            copyFileTreeToDoc(src, folder) { copied++
                onProgress(copied)
            }
            writeMeta(folder, name, null, null)
            copied > 0
        }

    /**
     * Exporta una carpeta interna (por nombre) comprimida en un único `.zip`
     * (deflate, nivel medio) que incluye la meta `.pcr.json`. Ocupa menos y
     * se mueve/transfiere como un solo archivo.
     */
    suspend fun exportZip(name: String, destUri: Uri, onProgress: (Int) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            val src = File(gamesDir, name)
            if (!src.exists()) return@withContext false
            val root = DocumentFile.fromTreeUri(context, destUri) ?: return@withContext false
            val zipDoc = root.createFile("application/zip", sanitize(name) + ".zip") ?: return@withContext false
            val meta = JSONObject()
                .put("name", name)
                .put("exportedAs", "zip")
                .put("compression", "deflate")
                .toString()
            var copied = 0
            context.contentResolver.openOutputStream(zipDoc.uri)?.use { os ->
                ZipOutputStream(os.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry("game.pcr.json"))
                    zip.write(meta.toByteArray())
                    zip.closeEntry()
                    val base = src.absolutePath
                    val files = src.walkTopDown().filter { it.isFile }.toList()
                    files.forEach { f ->
                        val rel = f.absolutePath.removePrefix(base).trimStart(File.separatorChar).replace('\\', '/')
                        zip.putNextEntry(ZipEntry(rel))
                        f.inputStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                zip.write(buffer, 0, read)
                            }
                        }
                        zip.closeEntry()
                        copied++
                        onProgress(copied * 100 / files.size.coerceAtLeast(1))
                    }
                }
            }
            copied > 0
        }

    /** Elimina los archivos internos de un juego (y su copia de lanzamiento). */
    suspend fun deleteGameFiles(game: GameEntity): Boolean = withContext(Dispatchers.IO) {
        var deletedAny = false
        if (!game.isContentUri) {
            val path = Uri.parse(game.uri).path?.let { File(it) }
            val parent = path?.parentFile
            if (parent != null && parent.absolutePath.startsWith(gamesDir.absolutePath)) {
                deletedAny = parent.deleteRecursively()
            }
        }
        val fetch = File(fetchDir, "${game.id}.exe")
        if (fetch.parentFile?.let { File(it, fetch.name) }?.exists() == true) {
            deletedAny = fetch.delete() || deletedAny
        }
        deletedAny
    }

    /** Elimina una carpeta de [gamesDir] por nombre. */
    suspend fun deleteFolder(name: String): Boolean = withContext(Dispatchers.IO) {
        val dir = File(gamesDir, name)
        dir.exists() && dir.absolutePath.startsWith(gamesDir.absolutePath) && dir.deleteRecursively()
    }

    /** Búfer de copia (menos syscalls por archivo grande). */
    private val COPY_BUFFER_BYTES = 1 shl 17 // 128 KB

    /** Lista el contenido interno del almacén de juegos. */
    suspend fun internalEntries(): List<FileEntry> = withContext(Dispatchers.IO) {
        gamesDir.listFiles().orEmpty().map { f ->
            val size = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
            FileEntry(name = f.name, sizeBytes = size, isDir = f.isDirectory, path = f.absolutePath)
        }.sortedBy { it.name.lowercase() }
    }

    /** Bytes usados por el almacén interno y bytes libres en el dispositivo. */
    fun usage(): Pair<Long, Long> {
        val used = gamesDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
            externalDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
            iconsDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
            fetchDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val stat = StatFs(context.filesDir.absolutePath)
        return used to stat.availableBytes
    }

    private fun contentDisplayName(uri: Uri): String? =
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) c.getString(idx) else null
        }

    private fun sanitize(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifBlank { "Juego" }

    internal fun extractZip(input: InputStream, destDir: File) {
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val target = File(destDir, sanitize(entry.name))
                if (target.absolutePath.startsWith(destDir.absolutePath)) {
                    if (entry.isDirectory) target.mkdirs() else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out -> zip.copyTo(out) }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun copyFileTreeToDoc(src: File, dest: DocumentFile, onCopied: () -> Unit): Boolean {
        src.listFiles().orEmpty().forEach { f ->
            if (f.isDirectory) {
                dest.createDirectory(sanitize(f.name))?.let { copyFileTreeToDoc(f, it, onCopied) }
            } else {
                val doc = dest.createFile("application/octet-stream", sanitize(f.name))
                if (doc != null) {
                    context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                        f.inputStream().use { input -> input.copyTo(out) }
                    }
                    onCopied()
                }
            }
        }
        return src.listFiles().orEmpty().isNotEmpty()
    }

    private fun writeMeta(folder: DocumentFile, name: String, file: String?, is64: Boolean?) {
        val json = JSONObject()
            .put("name", name)
            .apply { if (file != null) put("file", file) }
            .apply { if (is64 != null) put("is64", is64) }
            .toString()
        folder.createFile("application/json", "${sanitize(name)}.pcr.json")?.let { meta ->
            context.contentResolver.openOutputStream(meta.uri)?.use { it.write(json.toByteArray()) }
        }
    }
}
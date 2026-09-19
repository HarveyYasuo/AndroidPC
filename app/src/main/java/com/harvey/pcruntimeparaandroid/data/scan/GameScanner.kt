package com.harvey.pcruntimeparaandroid.data.scan

import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import androidx.documentfile.provider.DocumentFile
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Detecta juegos de Windows (.exe) en el dispositivo y los convierte en
 * [GameEntity] listos para guardarse en Room.
 *
 * Origenes:
 *  - Directorio privado de la app (filesDir/games), sin permisos.
 *  - Carpetas del usuario seleccionadas con Storage Access Framework (SAF),
 *    cuyas URIs se persisten en DataStore.
 */
class GameScanner(private val context: Context) {

    private val peExtractor = PeIconExtractor()

    data class ScanResult(val games: List<GameEntity>, val errors: Int, val elapsedMs: Long)

    companion object {
        private const val MAX_DEPTH = 6
        private const val MAX_SCAN_RESULTS = 800
    }

    private val iconsDir: File
        get() = File(context.filesDir, "icons").apply { mkdirs() }

    private val internalGamesDir: File
        get() = File(context.filesDir, "games")

    /** Carpeta privada donde el usuario puede depositar sus .exe sin permisos. */
    fun gamesDir(): File {
        internalGamesDir.mkdirs()
        return internalGamesDir
    }

    /**
     * Devuelve una ruta real en el host para lanzar el ejecutable con PRoot/Wine.
     * Los juegos internos (`file:`) se usan directamente; los de SAF se copian
     * a `filesDir/fetch/<gameId>.exe` (reutilizando la copia si ya existe).
     */
    suspend fun exeForLaunch(game: GameEntity): File = withContext(Dispatchers.IO) {
        val uri = runCatching { Uri.parse(game.uri) }.getOrNull()
        val fileUri = uri?.takeIf { it.scheme == "file" }
        if (fileUri != null) {
            val asFile = runCatching { File(fileUri.path ?: "") }.getOrNull()
            if (asFile != null && asFile.isFile) return@withContext asFile
        }
        if (uri == null) throw IllegalArgumentException("Juego sin ubicación válida: ${game.name}")

        val fetchDir = File(context.filesDir, "fetch").apply { mkdirs() }
        val dest = File(fetchDir, "${game.id}.exe")
        if (!dest.isFile || dest.length() != game.sizeBytes) {
            context.contentResolver.openInputStream(uri)?.use { input ->
                bufferedCopy(input, FileOutputStream(dest))
            } ?: throw IllegalArgumentException("No se pudo leer ${game.name}")
        }
        dest
    }

    suspend fun scanAll(gameRoots: Collection<String>): ScanResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val games = ArrayList<GameEntity>()
        var errors = 0

        scanInternalDirectory(games) { errors++ }
        for (rootUri in gameRoots) {
            scanSaFDirectory(rootUri, games) { errors++ }
        }

        pruneStaleIcons(games)

        ScanResult(games, errors, System.currentTimeMillis() - start)
    }

    // ------------------------------------------------------------------
    // Escaneo del directorio privado
    // ------------------------------------------------------------------

    private fun scanInternalDirectory(games: MutableList<GameEntity>, onError: () -> Unit) {
        if (!internalGamesDir.exists()) return
        internalGamesDir.walkTopDown().maxDepth(MAX_DEPTH)
            .filter { it.isFile && it.extension.equals("exe", ignoreCase = true) }
            .takeWhile { games.size < MAX_SCAN_RESULTS }
            .forEach { file ->
                try {
                    games.add(analyzeAndBuild(file, isContentUri = false))
                } catch (e: Exception) {
                    onError()
                }
            }
    }

    // ------------------------------------------------------------------
    // Escaneo de carpetas SAF
    // ------------------------------------------------------------------

    private fun scanSaFDirectory(rootUri: String, games: MutableList<GameEntity>, onError: () -> Unit) {
        val uri = runCatching { Uri.parse(rootUri) }.getOrNull() ?: return
        val doc = DocumentFile.fromTreeUri(context, uri) ?: return
        if (!doc.canRead()) {
            onError()
            return
        }
        scanDocumentRecursive(doc, games, onError, depth = 0)
    }

    private fun scanDocumentRecursive(
        doc: DocumentFile,
        games: MutableList<GameEntity>,
        onError: () -> Unit,
        depth: Int,
    ) {
        if (depth > MAX_DEPTH || games.size >= MAX_SCAN_RESULTS) return
        val children = doc.listFiles()
        if (children.isEmpty()) return
        for (child in children) {
            if (games.size >= MAX_SCAN_RESULTS) return
            if (child.isDirectory) {
                scanDocumentRecursive(child, games, onError, depth + 1)
            } else if (child.name?.endsWith(".exe", ignoreCase = true) == true) {
                try {
                    games.add(analyzeAndBuild(child, isContentUri = true))
                } catch (e: Exception) {
                    onError()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Analisis y construccion de entidades
    // ------------------------------------------------------------------

    private fun analyzeAndBuild(file: File, isContentUri: Boolean): GameEntity {
        val result = peExtractor.analyze(file)
        val gameId = stableId(file.toURI().toString())
        val iconPath = result.icon?.let { saveIcon(gameId, it) }
        return GameEntity(
            id = gameId,
            name = file.nameWithoutExtension,
            fileName = file.name,
            folderPath = file.parentFile?.name ?: "",
            location = "Almacenamiento",
            uri = file.toURI().toString(),
            isContentUri = isContentUri,
            sizeBytes = file.length(),
            lastModified = file.lastModified(),
            iconPath = iconPath,
            is64Bit = result.is64Bit,
            addedAt = System.currentTimeMillis(),
        )
    }

    private fun analyzeAndBuild(doc: DocumentFile, isContentUri: Boolean): GameEntity {
        val uri = doc.uri
        val gameId = stableId(uri.toString())
        val temp = File.createTempFile("scan", ".exe", context.cacheDir)
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                bufferedCopy(input, FileOutputStream(temp))
            }
            val result = peExtractor.analyze(temp)
            val iconPath = result.icon?.let { saveIcon(gameId, it) }
            GameEntity(
                id = gameId,
                name = doc.name?.substringBeforeLast('.') ?: "Desconocido",
                fileName = doc.name ?: "game.exe",
                folderPath = uri.lastPathSegment?.substringBeforeLast('/') ?: "",
                location = "Almacenamiento",
                uri = uri.toString(),
                isContentUri = true,
                sizeBytes = doc.length(),
                lastModified = doc.lastModified(),
                iconPath = iconPath,
                is64Bit = result.is64Bit,
                addedAt = System.currentTimeMillis(),
            )
        } finally {
            temp.delete()
        }
    }

    private fun saveIcon(gameId: String, bitmap: Bitmap): String {
        val file = File(iconsDir, "$gameId.webp")
        if (!file.exists()) {
            FileOutputStream(file).use { out ->
                // WebP con pérdida controlada: 30-50 % más pequeño que PNG.
                // WEBP_LOSSY es API 30+; en versiones anteriores se usa WEBP.
                val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                bitmap.compress(format, 90, out)
            }
        }
        return file.absolutePath
    }

    private fun pruneStaleIcons(games: List<GameEntity>) {
        val referenced = games.mapNotNull { it.iconPath }.map { File(it).name }.toHashSet()
        iconsDir.listFiles()?.forEach { f ->
            if (f.name !in referenced) f.delete()
        }
    }

    private fun stableId(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Copia en bloques de 64 KB (mejor rendimiento I/O y menos picos de memoria). */
    private fun bufferedCopy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        input.use { inStream ->
            output.use { out ->
                while (true) {
                    val read = inStream.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            }
        }
    }
}
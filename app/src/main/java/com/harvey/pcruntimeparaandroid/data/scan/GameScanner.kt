package com.harvey.pcruntimeparaandroid.data.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.GameExecutable
import com.harvey.pcruntimeparaandroid.data.db.OnlineStatus
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteInstallationState
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteLibraryPolicy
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
 * Regla principal: **un juego por carpeta**. Antes se creaba una entrada por
 * cada `.exe` de la carpeta (helpers, desinstaladores, redistribuibles…), lo que
 * llenaba la biblioteca de duplicados. Ahora se elige el ejecutable principal
 * con una puntuación (nombre de la carpeta, tamaño, profundidad y, sobre todo,
 * que tenga icono) y se guarda una sola entrada con el nombre de la carpeta.
 *
 * Orígenes:
 *  - Directorio privado de la app (filesDir/games): cada subcarpeta importada
 *    es un juego; los .exe sueltos en la raíz también.
 *  - Carpetas del usuario seleccionadas con Storage Access Framework (SAF):
 *    si la carpeta elegida contiene .exe directamente, es un juego; si solo
 *    tiene subcarpetas, cada subcarpeta con ejecutables es un juego.
 */
class GameScanner(private val context: Context) {

    private val peExtractor = PeIconExtractor()

    data class ScanResult(val games: List<GameEntity>, val errors: Int, val elapsedMs: Long)

    /** Candidato a ejecutable principal dentro de una carpeta de juego. */
    private data class Candidate(
        val name: String,
        val size: Long,
        val depth: Int,
        val is64Bit: Boolean,
        val icon: Bitmap?,
        val file: File? = null,
        val doc: DocumentFile? = null,
    )

    companion object {
        private const val MAX_DEPTH = 6
        private const val MAX_EXES_PER_GAME = 200
        private const val MAX_ANALYZED_EXES = 6
        private const val MAX_SCAN_RESULTS = 800

        /** Neveras/instaladores que nunca son el juego. */
        private val HELPER_EXACT = setOf(
            "unins000", "unins001", "uninstall", "uninst", "setup", "install",
            "dxsetup", "dxwebsetup", "oalinst", "vcredist_x86", "vcredist_x64",
            "vc_redist.x86", "vc_redist.x64", "dotnetfx", "ndp48-x86-x64-allos-enu",
            "ue4prereqsetup_x64", "ue5prereqsetup_x64", "epicwebhelper",
            "steamclient_loader", "steamerrorreporter", "notification_helper",
            "unitycrashhandler32", "unitycrashhandler64", "crashreportclient",
            "wineboot", "winecfg", "winevdm", "explorer",
        )

        private val HELPER_PREFIXES = listOf(
            "unins", "uninstall", "setup", "install", "vcredist", "vc_redist",
            "dotnet", "dxsetup", "dxweb", "oalinst", "prereq", "crashhandler",
            "crashreport", "unitycrashhandler", "ue4prereq", "ue5prereq",
            "epicwebhelper", "steamerrorreporter",
        )

        private val COVER_NAMES = setOf(
            "cover", "icon", "logo", "folder", "poster", "boxart", "box", "art",
        )
        private val COVER_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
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
        val games = LinkedHashMap<String, GameEntity>()
        var errors = 0

        scanInternalDirectory(games) { errors++ }
        for (rootUri in gameRoots) {
            scanSaFRoot(rootUri, games) { errors++ }
        }

        pruneStaleIcons(games.values)

        ScanResult(games.values.toList(), errors, System.currentTimeMillis() - start)
    }

    // ------------------------------------------------------------------
    // Escaneo del directorio privado: una carpeta = un juego
    // ------------------------------------------------------------------

    private fun scanInternalDirectory(
        games: MutableMap<String, GameEntity>,
        onError: () -> Unit,
    ) {
        if (!internalGamesDir.exists()) return
        val children = internalGamesDir.listFiles() ?: return

        // .exe sueltos directamente en games/ (instalación individual).
        children.filter { it.isFile && isExe(it) }.forEach { file ->
            if (games.size >= MAX_SCAN_RESULTS) return
            runCatching {
                val built = buildInternalGame(
                    folder = file.parentFile ?: internalGamesDir,
                    displayName = file.nameWithoutExtension,
                    exes = listOf(file),
                )
                games[built.id] = built
            }.onFailure { onError() }
        }

        // Cada subcarpeta importada es UN juego, aunque contenga varios .exe.
        children.filter { it.isDirectory }.forEach { folder ->
            if (games.size >= MAX_SCAN_RESULTS) return
            val exes = collectInternalExes(folder)
            if (exes.isEmpty()) return@forEach
            runCatching {
                val built = buildInternalGame(
                    folder = folder,
                    displayName = folder.name,
                    exes = exes,
                )
                games[built.id] = built
            }.onFailure { onError() }
        }
    }

    private fun collectInternalExes(folder: File): List<File> {
        val out = ArrayList<File>()
        folder.walkTopDown()
            .maxDepth(MAX_DEPTH)
            .onEnter { it == folder || !it.name.startsWith(".") }
            .filter { it.isFile && isExe(it) }
            .take(MAX_EXES_PER_GAME)
            .forEach { out.add(it) }
        return out
    }

    private fun buildInternalGame(
        folder: File,
        displayName: String,
        exes: List<File>,
        gameIdOverride: String? = null,
    ): GameEntity {
        val analyzed = analyzeInternalCandidates(folder, exes)
        val primary = analyzed.maxByOrNull { c -> score(c, displayName) } ?: error("Sin ejecutables")
        val primaryFile = primary.file ?: error("Candidato sin fichero")
        val icon = primary.icon
            ?: analyzed.asSequence()
                .mapNotNull { it.icon }
                .maxByOrNull { it.width * it.height }
            ?: findInternalCover(folder)?.let { decodeCover(it) }
        val (onlineStatus, networkNotes) = detectOnlineStatus(folder, exes)
        val gameId = gameIdOverride ?: stableId(primaryFile.absolutePath)
        return GameEntity(
            id = gameId,
            name = displayName.ifBlank { primary.name.substringBeforeLast('.') },
            fileName = primary.name,
            folderPath = folder.name,
            location = "Almacenamiento interno",
            uri = primaryFile.toURI().toString(),
            isContentUri = false,
            sizeBytes = primary.size,
            lastModified = primaryFile.lastModified(),
            iconPath = icon?.let { saveIcon(gameId, it) },
            is64Bit = primary.is64Bit,
            onlineStatus = onlineStatus,
            networkNotes = networkNotes,
            addedAt = System.currentTimeMillis(),
        )
    }

    /**
     * Register a natively revalidated Steam Lite installation without copying it.
     * Uses the SAME PE icon/architecture scan and main-exe ranking as AndroidPC.
     * Never scans or trusts the historical registry alone.
     */
    suspend fun verifiedSteamLiteGame(
        appId: Long,
        title: String,
        snapshot: SteamLiteInstallationState,
    ): GameEntity? = withContext(Dispatchers.IO) {
        val root = SteamLiteLibraryPolicy.installationRoot(context.filesDir, appId)
            ?: return@withContext null
        val exes = SteamLiteLibraryPolicy.verifiedExecutables(
            context.filesDir, appId, snapshot,
        ) ?: return@withContext null
        val displayName = title.trim().take(160).ifEmpty { "Steam $appId" }
        val built = buildInternalGame(
            folder = root,
            displayName = displayName,
            exes = exes,
            gameIdOverride = "steam-lite-$appId",
        )
        val primary = runCatching { File(Uri.parse(built.uri).path ?: "") }
            .getOrNull()?.canonicalFile ?: return@withContext null
        val index = exes.indexOfFirst { it == primary }
        if (index < 0) return@withContext null
        // Trust the architecture recorded by the native PE parser rather
        // than the UI icon extractor's previous "false on parse error".
        val is64 = when (snapshot.executables[index].machine) {
            "x86_64" -> true
            "x86" -> false
            else -> return@withContext null
        }
        built.copy(
            is64Bit = is64,
            location = "Steam Lite",
            folderPath = "Steam Lite/$appId",
        )
    }

    /** Analiza los candidatos internos (lectura directa, sin copias). */
    private fun analyzeInternalCandidates(folder: File, exes: List<File>): List<Candidate> {
        val depthOf = { f: File ->
            f.absolutePath.removePrefix(folder.absolutePath).count { it == File.separatorChar }
        }
        val usable = exes.filter { !isHelperExe(it.nameWithoutExtension) }
        val base = usable.ifEmpty { exes }
        // Aseguramos que el .exe que se llama como la carpeta siempre se analiza.
        val named = base.filter { nameMatches(it.name, folder.name) > 0 }
        val pool = (named + base.sortedByDescending { it.length() } + exes.sortedByDescending { it.length() })
            .distinctBy { it.absolutePath }
            .take(MAX_ANALYZED_EXES)
        return pool.map { file ->
            val result = runCatching { peExtractor.analyze(file) }.getOrNull()
            Candidate(
                name = file.name,
                size = file.length(),
                depth = depthOf(file),
                is64Bit = result?.is64Bit ?: false,
                icon = result?.icon,
                file = file,
            )
        }
    }

    private fun findInternalCover(folder: File): File? {
        val byName = folder.walkTopDown()
            .maxDepth(2)
            .filter { it.isFile && it.extension.lowercase() in COVER_EXTENSIONS }
            .filter {
                val base = it.nameWithoutExtension.lowercase()
                base in COVER_NAMES || base == folder.name.lowercase()
            }
            .maxByOrNull { it.length() }
        if (byName != null) return byName
        // Cualquier imagen grande de la raíz (muchos repacks incluyen una portada).
        return folder.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in COVER_EXTENSIONS }
            ?.maxByOrNull { it.length() }
    }

    private fun decodeCover(file: File): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > 1024 || opts.outHeight / sample > 1024) sample *= 2
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    // ------------------------------------------------------------------
    // Escaneo de carpetas SAF
    // ------------------------------------------------------------------

    private fun scanSaFRoot(
        rootUri: String,
        games: MutableMap<String, GameEntity>,
        onError: () -> Unit,
    ) {
        val uri = runCatching { Uri.parse(rootUri) }.getOrNull() ?: return
        val doc = DocumentFile.fromTreeUri(context, uri) ?: return
        if (!doc.canRead()) {
            onError()
            return
        }
        val children = doc.listFiles()
        val directExes = children.filter { it.isFile && isExe(it.name) }
        if (directExes.isNotEmpty()) {
            // La carpeta elegida ES el juego: no recorremos sus subcarpetas
            // (suelen ser datos, redistribuibles o herramientas).
            runCatching {
                val built = buildSafGame(doc, directExes.map { it to 0 }, doc.name ?: "Juego")
                games[built.id] = built
            }.onFailure { onError() }
            return
        }
        // Carpeta contenedora: cada subcarpeta con .exe es un juego.
        for (sub in children.filter { it.isDirectory }) {
            if (games.size >= MAX_SCAN_RESULTS) return
            val exes = collectSafExes(sub, depth = 1)
            if (exes.isEmpty()) continue
            runCatching {
                val built = buildSafGame(sub, exes, sub.name ?: "Juego")
                games[built.id] = built
            }.onFailure { onError() }
        }
    }

    private fun collectSafExes(
        doc: DocumentFile,
        depth: Int,
    ): List<Pair<DocumentFile, Int>> {
        if (depth > MAX_DEPTH) return emptyList()
        val out = ArrayList<Pair<DocumentFile, Int>>()
        fun walk(current: DocumentFile, currentDepth: Int) {
            if (out.size >= MAX_EXES_PER_GAME || currentDepth > MAX_DEPTH) return
            val children = runCatching { current.listFiles() }.getOrDefault(emptyArray())
            for (child in children) {
                if (out.size >= MAX_EXES_PER_GAME) return
                if (child.isDirectory) {
                    walk(child, currentDepth + 1)
                } else if (isExe(child.name)) {
                    out.add(child to currentDepth)
                }
            }
        }
        walk(doc, depth)
        return out
    }

    private fun buildSafGame(
        folder: DocumentFile,
        exes: List<Pair<DocumentFile, Int>>,
        displayName: String,
    ): GameEntity {
        // Orden previo por nombre/tamaño/profundidad para copiar y analizar solo
        // los mejores candidatos (evita copiar todos los .exe de la carpeta).
        val preRanked = exes
            .filter { !isHelperExe(it.first.name?.substringBeforeLast('.') ?: "") }
            .sortedWith(
                compareByDescending<Pair<DocumentFile, Int>> { nameMatches(it.first.name ?: "", displayName) }
                    .thenByDescending { it.first.length() }
                    .thenBy { it.second },
            )
        val pool = (preRanked.ifEmpty { exes }).take(3)
        val analyzed = ArrayList<Candidate>(pool.size)
        for ((doc, depth) in pool) {
            val temp = File.createTempFile("scan", ".exe", context.cacheDir)
            try {
                context.contentResolver.openInputStream(doc.uri)?.use { input ->
                    bufferedCopy(input, FileOutputStream(temp))
                }
                val result = runCatching { peExtractor.analyze(temp) }.getOrNull()
                analyzed.add(
                    Candidate(
                        name = doc.name ?: "game.exe",
                        size = doc.length(),
                        depth = depth,
                        is64Bit = result?.is64Bit ?: false,
                        icon = result?.icon,
                        doc = doc,
                    )
                )
            } finally {
                temp.delete()
            }
            // En SAF cada análisis cuesta copiar el .exe; en cuanto el mejor
            // candidato trae icono no hace falta seguir copiando los demás.
            if (analyzed.last().icon != null) break
        }
        val primary = analyzed.maxByOrNull { c -> score(c, displayName) } ?: error("Sin ejecutables")
        val doc = primary.doc ?: error("Candidato sin documento")
        val gameId = stableId(doc.uri.toString())
        val icon = primary.icon
            ?: analyzed.asSequence().mapNotNull { it.icon }.maxByOrNull { it.width * it.height }
            ?: findSafCover(doc)?.let { decodeCoverTemp(it) }
        val (onlineStatus, networkNotes) = detectOnlineStatusSaF(folder, exes)
        return GameEntity(
            id = gameId,
            name = displayName.ifBlank { primary.name.substringBeforeLast('.') },
            fileName = primary.name,
            folderPath = displayName,
            location = "Almacenamiento",
            uri = doc.uri.toString(),
            isContentUri = true,
            sizeBytes = primary.size,
            lastModified = doc.lastModified(),
            iconPath = icon?.let { saveIcon(gameId, it) },
            is64Bit = primary.is64Bit,
            onlineStatus = onlineStatus,
            networkNotes = networkNotes,
            addedAt = System.currentTimeMillis(),
        )
    }

    private fun findSafCover(folder: DocumentFile): File? {
        val candidates = runCatching { folder.listFiles() }.getOrDefault(emptyArray())
            .filter { it.isFile }
            .filter {
                val name = it.name?.lowercase() ?: return@filter false
                val ext = name.substringAfterLast('.', "")
                ext in COVER_EXTENSIONS
            }
            .filter {
                val base = it.name?.substringBeforeLast('.')?.lowercase() ?: ""
                base in COVER_NAMES || base == (folder.name ?: "").lowercase()
            }
        val best = candidates.maxByOrNull { it.length() } ?: return null
        val temp = File.createTempFile("cover", ".img", context.cacheDir)
        context.contentResolver.openInputStream(best.uri)?.use { input ->
            bufferedCopy(input, FileOutputStream(temp))
        }
        return temp
    }

    private fun decodeCoverTemp(file: File): Bitmap? = try {
        decodeCover(file)
    } finally {
        file.delete()
    }

    // ------------------------------------------------------------------
    // Puntuación del ejecutable principal
    // ------------------------------------------------------------------

    private fun score(candidate: Candidate, folderName: String): Long {
        val name = candidate.name.lowercase()
        val base = name.substringBeforeLast('.')
        val folder = folderName.lowercase().trim()
        var s = 0L
        if (folder.isNotEmpty()) {
            if (base == folder) s += 1_200
            else if (base.contains(folder) || folder.contains(base)) s += 450
        }
        // Tamaño: el binario principal suele ser el más grande (tope 2 GB).
        s += (candidate.size / (1024L * 1024L)).coerceIn(0L, 2_000L)
        s += (300L - candidate.depth * 40L).coerceAtLeast(0L)
        if (candidate.is64Bit) s += 40
        if (candidate.icon != null) s += 1_500
        if (base.contains("launcher")) s += 120
        if (base.contains("game")) s += 60
        if (isHelperExe(base)) s -= 5_000
        if (base.contains("crash") || base.contains("report") || base.contains("helper")) s -= 2_000
        return s
    }

    private fun nameMatches(exeName: String, folderName: String): Int {
        val base = exeName.substringBeforeLast('.').lowercase()
        val folder = folderName.lowercase().trim()
        if (folder.isEmpty()) return 0
        return when {
            base == folder -> 3
            base.contains(folder) || folder.contains(base) -> 2
            else -> 0
        }
    }

    private fun isHelperExe(nameWithoutExtension: String): Boolean {
        val n = nameWithoutExtension.lowercase()
        if (n in HELPER_EXACT) return true
        return HELPER_PREFIXES.any { n.startsWith(it) }
    }

    private fun isExe(file: File): Boolean = file.isFile && file.extension.equals("exe", ignoreCase = true)

    private fun isExe(name: String?): Boolean =
        name != null && name.endsWith(".exe", ignoreCase = true)

    // ------------------------------------------------------------------
    //  Ejecutable principal por juego
    // ------------------------------------------------------------------

    /** Lista los .exe de la carpeta del juego para que el usuario elija uno. */
    suspend fun executablesFor(game: GameEntity): List<GameExecutable> = withContext(Dispatchers.IO) {
        val out = ArrayList<GameExecutable>()
        if (game.isContentUri) {
            val parent = runCatching {
                DocumentFile.fromSingleUri(context, Uri.parse(game.uri))?.parentFile
            }.getOrNull()
            if (parent != null) {
                fun walk(dir: DocumentFile, depth: Int) {
                    if (depth > MAX_DEPTH || out.size >= 100) return
                    runCatching { dir.listFiles() }.getOrDefault(emptyArray()).forEach { child ->
                        if (out.size >= 100) return
                        if (child.isDirectory) {
                            walk(child, depth + 1)
                        } else if (isExe(child.name)) {
                            out.add(
                                GameExecutable(
                                    displayName = child.name ?: "game.exe",
                                    uri = child.uri.toString(),
                                    isContentUri = true,
                                    sizeBytes = child.length(),
                                )
                            )
                        }
                    }
                }
                walk(parent, 0)
            }
        } else {
            val file = runCatching { File(Uri.parse(game.uri).path ?: "") }.getOrNull()
            val folder = file?.parentFile
            if (folder != null) {
                folder.walkTopDown()
                    .maxDepth(MAX_DEPTH)
                    .filter { it.isFile && isExe(it) }
                    .take(100)
                    .forEach {
                        out.add(
                            GameExecutable(
                                displayName = it.name,
                                uri = it.toURI().toString(),
                                isContentUri = false,
                                sizeBytes = it.length(),
                            )
                        )
                    }
            }
        }
        // El actual primero; los helpers al final; el resto por nombre.
        if (out.isEmpty()) {
            out.add(
                GameExecutable(
                    displayName = game.fileName,
                    uri = game.uri,
                    isContentUri = game.isContentUri,
                    sizeBytes = game.sizeBytes,
                )
            )
        }
        val current = game.fileName.lowercase()
        out.sortedWith(
            compareBy<GameExecutable> { it.displayName.lowercase() != current }
                .thenBy { isHelperExe(it.displayName.substringBeforeLast('.')) }
                .thenBy { it.displayName.lowercase() },
        )
    }

    /**
     * Cambia el ejecutable principal, respetando nombre de juego y carpeta.
     * Devuelve la entidad actualizada (con `customExecutable = true`) o null.
     */
    suspend fun applyExecutable(game: GameEntity, option: GameExecutable): GameEntity? =
        withContext(Dispatchers.IO) {
            try {
                val temp: File?
                val analysis: PeIconExtractor.Result?
                var lastModified = game.lastModified
                if (option.isContentUri) {
                    temp = File.createTempFile("exe", ".exe", context.cacheDir)
                    context.contentResolver.openInputStream(Uri.parse(option.uri))?.use { input ->
                        bufferedCopy(input, FileOutputStream(temp))
                    }
                    analysis = runCatching { peExtractor.analyze(temp) }.getOrNull()
                    temp.delete()
                } else {
                    val file = File(Uri.parse(option.uri).path ?: return@withContext null)
                    analysis = runCatching { peExtractor.analyze(file) }.getOrNull()
                    lastModified = file.lastModified()
                }
                val iconPath = analysis?.icon?.let { saveIcon(game.id, it, overwrite = true) } ?: game.iconPath
                game.copy(
                    uri = option.uri,
                    fileName = option.displayName,
                    sizeBytes = option.sizeBytes,
                    is64Bit = analysis?.is64Bit ?: game.is64Bit,
                    iconPath = iconPath,
                    customExecutable = true,
                    lastModified = lastModified,
                )
            } catch (e: Exception) {
                null
            }
        }

    /**
     * Detecta anticheats conocidos que impiden el multijugador bajo Wine. El
     * estado solo se usa como aviso; el usuario puede cambiarlo en la app.
     */
    private fun detectOnlineStatus(
        folder: File,
        exes: List<File>,
    ): Pair<OnlineStatus, String?> {
        val names = ArrayList<String>(exes.size + 32)
        exes.forEach { names.add(it.name.lowercase()) }
        runCatching { folder.listFiles()?.take(64)?.forEach { names.add(it.name.lowercase()) } }
        return onlineStatusFromNames(names)
    }

    private fun detectOnlineStatusSaF(
        folder: DocumentFile,
        exes: List<Pair<DocumentFile, Int>>,
    ): Pair<OnlineStatus, String?> {
        val names = ArrayList<String>(exes.size + 32)
        exes.forEach { names.add((it.first.name ?: "").lowercase()) }
        runCatching { folder.listFiles()?.take(64)?.forEach { names.add((it.name ?: "").lowercase()) } }
        return onlineStatusFromNames(names)
    }

    private fun onlineStatusFromNames(names: List<String>): Pair<OnlineStatus, String?> {
        val blocked = names.any { n ->
            n.contains("easyanticheat") ||
                n.contains("battleye") ||
                n.contains("start_protected_game") ||
                n.contains("anticheat") ||
                n.contains("eac_launcher")
        }
        return if (blocked) {
            OnlineStatus.BLOCKED to
                "Se detectó un anticheat (EasyAntiCheat/BattlEye). El multijugador online " +
                "no funciona bajo Wine; el modo un jugador sí."
        } else {
            OnlineStatus.UNKNOWN to null
        }
    }

    // ------------------------------------------------------------------
    // Iconos
    // ------------------------------------------------------------------

    private fun saveIcon(gameId: String, bitmap: Bitmap, overwrite: Boolean = false): String {
        val file = File(iconsDir, "$gameId.webp")
        if (overwrite || !file.exists()) {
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

    /**
     * Borra iconos huérfanos. Se da un margen de 24 h para no eliminar el icono
     * de un juego que no se pudo leer en un escaneo puntual (permiso/SAF lento).
     */
    private fun pruneStaleIcons(games: Collection<GameEntity>) {
        val referenced = games.mapNotNull { it.iconPath }.map { File(it).name }.toHashSet()
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        iconsDir.listFiles()?.forEach { f ->
            // Steam Lite registrations are stored in Room rather than the
            // regular games/ scan. Their icons are not orphaned just because
            // this scan did not traverse the Steam storage directory.
            if (f.name.startsWith("steam-lite-")) return@forEach
            if (f.name !in referenced && f.lastModified() < cutoff) f.delete()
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

package com.harvey.pcruntimeparaandroid.data.mods

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Gestor de mods (Fase 12): importa mods desde SAF a `filesDir/mods/<nombre>`
 * y los aplica sobre juegos internos, manteniendo una copia de seguridad
 * (`filesDir/mods-backup/<juego>`) para poder revertirlos.
 */
class ModsManager(private val context: Context) {

    data class ModInfo(val name: String, val sizeBytes: Long)

    val modsRoot: File get() = File(context.filesDir, "mods")
    val backupsRoot: File get() = File(context.filesDir, "mods-backup")
    val gamesRoot: File get() = File(context.filesDir, "games")

    /** Importa una carpeta SAF como mod. Devuelve el nombre del mod o null. */
    suspend fun importFromUri(uri: Uri): String? = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, uri) ?: return@withContext null
        val name = sanitize(root.name ?: "mod").ifBlank { "mod" }
        val dest = File(modsRoot, name).apply { mkdirs() }
        copyTree(root, dest)
        name
    }

    suspend fun mods(): List<ModInfo> = withContext(Dispatchers.IO) {
        modsRoot.listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { ModInfo(it.name, it.walkTopDown().filter { f -> f.isFile }.sumOf { f -> f.length() }) }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Aplica [modName] sobre la carpeta interna [gameFolder], haciendo copia de
     * seguridad previa la primera vez. Devuelve si se modificó algo.
     */
    suspend fun applyToGame(modName: String, gameFolder: String): Boolean = withContext(Dispatchers.IO) {
        val mod = File(modsRoot, modName)
        val game = File(gamesRoot, gameFolder)
        if (!mod.isDirectory || !game.isDirectory) return@withContext false
        backup(game)
        var copied = 0
        mod.walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = file.absolutePath.removePrefix(mod.absolutePath).trimStart(File.separatorChar)
            val target = File(game, rel)
            if (!target.absolutePath.startsWith(game.absolutePath)) return@forEach
            target.parentFile?.mkdirs()
            file.copyTo(target, overwrite = true)
            copied++
        }
        copied > 0
    }

    /** Revierte un juego interno a su copia de seguridad previa a los mods. */
    suspend fun restore(gameFolder: String): Boolean = withContext(Dispatchers.IO) {
        val game = File(gamesRoot, gameFolder)
        val backup = File(backupsRoot, gameFolder)
        if (!backup.isDirectory || !game.isDirectory) return@withContext false
        game.deleteRecursively()
        game.mkdirs()
        backup.copyRecursively(game, overwrite = true)
        true
    }

    /** Elimina un mod importado. */
    suspend fun deleteMod(modName: String): Boolean = withContext(Dispatchers.IO) {
        val mod = File(modsRoot, modName)
        mod.isDirectory && mod.deleteRecursively()
    }

    private fun backup(game: File) {
        val backup = File(backupsRoot, game.name)
        if (backup.isDirectory) return
        backup.parentFile?.mkdirs()
        game.copyRecursively(backup, overwrite = true)
    }

    private fun copyTree(doc: DocumentFile, dest: File) {
        doc.listFiles().forEach { child ->
            if (child.isDirectory) {
                copyTree(child, File(dest, sanitize(child.name ?: "carpeta")).apply { mkdirs() })
            } else {
                runCatching {
                    context.contentResolver.openInputStream(child.uri)?.use { input ->
                        File(dest, sanitize(child.name ?: "archivo"))
                            .outputStream().use { out -> input.copyTo(out) }
                    }
                }
            }
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifBlank { "mod" }
}
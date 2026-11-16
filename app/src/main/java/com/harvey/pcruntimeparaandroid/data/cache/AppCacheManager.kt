package com.harvey.pcruntimeparaandroid.data.cache

import android.content.Context
import coil.Coil
import coil.imageLoader
import java.io.File

/**
 * Gestión central de cachés de la app (Fase 10 — Optimización).
 *
 * Categorías:
 *  - `icons`       — portadas extraídas de los .exe (regenerables al escanear).
 *  - `fetch`       — copias de lanzamiento de juegos SAF (regenerables al lanzar).
 *  - `shaders`     — caché de shaders de Mesa/DXVK (valiosa, solo borrado manual).
 *  - `coil`        — caché de disco de Coil (imágenes decodificadas).
 *  - `box64`       — cachés de traducción Box64 dentro de los prefijos.
 */
class AppCacheManager(private val context: Context) {

    val iconsDir: File get() = File(context.filesDir, "icons")
    val fetchDir: File get() = File(context.filesDir, "fetch")
    val shaderCacheDir: File get() = File(context.filesDir, "shader-cache")
    val coilDir: File get() = File(context.cacheDir, "coil")
    val prefixesDir: File get() = File(context.filesDir, "prefixes")

    data class CacheCategory(
        val key: String,
        val label: String,
        val sizeBytes: Long,
        val fileCount: Int,
    )

    /** Recorre un directorio y devuelve tamaño total y nº de archivos. */
    private fun measure(dir: File): Pair<Long, Int> {
        if (!dir.isDirectory) return 0L to 0
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        return files.sumOf { it.length() } to files.size
    }

    /** Tamaño de todas las categorías (operación I/O, llamar fuera de la UI). */
    fun categories(): List<CacheCategory> {
        val (iconSize, iconCount) = measure(iconsDir)
        val (fetchSize, fetchCount) = measure(fetchDir)
        val (shaderSize, shaderCount) = measure(shaderCacheDir)
        val (coilSize, coilCount) = measure(coilDir)
        val (box64Size, box64Count) = measureBox64()
        return listOf(
            CacheCategory("icons", "Portadas", iconSize, iconCount),
            CacheCategory("fetch", "Copias de lanzamiento", fetchSize, fetchCount),
            CacheCategory("shaders", "Shaders", shaderSize, shaderCount),
            CacheCategory("coil", "Caché Coil", coilSize, coilCount),
            CacheCategory("box64", "Box64 (prefijos)", box64Size, box64Count),
        )
    }

    private fun measureBox64(): Pair<Long, Int> {
        if (!prefixesDir.isDirectory) return 0L to 0
        var size = 0L
        var count = 0
        prefixesDir.listFiles().orEmpty().forEach { prefix ->
            val cacheRoot = File(prefix, ".box64")
            if (cacheRoot.isDirectory) {
                val (s, c) = measure(cacheRoot)
                size += s
                count += c
            }
        }
        return size to count
    }

    fun clearCategory(key: String): Boolean = when (key) {
        "icons" -> deleteTree(iconsDir)
        "fetch" -> deleteTree(fetchDir)
        "shaders" -> deleteTree(shaderCacheDir)
        "coil" -> { clearCoilCache(); deleteTree(coilDir) }
        "box64" -> deleteBox64Caches()
        else -> false
    }

    /** Only historical Wine/Box64 diagnostic logs; not games, profiles or Steam sessions. */
    fun clearDiagnosticLogs(): Boolean = deleteTree(File(context.filesDir, "logs"))

    fun clearAll() {
        deleteTree(iconsDir)
        deleteTree(fetchDir)
        deleteTree(shaderCacheDir)
        clearCoilCache()
        deleteTree(coilDir)
        deleteBox64Caches()
    }

    /**
     * Elimina copias de lanzamiento huérfanas (ya no referenciadas por la
     * biblioteca) y aplica un presupuesto máximo a las de mayor antigüedad.
     * Devuelve bytes liberados.
     */
    fun trimFetchCopies(keepIds: Set<String>, budgetBytes: Long = DEFAULT_FETCH_BUDGET): Long {
        val dir = fetchDir
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles().orEmpty()
            .filter { it.name !in keepIds }
            .forEach { freed += it.length(); it.delete() }
        val remaining = dir.listFiles().orEmpty().sortedBy { it.lastModified() }
        var total = remaining.sumOf { it.length() }
        for (file in remaining) {
            if (total <= budgetBytes) break
            total -= file.length()
            freed += file.length()
            file.delete()
        }
        return freed
    }

    /** Libera la caché de imágenes en memoria (Coil) según el nivel de presión. */
    fun onTrimMemory(level: Int) {
        if (level >= TRIM_MEMORY_RUNNING_MODERATE_VALUE) {
            clearCoilCache()
        }
        if (level >= TRIM_MEMORY_COMPLETE_VALUE) {
            deleteTree(coilDir)
        }
    }

    private fun clearCoilCache() {
        runCatching {
            Coil.imageLoader(context).memoryCache?.clear()
        }
    }

    private fun deleteTree(dir: File): Boolean {
        if (!dir.exists()) return true
        return runCatching {
            if (dir.isDirectory) dir.deleteRecursively() else dir.delete()
        }.getOrDefault(false)
    }

    private fun deleteBox64Caches(): Boolean {
        if (!prefixesDir.isDirectory) return false
        var any = false
        prefixesDir.listFiles().orEmpty().forEach { prefix ->
            val cacheRoot = File(prefix, ".box64")
            any = deleteTree(cacheRoot) || any
        }
        return any
    }

    companion object {
        /** Presupuesto máximo para las copias de lanzamiento (1,5 GB). */
        const val DEFAULT_FETCH_BUDGET = 1_610_612_736L

        /** Niveles `ComponentCallbacks2` sin la API obsoleta de Java. */
        private const val TRIM_MEMORY_RUNNING_MODERATE_VALUE = 5
        private const val TRIM_MEMORY_COMPLETE_VALUE = 80
    }
}
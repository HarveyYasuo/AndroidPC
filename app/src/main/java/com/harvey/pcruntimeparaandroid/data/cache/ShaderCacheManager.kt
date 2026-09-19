package com.harvey.pcruntimeparaandroid.data.cache

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Caché de shaders (Fase 10 — Optimización).
 *
 * Se mantiene un directorio persistente propio (`filesDir/shader-cache`) que
 * WineManager expone como `/shader-cache` dentro de PRoot y anuncia mediante
 * `MESA_SHADER_CACHE_PATH`, de modo que Mesa (Turnip/Zink/llvmpipe) reutilice
 * shaders compilados entre sesiones y entre juegos.
 *
 * Además se habilita la caché de estado de DXVK por prefijo (`DXVK_STATE_PATH`),
 * que evita recompilar pipelines de D3D9/D3D11 en cada arranque.
 */
class ShaderCacheManager(private val context: Context) {

    val dir: File get() = File(context.filesDir, "shader-cache")

    /** Crea el directorio de caché si no existe. No es destructivo. */
    fun ensure() {
        dir.mkdirs()
    }

    suspend fun sizeBytes(): Long = withContext(Dispatchers.IO) {
        if (!dir.isDirectory) 0L
        else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Borra la caché de shaders. Devuelve bytes liberados. */
    suspend fun clear(): Long = withContext(Dispatchers.IO) {
        val freed = sizeBytes()
        runCatching { dir.deleteRecursively() }
        dir.mkdirs()
        freed
    }
}
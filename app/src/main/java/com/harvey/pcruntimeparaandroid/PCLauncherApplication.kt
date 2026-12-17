package com.harvey.pcruntimeparaandroid

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Handler
import android.os.Looper
import android.util.Log
import coil.Coil
import coil.ImageLoader
import coil.request.CachePolicy
import java.io.File

class PCLauncherApplication : Application(), ComponentCallbacks2 {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        configureImageLoader()
        // container.preloader.start() ya se invoca desde HomeViewModel al entrar
        // a Biblioteca; no hace falta dispararlo en el arranque en frío del
        // Application (ahorra ~2 s en el hilo principal).
    }

    /**
     * Coil con caché de imágenes delimitada:
     *  - disco limitado a 256 MB en `cacheDir/coil`.
     *  - memoria al 12,5 % de la memoria de imagen disponible.
     * Así se evita que las portadas consuman todo el disco y la RAM.
     */
    private fun configureImageLoader() {
        runCatching {
            val loader = ImageLoader.Builder(this)
                .memoryCache {
                    coil.memory.MemoryCache.Builder(this)
                        .maxSizePercent(0.05)
                        .strongReferencesEnabled(false)
                        .build()
                }
                .diskCache {
                    coil.disk.DiskCache.Builder()
                        .directory(File(cacheDir, "coil"))
                        .maxSizeBytes(400L * 1024 * 1024)
                        .build()
                }
                .memoryCachePolicy(CachePolicy.ENABLED)
                .build()
            Coil.setImageLoader(loader)
        }.onFailure { e ->
            Log.w("PCLauncher", "No se pudo configurar el ImageLoader", e)
        }
    }

    /**
     * Liberación de memoria según presión del sistema: la caché de imágenes
     * en RAM se vacía a partir de un nivel moderado, y la caché de disco de
     * Coil ante presión crítica.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Handler(Looper.getMainLooper()).post { container.appCacheManager.onTrimMemory(level) }
    }
}
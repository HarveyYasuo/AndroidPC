package com.harvey.pcruntimeparaandroid.data.steamlite

import android.util.Log

/**
 * JNI bridge: the exact class and method names are exported by steam-lite-core.
 * This is an instance class, so Rust receives a JNI JObject (not a JClass).
 */
internal class SteamLiteBridge {
    external fun nativeVersion(): String
    external fun nativeProcessRssKiB(): Long
    external fun nativeMaxChunkKiB(): Long
}

data class SteamLiteProbe(
    val available: Boolean,
    val message: String,
)

/**
 * Phase 0 diagnostic only: loads native ARM64 code on demand.
 * It does not connect to Steam, request passwords, or modify Wine prefixes.
 */
object SteamLiteEngine {
    private val loadResult: Result<Unit> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching { System.loadLibrary("steam_lite") }
    }

    fun probe(): SteamLiteProbe {
        val loadFailure = loadResult.exceptionOrNull()
        if (loadFailure != null) {
            Log.e("SteamLite", "Error cargando libsteam_lite.so", loadFailure)
            return SteamLiteProbe(
                available = false,
                message = "Motor Rust no disponible (" +
                    loadFailure.javaClass.simpleName +
                    "): " + (loadFailure.message ?: "sin detalles del enlazador") +
                    ". Verifica lib/arm64-v8a/libsteam_lite.so dentro del APK.",
            )
        }

        return runCatching {
            val bridge = SteamLiteBridge()
            val version = bridge.nativeVersion()
            val rssKiB = bridge.nativeProcessRssKiB()
            val chunkKiB = bridge.nativeMaxChunkKiB()
            SteamLiteProbe(
                available = true,
                message = buildString {
                    append("Motor nativo: ")
                    append(version)
                    append(". ")
                    if (rssKiB >= 0) {
                        append("RSS AndroidPC: ")
                        append(rssKiB / 1024)
                        append(" MiB (proceso completo, no solo Rust). ")
                    } else {
                        append("RSS no disponible. ")
                    }
                    append("Límite de buffer experimental: ")
                    append(chunkKiB)
                    append(" KiB. Autenticación y descarga aún no implementadas.")
                },
            )
        }.getOrElse { error ->
            SteamLiteProbe(
                available = false,
                message = "No se pudo ejecutar JNI (" +
                    error.javaClass.simpleName +
                    "). Comprueba la arquitectura y la versión del APK.",
            )
        }
    }
}

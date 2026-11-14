package com.harvey.pcruntimeparaandroid.data.steamlite

import android.util.Log
import org.json.JSONObject

/**
 * JNI bridge: the exact class and method names are exported by steam-lite-core.
 * This is an instance class, so Rust receives a JNI JObject (not a JClass).
 */
internal class SteamLiteBridge {
    external fun nativeVersion(): String
    external fun nativeProcessRssKiB(): Long
    external fun nativeMaxChunkKiB(): Long
    external fun nativeAuthStart(): Boolean
    external fun nativeAuthSnapshot(): String
    external fun nativeAuthCancel()
    external fun nativeDownloadPreflight(appId: Long, availableBytes: Long): String
}

data class SteamLiteProbe(
    val available: Boolean,
    val message: String,
)

data class SteamLiteGamePreview(
    val appId: Long,
    val name: String,
)

data class SteamLiteAuthState(
    val phase: String = "idle",
    val qrUrl: String? = null,
    val accountName: String? = null,
    val steamId: String? = null,
    val ownedCount: Int? = null,
    val games: List<SteamLiteGamePreview> = emptyList(),
    val errorCode: String? = null,
)

data class SteamLiteDownloadPlan(
    val appId: Long = 0L,
    val status: String = "blocked",
    val errorCode: String? = "NOT_READY",
    val streamBufferKiB: Int = 64,
    val reserveStorageMiB: Int = 256,
)

/**
 * Experimental native engine; no credentials or tokens are persisted.
 * It does not launch Wine or Box64.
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
                    append(" KiB. Autenticación QR experimental disponible; descargas pendientes.")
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

    // The QR URL is a short-lived login challenge. Never print/store snapshots.
    fun startQrSession(): Boolean {
        if (loadResult.isFailure) return false
        return runCatching { SteamLiteBridge().nativeAuthStart() }.getOrDefault(false)
    }

    fun authSnapshot(): SteamLiteAuthState {
        val loadFailure = loadResult.exceptionOrNull()
        if (loadFailure != null) {
            return SteamLiteAuthState(phase = "error", errorCode = "NATIVE_MISSING")
        }
        return runCatching {
            val root = JSONObject(SteamLiteBridge().nativeAuthSnapshot())
            val items = root.optJSONArray("games")
            val previews = buildList {
                if (items != null) {
                    for (i in 0 until minOf(items.length(), 40)) {
                        val item = items.optJSONObject(i) ?: continue
                        add(
                            SteamLiteGamePreview(
                                appId = item.optLong("appId", 0L),
                                name = item.optString("name", ""),
                            )
                        )
                    }
                }
            }
            SteamLiteAuthState(
                phase = root.optString("phase", "error"),
                qrUrl = root.optString("qrUrl").takeIf {
                    !root.isNull("qrUrl") && it.startsWith("https://")
                },
                accountName = root.optString("accountName").takeIf {
                    !root.isNull("accountName") && it.isNotBlank()
                },
                steamId = root.optString("steamId").takeIf {
                    !root.isNull("steamId") && it.isNotBlank()
                },
                ownedCount = if (root.isNull("ownedCount")) null
                    else root.optInt("ownedCount"),
                games = previews,
                errorCode = root.optString("errorCode").takeIf {
                    !root.isNull("errorCode") && it.isNotBlank()
                },
            )
        }.getOrElse {
            SteamLiteAuthState(phase = "error", errorCode = "JNI_SNAPSHOT")
        }
    }

    fun cancelQrSession() {
        if (loadResult.isSuccess) {
            runCatching { SteamLiteBridge().nativeAuthCancel() }
        }
    }

    /**
     * This only checks selection and internal-storage space. It does not
     * contact Steam CDN, claim a depot license or write a file.
     */
    fun downloadPreflight(appId: Long, availableBytes: Long): SteamLiteDownloadPlan {
        if (loadResult.isFailure) {
            return SteamLiteDownloadPlan(errorCode = "NATIVE_MISSING")
        }
        return runCatching {
            val raw = SteamLiteBridge().nativeDownloadPreflight(appId, availableBytes)
            val root = JSONObject(raw)
            SteamLiteDownloadPlan(
                appId = root.optLong("appId", 0L),
                status = root.optString("status", "blocked"),
                errorCode = root.optString("errorCode").takeIf {
                    !root.isNull("errorCode") && it.isNotBlank()
                },
                streamBufferKiB = root.optInt("streamBufferKib", 64),
                reserveStorageMiB = root.optInt("reserveStorageMib", 256),
            )
        }.getOrElse {
            SteamLiteDownloadPlan(errorCode = "JNI_PREFLIGHT")
        }
    }
}

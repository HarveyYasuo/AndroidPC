package com.harvey.pcruntimeparaandroid.data.steamlite

import android.content.Context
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
    external fun nativeVaultConfigure(vault: SteamLiteSessionVault): Boolean
    external fun nativeAuthResumeSaved(vault: SteamLiteSessionVault): Boolean
    external fun nativeDownloadPreflight(appId: Long, availableBytes: Long): String
    external fun nativePICSVerifierInit(context: Context): Boolean
    external fun nativeDepotDiscoveryStart(appId: Long): Boolean
    external fun nativeDepotDiscoverySnapshot(): String
    external fun nativeDepotDiscoveryCancel()
    external fun nativeCdnPilotStart(
        appId: Long,
        depotId: Long,
        privateFilesDir: String,
        availableBytes: Long,
        sizeBand: Int,
        maxFiles: Int,
    ): Boolean
    external fun nativeCdnPilotSnapshot(): String
    external fun nativeCdnPilotCancel()
    external fun nativeDepotManagerBegin(
        appId: Long,
        depotId: Long,
        privateFilesDir: String,
        availableBytes: Long,
        execute: Boolean,
    ): Boolean
    external fun nativeDepotManagerPause()
    external fun nativeInstallationBegin(
        appId: Long,
        depotIdsCsv: String,
        privateFilesDir: String,
        availableBytes: Long,
        execute: Boolean,
    ): Boolean
    external fun nativeInstallationSnapshot(): String
    external fun nativeInstallationCancel()
    external fun nativeDepotRecommendation(appId: Long, language: String): String
    external fun nativeInstallationCatalog(privateFilesDir: String): String
    external fun nativeRuntimePePreflight(
        appId: Long,
        relativeExe: String,
        privateFilesDir: String,
    ): String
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
    val sessionSaved: Boolean = false,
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

data class SteamLiteDepot(
    val depotId: Long,
    val name: String?,
    val manifestId: String,
    val installedSizeBytes: Long?,
    val downloadSizeBytes: Long?,
    val osList: List<String>,
    val architecture: String?,
    val language: String?,
    val shared: Boolean,
)

data class SteamLiteDepotSnapshot(
    val phase: String = "idle",
    val appId: Long = 0,
    val branch: String = "public",
    val depots: List<SteamLiteDepot> = emptyList(),
    val truncated: Boolean = false,
    val errorCode: String? = null,
)

/** One-depot pilot and download state; not an entire game install. */
data class SteamLiteCdnPilotState(
    val phase: String = "idle",
    val appId: Long = 0,
    val depotId: Long = 0,
    val sizeBand: Int = 0,
    val fileName: String? = null,
    val totalBytes: Long = 0,
    val verifiedBytes: Long = 0,
    val skippedVerifiedFiles: Int = 0,
    val mode: String = "pilot",
    val depotTotalFiles: Int = 0,
    val depotExistingFiles: Int = 0,
    val depotDownloadedFiles: Int = 0,
    val depotTotalBytes: Long = 0,
    val depotExistingBytes: Long = 0,
    val depotPendingBytes: Long = 0,
    val depotDownloadedBytes: Long = 0,
    val maxFiles: Int = 1,
    val plannedFiles: Int = 0,
    val completedFiles: Int = 0,
    val batchTotalBytes: Long = 0,
    val batchVerifiedBytes: Long = 0,
    val errorCode: String? = null,
)

data class SteamLitePePreflight(
    val status: String = "not_checked",
    val path: String = "",
    val machine: String = "unknown",
    val format: String = "unknown",
    val subsystem: String = "unknown",
    val importsStatus: String = "not_checked",
    val importedDlls: List<String> = emptyList(),
    val importsTruncated: Boolean = false,
    val observationOnly: Boolean = true,
)

data class SteamLiteDeviceReadiness(
    val supportedAbis: List<String>,
    val cpuCount: Int,
    val androidApi: Int,
    val kernelVisibleRamBytes: Long,
    val availableRamBytes: Long,
    val lowMemory: Boolean,
    val glEsMajor: Int,
    val glEsMinor: Int,
    val vulkanDeclaredVersion: Int?,
    val runtimeIntegration: String = "wine_box64_not_integrated",
)

data class SteamLitePeExecutable(
    val path: String,
    val machine: String,
    val format: String,
)

data class SteamLiteDepotSuggestion(
    val status: String = "idle",
    val appId: Long = 0,
    val target: String = "windows-x64",
    val language: String = "",
    val candidateDepotIds: List<Long> = emptyList(),
    val excludedDepotIds: List<Long> = emptyList(),
    val note: String = "",
)

data class SteamLiteInstalledDepot(val depotId: Long, val manifestId: String)

data class SteamLiteInstalledRecord(
    val appId: Long,
    val depots: List<SteamLiteInstalledDepot>,
    val files: Int,
    val bytes: Long,
    val executableCount: Int,
    val executables: List<SteamLitePeExecutable>,
)

data class SteamLiteInstallationCatalog(
    val status: String = "recorded_unverified",
    val records: List<SteamLiteInstalledRecord> = emptyList(),
)

data class SteamLiteInstallationState(
    val phase: String = "idle",
    val appId: Long = 0,
    val selectedDepots: Int = 0,
    val verifiedDepots: Int = 0,
    val totalFiles: Int = 0,
    val duplicateFiles: Int = 0,
    val bytesTotal: Long = 0,
    val filesCopied: Int = 0,
    val bytesCopied: Long = 0,
    val filesReused: Int = 0,
    val bytesReused: Long = 0,
    val executableCount: Int = 0,
    val executables: List<SteamLitePeExecutable> = emptyList(),
    val errorCode: String? = null,
)

/**
 * Experimental native Steam engine. Steam Guard session refresh tokens are
 * stored encrypted in the Android Keystore-backed private vault.
 * Does not request a Steam password or launch Wine/Box64.
 */
object SteamLiteEngine {
    @Volatile private var sessionVault: SteamLiteSessionVault? = null

    @Synchronized
    private fun vault(context: Context): SteamLiteSessionVault {
        return sessionVault ?: SteamLiteSessionVault(context.applicationContext).also {
            sessionVault = it
        }
    }

    /** Register a Keystore-backed vault with the Rust authentication worker. */
    fun configureVault(context: Context): Boolean {
        if (loadResult.isFailure) return false
        return runCatching {
            SteamLiteBridge().nativeVaultConfigure(vault(context))
        }.getOrDefault(false)
    }

    fun hasSavedSession(context: Context): Boolean = vault(context).hasSaved()

    /** No raw token is returned to the UI. */
    fun resumeSavedSession(context: Context): Boolean {
        if (loadResult.isFailure) return false
        val store = vault(context)
        if (!store.hasSaved()) return false
        return runCatching {
            val bridge = SteamLiteBridge()
            bridge.nativeVaultConfigure(store) && bridge.nativeAuthResumeSaved(store)
        }.getOrDefault(false)
    }

    fun logoutAndForget(context: Context): Boolean {
        cancelQrSession()
        return vault(context).clear()
    }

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
                    append(" KiB. Descarga CDN de un archivo de prueba disponible; instalación completa pendiente.")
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
                sessionSaved = root.optBoolean("sessionSaved", false),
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

    /** Read-only network lookup. No files are downloaded or modified. */
    fun startDepotDiscovery(context: Context, appId: Long): Boolean {
        if (loadResult.isFailure) {
            Log.w("SteamLitePICS", "PICS_NATIVE_UNAVAILABLE")
            return false
        }
        // Initialize Android's system certificate trust verifier before any
        // Steamroom TLS connection; never disable verification as a workaround.
        val bridge = SteamLiteBridge()
        val tlsReady = runCatching {
            bridge.nativePICSVerifierInit(context.applicationContext)
        }.getOrElse {
            Log.e("SteamLitePICS", "PICS_TLS_INIT_EXCEPTION_TYPE: " + it.javaClass.simpleName)
            false
        }
        if (!tlsReady) {
            Log.e("SteamLitePICS", "PICS_TLS_INIT_FAILED")
            return false
        }
        Log.i("SteamLitePICS", "PICS_TLS_INIT_OK")
        Log.i("SteamLitePICS", "PICS_JNI_ENTER")
        return runCatching {
            bridge.nativeDepotDiscoveryStart(appId)
        }.onSuccess {
            Log.i("SteamLitePICS", if (it) "PICS_JNI_ACCEPTED" else "PICS_JNI_REJECTED")
        }.onFailure {
            Log.e("SteamLitePICS", "PICS_JNI_EXCEPTION_TYPE: " + it.javaClass.simpleName)
        }.getOrDefault(false)
    }

    fun depotSnapshot(): SteamLiteDepotSnapshot {
        if (loadResult.isFailure) {
            return SteamLiteDepotSnapshot(phase = "error", errorCode = "NATIVE_MISSING")
        }
        return runCatching {
            val root = JSONObject(SteamLiteBridge().nativeDepotDiscoverySnapshot())
            val items = root.optJSONArray("depots")
            val depots = buildList {
                if (items != null) {
                    for (index in 0 until minOf(items.length(), 48)) {
                        val item = items.optJSONObject(index) ?: continue
                        val platforms = item.optJSONArray("osList")
                        val osList = buildList {
                            if (platforms != null) {
                                for (p in 0 until platforms.length()) {
                                    add(platforms.optString(p))
                                }
                            }
                        }
                        add(
                            SteamLiteDepot(
                                depotId = item.optLong("depotId"),
                                name = item.optString("name").takeIf {
                                    !item.isNull("name") && it.isNotBlank()
                                },
                                manifestId = item.optString("manifestId", ""),
                                installedSizeBytes = if (item.isNull("installedSizeBytes")) null
                                    else item.optLong("installedSizeBytes"),
                                downloadSizeBytes = if (item.isNull("downloadSizeBytes")) null
                                    else item.optLong("downloadSizeBytes"),
                                osList = osList,
                                architecture = item.optString("osArch").takeIf {
                                    !item.isNull("osArch") && it.isNotBlank()
                                },
                                language = item.optString("language").takeIf {
                                    !item.isNull("language") && it.isNotBlank()
                                },
                                shared = item.optBoolean("shared", false),
                            )
                        )
                    }
                }
            }
            SteamLiteDepotSnapshot(
                phase = root.optString("phase", "error"),
                appId = root.optLong("appId"),
                branch = root.optString("branch", "public"),
                depots = depots,
                truncated = root.optBoolean("truncated", false),
                errorCode = root.optString("errorCode").takeIf {
                    !root.isNull("errorCode") && it.isNotBlank()
                },
            )
        }.getOrElse {
            SteamLiteDepotSnapshot(phase = "error", errorCode = "JNI_DEPOT_SNAPSHOT")
        }
    }

    fun cancelDepotDiscovery() {
        if (loadResult.isSuccess) {
            runCatching { SteamLiteBridge().nativeDepotDiscoveryCancel() }
        }
    }

    /** Explicit bounded CDN pilot; one file or at most five sequential files. */
    fun startCdnPilot(
        context: Context,
        appId: Long,
        depotId: Long,
        sizeBand: Int,
        maxFiles: Int,
    ): Boolean {
        if (sizeBand !in 0..3 || maxFiles !in 1..5) return false
        if (loadResult.isFailure) return false
        val bridge = SteamLiteBridge()
        val tlsReady = runCatching {
            bridge.nativePICSVerifierInit(context.applicationContext)
        }.getOrDefault(false)
        if (!tlsReady) return false
        val root = context.applicationContext.filesDir
        return runCatching {
            bridge.nativeCdnPilotStart(
                appId = appId,
                depotId = depotId,
                privateFilesDir = root.absolutePath,
                availableBytes = root.usableSpace,
                sizeBand = sizeBand,
                maxFiles = maxFiles,
            )
        }.getOrDefault(false)
    }

    fun cdnPilotSnapshot(): SteamLiteCdnPilotState {
        if (loadResult.isFailure) {
            return SteamLiteCdnPilotState(phase = "error", errorCode = "NATIVE_MISSING")
        }
        return runCatching {
            val root = JSONObject(SteamLiteBridge().nativeCdnPilotSnapshot())
            SteamLiteCdnPilotState(
                phase = root.optString("phase", "error"),
                appId = root.optLong("appId", 0),
                depotId = root.optLong("depotId", 0),
                sizeBand = root.optInt("sizeBand", 0),
                fileName = root.optString("fileName").takeIf {
                    !root.isNull("fileName") && it.isNotBlank()
                },
                totalBytes = root.optLong("totalBytes", 0),
                verifiedBytes = root.optLong("verifiedBytes", 0),
                skippedVerifiedFiles = root.optInt("skippedVerifiedFiles", 0),
                mode = root.optString("mode", "pilot"),
                depotTotalFiles = root.optInt("depotTotalFiles", 0),
                depotExistingFiles = root.optInt("depotExistingFiles", 0),
                depotDownloadedFiles = root.optInt("depotDownloadedFiles", 0),
                depotTotalBytes = root.optLong("depotTotalBytes", 0),
                depotExistingBytes = root.optLong("depotExistingBytes", 0),
                depotPendingBytes = root.optLong("depotPendingBytes", 0),
                depotDownloadedBytes = root.optLong("depotDownloadedBytes", 0),
                maxFiles = root.optInt("maxFiles", 1),
                plannedFiles = root.optInt("plannedFiles", 0),
                completedFiles = root.optInt("completedFiles", 0),
                batchTotalBytes = root.optLong("batchTotalBytes", 0),
                batchVerifiedBytes = root.optLong("batchVerifiedBytes", 0),
                errorCode = root.optString("errorCode").takeIf {
                    !root.isNull("errorCode") && it.isNotBlank()
                },
            )
        }.getOrElse {
            SteamLiteCdnPilotState(phase = "error", errorCode = "JNI_CDN_SNAPSHOT")
        }
    }

    fun cancelCdnPilot() {
        if (loadResult.isSuccess) {
            runCatching { SteamLiteBridge().nativeCdnPilotCancel() }
        }
    }

    /** Read-only plan must succeed before an explicitly authorized full download. */
    fun depotManagerBegin(context: Context, appId: Long, depotId: Long, execute: Boolean): Boolean {
        if (loadResult.isFailure) return false
        val bridge = SteamLiteBridge()
        val tlsReady = runCatching {
            bridge.nativePICSVerifierInit(context.applicationContext)
        }.getOrDefault(false)
        if (!tlsReady) return false
        val root = context.applicationContext.filesDir
        return runCatching {
            bridge.nativeDepotManagerBegin(
                appId = appId,
                depotId = depotId,
                privateFilesDir = root.absolutePath,
                availableBytes = root.usableSpace,
                execute = execute,
            )
        }.getOrDefault(false)
    }

    /** Pause at file granularity: verified published files remain intact. */
    fun pauseDepotManager() {
        if (loadResult.isSuccess) {
            runCatching { SteamLiteBridge().nativeDepotManagerPause() }
        }
    }

    /** Explicit selection of at most 12 PICS depots: no automatic dependency guesses. */
    fun installationBegin(
        context: Context,
        appId: Long,
        depotIds: List<Long>,
        execute: Boolean,
    ): Boolean {
        if (loadResult.isFailure || appId !in 1..0xFFFF_FFFFL) return false
        if (depotIds.isEmpty() || depotIds.size > 12 || depotIds.distinct().size != depotIds.size ||
            depotIds.any { it !in 1..0xFFFF_FFFFL }) return false
        val root = context.applicationContext.filesDir
        return runCatching {
            SteamLiteBridge().nativeInstallationBegin(
                appId = appId,
                depotIdsCsv = depotIds.sorted().joinToString(","),
                privateFilesDir = root.absolutePath,
                availableBytes = root.usableSpace,
                execute = execute,
            )
        }.getOrDefault(false)
    }

    fun installationSnapshot(): SteamLiteInstallationState {
        if (loadResult.isFailure) {
            return SteamLiteInstallationState(phase = "error", errorCode = "NATIVE_MISSING")
        }
        return runCatching {
            val data = JSONObject(SteamLiteBridge().nativeInstallationSnapshot())
            SteamLiteInstallationState(
                phase = data.optString("phase", "error"),
                appId = data.optLong("appId", 0),
                selectedDepots = data.optInt("selectedDepots", 0),
                verifiedDepots = data.optInt("verifiedDepots", 0),
                totalFiles = data.optInt("totalFiles", 0),
                duplicateFiles = data.optInt("duplicateFiles", 0),
                bytesTotal = data.optLong("bytesTotal", 0),
                filesCopied = data.optInt("filesCopied", 0),
                bytesCopied = data.optLong("bytesCopied", 0),
                filesReused = data.optInt("filesReused", 0),
                bytesReused = data.optLong("bytesReused", 0),
                executableCount = data.optInt("executableCount", 0),
                executables = parsePeExecutables(data),
                errorCode = data.optString("errorCode").takeIf {
                    !data.isNull("errorCode") && it.isNotBlank()
                },
            )
        }.getOrElse {
            SteamLiteInstallationState(phase = "error", errorCode = "JNI_INSTALL_SNAPSHOT")
        }
    }

    fun installationCancel() {
        if (loadResult.isSuccess) {
            runCatching { SteamLiteBridge().nativeInstallationCancel() }
        }
    }

    /** PE header/import inspection only; requires currently verified native installation. */
    fun runtimePePreflight(
        context: Context,
        appId: Long,
        path: String,
    ): SteamLitePePreflight {
        if (loadResult.isFailure || appId !in 1..0xFFFF_FFFFL ||
            !path.endsWith(".exe", ignoreCase = true)) {
            return SteamLitePePreflight(status = "invalid_request")
        }
        return runCatching {
            val report = JSONObject(
                SteamLiteBridge().nativeRuntimePePreflight(
                    appId = appId,
                    relativeExe = path,
                    privateFilesDir = context.applicationContext.filesDir.absolutePath,
                )
            )
            val imports = report.optJSONArray("importedDlls")
            SteamLitePePreflight(
                status = report.optString("status", "error"),
                path = report.optString("path", "").take(160),
                machine = report.optString("machine", "unknown"),
                format = report.optString("format", "unknown"),
                subsystem = report.optString("subsystem", "unknown"),
                importsStatus = report.optString("importsStatus", "not_checked"),
                importedDlls = (0 until (imports?.length() ?: 0)).mapNotNull { index ->
                    imports?.optString(index)?.take(128)
                },
                importsTruncated = report.optBoolean("importsTruncated", false),
                observationOnly = report.optBoolean("observationOnly", true),
            )
        }.getOrElse { SteamLitePePreflight(status = "jni_error") }
    }

    /** Android API readings are snapshots, not proof of Wine/Box64 compatibility. */
    fun deviceReadiness(context: Context): SteamLiteDeviceReadiness {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager
        val memory = android.app.ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(memory)
        val gl = manager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        val vulkan = context.packageManager.systemAvailableFeatures
            .firstOrNull { feature ->
                feature.name ==
                    android.content.pm.PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
            }?.version
        return SteamLiteDeviceReadiness(
            supportedAbis = android.os.Build.SUPPORTED_ABIS.toList(),
            cpuCount = Runtime.getRuntime().availableProcessors(),
            androidApi = android.os.Build.VERSION.SDK_INT,
            kernelVisibleRamBytes = memory.totalMem,
            availableRamBytes = memory.availMem,
            lowMemory = memory.lowMemory,
            glEsMajor = (gl ushr 16) and 0xFFFF,
            glEsMinor = gl and 0xFFFF,
            vulkanDeclaredVersion = vulkan,
        )
    }

    private fun parsePeExecutables(object_: JSONObject): List<SteamLitePeExecutable> {
        val array = object_.optJSONArray("executables") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            SteamLitePeExecutable(
                path = item.optString("path", "").take(160),
                machine = item.optString("machine", "unknown"),
                format = item.optString("format", "unknown"),
            )
        }
    }

    /** Metadata recommendation only; never selects depots or starts transfers. */
    fun depotRecommendation(appId: Long, language: String): SteamLiteDepotSuggestion {
        if (loadResult.isFailure || language !in setOf("es", "en") ||
            appId !in 1..0xFFFF_FFFFL) {
            return SteamLiteDepotSuggestion(status = "invalid_request")
        }
        return runCatching {
            val json = JSONObject(SteamLiteBridge().nativeDepotRecommendation(appId, language))
            val ids = json.optJSONArray("candidateDepotIds")
            val excluded = json.optJSONArray("excludedDepotIds")
            SteamLiteDepotSuggestion(
                status = json.optString("status", "error"),
                appId = json.optLong("appId", 0),
                target = json.optString("target", "windows-x64"),
                language = json.optString("language", ""),
                candidateDepotIds = (0 until (ids?.length() ?: 0)).map { ids!!.optLong(it) },
                excludedDepotIds = (0 until (excluded?.length() ?: 0)).map {
                    excluded!!.optLong(it)
                },
                note = json.optString("note", ""),
            )
        }.getOrElse { SteamLiteDepotSuggestion(status = "jni_error") }
    }

    /** Offline historical records, not an integrity check or execution permission. */
    fun installationCatalog(context: Context): SteamLiteInstallationCatalog {
        if (loadResult.isFailure) return SteamLiteInstallationCatalog(status = "native_missing")
        return runCatching {
            val json = JSONObject(
                SteamLiteBridge().nativeInstallationCatalog(
                    context.applicationContext.filesDir.absolutePath
                )
            )
            val array = json.optJSONArray("records")
            val rows = (0 until (array?.length() ?: 0)).mapNotNull { index ->
                val data = array?.optJSONObject(index) ?: return@mapNotNull null
                val depots = data.optJSONArray("depots")
                SteamLiteInstalledRecord(
                    appId = data.optLong("appId"),
                    depots = (0 until (depots?.length() ?: 0)).map { idx ->
                        val item = depots?.optJSONObject(idx)
                        SteamLiteInstalledDepot(item?.optLong("depotId") ?: 0, item?.optString("manifestId").orEmpty())
                    },
                    files = data.optInt("files", 0),
                    bytes = data.optLong("bytes", 0),
                    executableCount = data.optInt("executableCount", 0),
                    executables = parsePeExecutables(data),
                )
            }
            SteamLiteInstallationCatalog(
                status = json.optString("status", "error"),
                records = rows,
            )
        }.getOrElse { SteamLiteInstallationCatalog(status = "jni_error") }
    }
}

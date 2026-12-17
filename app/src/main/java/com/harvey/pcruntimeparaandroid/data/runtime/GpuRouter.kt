package com.harvey.pcruntimeparaandroid.data.runtime

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File

/** Familia de GPU detectada en el dispositivo Android. */
enum class GpuFamily(val label: String) {
    ADRENO("Adreno"),
    MALI("Mali"),
    XCLIPSE("Xclipse"),
    POWERVR("PowerVR"),
    UNKNOWN("desconocida"),
}

/**
 * Resultado del enrutamiento de Vulkan para una sesión.
 *
 * - [icdGuestPath] es la ruta dentro del rootfs/PRoot (`/usr/share/vulkan/...`).
 * - [icdHostPath] es la ruta real del host (necesaria para el camino FAST).
 * - [hardwareIcd] indica que el ICD elegido no es el fallback software (llvmpipe).
 * - [allowDisableGlx] indica que Xvfb puede lanzarse con `-extension GLX`
 *   (renderer Vulkan/DXVK/VKD3D puro, incluso con llvmpipe).
 * - [manualOverride] indica que mandó `box64EnvJson` sobre el enrutamiento auto.
 * - [crashGuardFallback] indica que el hardware se degradó a llvmpipe tras un
 *   fallo previo registrado para `(gameId, icdPath)`.
 * - [hardwareDeviceName] es el nombre real reportado por el sondeo (p. ej.
 *   `Mali-G72 MC3`); se usa para `DXVK_FILTER_DEVICE_NAME`.
 * - [guestDependencyDir] es el `deps/` del bundle PanVK que debe entran en el
 *   `LD_LIBRARY_PATH` del invitado solo para Wine/juego.
 */
data class GpuRoute(
    val family: GpuFamily,
    val detail: String,
    val icdGuestPath: String?,
    val icdHostPath: String?,
    val hardwareIcd: Boolean,
    val allowDisableGlx: Boolean,
    val manualOverride: Boolean,
    val crashGuardFallback: Boolean,
    val hardwareDeviceName: String? = null,
    val guestDependencyDir: String? = null,
) {
    val icdName: String
        get() = icdGuestPath?.substringAfterLast('/') ?: "ninguno"

    /** Línea corta para el log de lanzamiento. */
    fun summary(): String {
        val mode = when {
            manualOverride -> "override manual"
            crashGuardFallback -> "fallback crash-guard"
            hardwareIcd -> "hardware"
            else -> "software"
        }
        return "[GPU] ${family.label} ($detail) -> ICD $icdName ($mode)"
    }
}

/**
 * Enruta Vulkan a un único ICD existente dentro del rootfs según la GPU Android.
 *
 * La detección de familia se hace una sola vez y se cachea en
 * SharedPreferences, invalidándola si cambia [Build.FINGERPRINT] o la versión
 * del rootfs. Reglas:
 * - Adreno: Turnip/Freedreno si el JSON (y su librería) existe; si no, lvp.
 * - Mali: si WineManager validó el bundle PanVK-kbase (SHA/ELF + sondeo PRoot
 *   con `Mali-G72` y `driverName=panvk`), ese manifiesto tiene prioridad;
 *   si no, o si el crash-guard lo degradó, fallback seguro a lvp. Nunca
 *   panfrost sobre el kernel stock `mali_kbase` (`/dev/mali0`).
 * - Xclipse / PowerVR / desconocida: lvp salvo ICD explícito compatible.
 */
class GpuRouter(
    context: Context,
    private val rootfsDir: File,
    private val rootfsMarkerFile: File? = null,
) {
    private data class Detection(val family: GpuFamily, val detail: String)
    private data class MaliPanvk(
        val hostManifest: File,
        val guestManifest: String,
        val deviceName: String,
        val guestDependencyDir: String?,
    )

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    @Volatile
    private var validatedMaliPanvk: MaliPanvk? = null

    /** Registra el PanVK ya validado en PRoot para la rama MALI. */
    internal fun setValidatedPanvk(
        hostManifest: File,
        guestManifest: String,
        deviceName: String,
        guestDependencyDir: String?,
    ) {
        validatedMaliPanvk = MaliPanvk(hostManifest, guestManifest, deviceName, guestDependencyDir)
    }

    internal fun clearValidatedPanvk() {
        validatedMaliPanvk = null
        synchronized(lock) {
            prefs.edit()
                .remove(KEY_PANVK_FINGERPRINT)
                .remove(KEY_PANVK_KERNEL_RELEASE)
                .remove(KEY_PANVK_KERNEL_VERSION)
                .remove(KEY_PANVK_ROOTFS_VERSION)
                .remove(KEY_PANVK_BUNDLE_ID)
                .remove(KEY_PANVK_ASSET_SHA256)
                .remove(KEY_PANVK_DEVICE_NAME)
                .apply()
        }
    }

    /** Devuelve el deviceName cacheado solo si TODAS las claves coinciden. */
    internal fun cachedPanvkDeviceName(
        fingerprint: String,
        kernelRelease: String,
        kernelVersion: String,
        rootfsVersion: String,
        bundleId: String,
        assetSha256: String,
    ): String? = synchronized(lock) {
        if (prefs.getString(KEY_PANVK_FINGERPRINT, null) != fingerprint ||
            prefs.getString(KEY_PANVK_KERNEL_RELEASE, null) != kernelRelease ||
            prefs.getString(KEY_PANVK_KERNEL_VERSION, null) != kernelVersion ||
            prefs.getString(KEY_PANVK_ROOTFS_VERSION, null) != rootfsVersion ||
            prefs.getString(KEY_PANVK_BUNDLE_ID, null) != bundleId ||
            prefs.getString(KEY_PANVK_ASSET_SHA256, null) != assetSha256
        ) return@synchronized null
        prefs.getString(KEY_PANVK_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }
    }

    internal fun savePanvkProbe(
        fingerprint: String,
        kernelRelease: String,
        kernelVersion: String,
        rootfsVersion: String,
        bundleId: String,
        assetSha256: String,
        deviceName: String,
    ) {
        synchronized(lock) {
            prefs.edit()
                .putString(KEY_PANVK_FINGERPRINT, fingerprint)
                .putString(KEY_PANVK_KERNEL_RELEASE, kernelRelease)
                .putString(KEY_PANVK_KERNEL_VERSION, kernelVersion)
                .putString(KEY_PANVK_ROOTFS_VERSION, rootfsVersion)
                .putString(KEY_PANVK_BUNDLE_ID, bundleId)
                .putString(KEY_PANVK_ASSET_SHA256, assetSha256)
                .putString(KEY_PANVK_DEVICE_NAME, deviceName)
                .apply()
        }
    }

    /**
     * Aplica el ICD elegido a [env]. Si [manualVars] (normalmente
     * `box64EnvJson`) define `VK_ICD_FILENAMES` o `VK_DRIVER_FILES`, el valor
     * manual tiene prioridad y se respeta; si solo define una, se replica en la
     * otra para que el loader no reciba una variable automática que la pise.
     */
    fun applyToEnv(
        env: MutableMap<String, String>,
        gameId: String? = null,
        manualVars: Map<String, String> = emptyMap(),
        hostPaths: Boolean = false,
        renderer: String? = null,
    ): GpuRoute {
        val route = resolve(gameId, manualVars, renderer)
        if (route.manualOverride) {
            val manualIcd = manualVars[VK_ICD_FILENAMES]?.trim()?.takeIf { it.isNotEmpty() }
            val manualDriver = manualVars[VK_DRIVER_FILES]?.trim()?.takeIf { it.isNotEmpty() }
            val chosen = manualIcd ?: manualDriver
            if (chosen != null) {
                env[VK_ICD_FILENAMES] = manualIcd ?: chosen
                env[VK_DRIVER_FILES] = manualDriver ?: chosen
            }
            return route
        }
        val icd = if (hostPaths) route.icdHostPath else route.icdGuestPath
        if (!icd.isNullOrBlank()) {
            env[VK_ICD_FILENAMES] = icd
            env[VK_DRIVER_FILES] = icd
        }
        route.hardwareDeviceName?.let { name ->
            if (manualVars[DXVK_FILTER_DEVICE_NAME] == null) {
                env[DXVK_FILTER_DEVICE_NAME] = name
            }
            if (manualVars[VK_LOADER_LAYERS_DISABLE] == null) {
                env[VK_LOADER_LAYERS_DISABLE] = "*"
            }
        }
        return route
    }

    /** Resuelve la ruta de Vulkan para [gameId] (sin tocar el entorno). */
    fun resolve(
        gameId: String? = null,
        manualVars: Map<String, String> = emptyMap(),
        renderer: String? = null,
    ): GpuRoute {
        val manualIcd = manualVars[VK_ICD_FILENAMES]?.trim()?.takeIf { it.isNotEmpty() }
        val manualDriver = manualVars[VK_DRIVER_FILES]?.trim()?.takeIf { it.isNotEmpty() }
        val detected = detectCached()
        // GLX en Xvfb depende del renderer del perfil, no de si el ICD es
        // hardware o llvmpipe: Vulkan/DXVK/VKD3D puros no necesitan GLX.
        val allowDisableGlx = allowsDisableGlx(renderer)
        if (manualIcd != null || manualDriver != null) {
            val chosen = manualIcd ?: manualDriver
            return GpuRoute(
                family = detected.family,
                detail = detected.detail,
                icdGuestPath = chosen,
                icdHostPath = chosen?.let { hostPathForGuest(it) },
                hardwareIcd = false,
                allowDisableGlx = allowDisableGlx,
                manualOverride = true,
                crashGuardFallback = false,
            )
        }

        var crashFallback = false
        if (detected.family == GpuFamily.MALI) {
            val panvk = validatedMaliPanvk
            if (panvk != null && panvk.hostManifest.isFile) {
                val key = guardKey(gameId, panvk.guestManifest)
                if (key == null || !isFailureRecorded(key)) {
                    return GpuRoute(
                        family = detected.family,
                        detail = detected.detail,
                        icdGuestPath = panvk.guestManifest,
                        icdHostPath = panvk.hostManifest.absolutePath,
                        hardwareIcd = true,
                        allowDisableGlx = allowDisableGlx,
                        manualOverride = false,
                        crashGuardFallback = false,
                        hardwareDeviceName = panvk.deviceName,
                        guestDependencyDir = panvk.guestDependencyDir,
                    )
                }
                crashFallback = true
            }
        }
        var selected = selectIcd(detected.family)
        if (!crashFallback && selected != null && isHardwareIcd(selected)) {
            val key = guardKey(gameId, guestPathOf(selected))
            if (key != null && isFailureRecorded(key)) {
                selected = selectLvp()
                crashFallback = true
            }
        }
        val guest = selected?.let { guestPathOf(it) }
        val host = selected?.absolutePath
        val hardware = selected != null && !crashFallback && isHardwareIcd(selected)
        return GpuRoute(
            family = detected.family,
            detail = detected.detail,
            icdGuestPath = guest,
            icdHostPath = host,
            hardwareIcd = hardware,
            allowDisableGlx = allowDisableGlx,
            manualOverride = false,
            crashGuardFallback = crashFallback,
        )
    }

    private fun allowsDisableGlx(renderer: String?): Boolean {
        val r = renderer?.trim()?.uppercase()
        return r == "VULKAN" || r == "DXVK" || r == "VKD3D"
    }

    /**
     * Registra un fallo de arranque con el ICD hardware para que el siguiente
     * lanzamiento del mismo `(gameId, icdPath)` caiga a llvmpipe.
     */
    fun recordFailure(gameId: String?, icdPath: String?) {
        val key = guardKey(gameId, icdPath) ?: return
        synchronized(lock) {
            val failed = prefs.getStringSet(KEY_FAILURES, emptySet()).orEmpty().toMutableSet()
            if (failed.add(key)) {
                prefs.edit().putStringSet(KEY_FAILURES, failed).apply()
            }
        }
    }

    // ------------------------------------------------------------------
    //  Detección + caché (Build.FINGERPRINT + versión del rootfs)
    // ------------------------------------------------------------------

    private fun detectCached(): Detection {
        val fingerprint = Build.FINGERPRINT ?: ""
        val rootfsVersion = rootfsVersion()
        synchronized(lock) {
            val cachedName = prefs.getString(KEY_FAMILY, null)
            if (prefs.getString(KEY_FINGERPRINT, null) == fingerprint &&
                prefs.getString(KEY_ROOTFS_VERSION, null) == rootfsVersion &&
                cachedName != null
            ) {
                val cachedFamily = runCatching { GpuFamily.valueOf(cachedName) }.getOrNull()
                if (cachedFamily != null) {
                    return Detection(cachedFamily, prefs.getString(KEY_DETAIL, null).orEmpty())
                }
            }
            val detected = detectFamily()
            prefs.edit()
                .putString(KEY_FINGERPRINT, fingerprint)
                .putString(KEY_ROOTFS_VERSION, rootfsVersion)
                .putString(KEY_FAMILY, detected.family.name)
                .putString(KEY_DETAIL, detected.detail)
                .apply()
            return detected
        }
    }

    private fun rootfsVersion(): String {
        val marker = runCatching {
            rootfsMarkerFile?.takeIf { it.isFile }?.readText()?.trim()
        }.getOrNull()
        if (!marker.isNullOrEmpty()) return marker
        // Sin marcador, usar una huella estable del rootfs para no cachear en
        // vacío tras una reinstalación.
        return runCatching {
            val versionId = File(rootfsDir, "etc/os-release").takeIf { it.isFile }
                ?.readLines()
                ?.firstOrNull { it.startsWith("VERSION_ID=") }
                ?.substringAfter('=')
                ?.trim('"', '\'')
            versionId?.takeIf { it.isNotEmpty() } ?: rootfsDir.lastModified().toString()
        }.getOrDefault("unknown")
    }

    private fun detectFamily(): Detection {
        val props = buildList {
            add(Build.HARDWARE)
            add(Build.BOARD)
            if (Build.VERSION.SDK_INT >= 31) add(runCatching { Build.SOC_MODEL }.getOrDefault(""))
            add(Build.MANUFACTURER)
            add(Build.MODEL)
            add(Build.DEVICE)
        }.joinToString(" ").lowercase()
        val hasKgsl = File("/dev/kgsl-3d0").exists()
        val hasMali = File("/dev/mali0").exists()

        val family = when {
            // Xclipse (RDNA en Exynos 2200/2400) debe comprobarse antes que
            // "exynos", que si no caería en la rama Mali.
            listOf("xclipse", "exynos2200", "exynos2400", "s5e9925", "s5e9945")
                .any { it in props } -> GpuFamily.XCLIPSE
            listOf("adreno", "kgsl", "qcom", "msm", "sdm")
                .any { it in props } || hasKgsl -> GpuFamily.ADRENO
            listOf("mali", "exynos", "universal", "mediatek", "dimensity", "helio", "mt6", "mt8")
                .any { it in props } || hasMali -> GpuFamily.MALI
            listOf("powervr", "imagination", "omap")
                .any { it in props } -> GpuFamily.POWERVR
            else -> GpuFamily.UNKNOWN
        }
        val base = listOf(Build.HARDWARE, Build.BOARD, Build.DEVICE)
            .firstOrNull { !it.isNullOrBlank() }
            ?.lowercase()
            ?: "android"
        val detail = when {
            hasKgsl -> "$base,/dev/kgsl-3d0"
            hasMali -> "$base,/dev/mali0"
            else -> base
        }
        return Detection(family, detail)
    }

    // ------------------------------------------------------------------
    //  Selección de ICD
    // ------------------------------------------------------------------

    private fun selectIcd(family: GpuFamily): File? = when (family) {
        GpuFamily.ADRENO -> selectAdrenoIcd()
        // Mali stock usa mali_kbase (/dev/mali0): panfrost_icd.json NO es
        // compatible. Se mantiene lvp como fallback seguro hasta disponer de un
        // wrapper Bionic para Mali.
        GpuFamily.MALI -> selectLvp()
        GpuFamily.XCLIPSE ->
            findIcd(exactNames = listOf("xclipse_icd.json"), nameTokens = listOf("xclipse"))
                ?: selectLvp()
        GpuFamily.POWERVR ->
            findIcd(
                exactNames = listOf("powervr_icd.json", "imagination_icd.json"),
                nameTokens = listOf("powervr", "imagination"),
            ) ?: selectLvp()
        GpuFamily.UNKNOWN -> selectLvp()
    }

    private fun selectAdrenoIcd(): File? {
        // Un turnip_icd.json dedicado se acepta tal cual si existe.
        findIcd(exactNames = listOf("turnip_icd.json"), nameTokens = listOf("turnip"))
            ?.let { return it }
        val freedreno = findIcd(
            exactNames = listOf("freedreno_icd.json"),
            nameTokens = listOf("freedreno"),
        ) ?: return selectLvp()
        // Mesa freedreno genérico habla DRM/MSM (DRM_MSM_GEM_SUBMIT), no kgsl
        // stock. Solo se elige si hay un renderD DRM compatible o si la
        // librería declara soporte kgsl; si no, fallback seguro a llvmpipe.
        val compatible = hasDriRenderNode() || libraryContainsToken(freedreno, "kgsl")
        return if (compatible) freedreno else selectLvp()
    }

    private fun hasDriRenderNode(): Boolean {
        val dir = File("/dev/dri")
        return dir.listFiles()?.any { it.name.startsWith("renderD") } == true
    }

    private fun selectLvp(): File? =
        findIcd(exactNames = listOf(LVP_ICD), nameTokens = listOf("lvp"))

    private fun findIcd(exactNames: List<String>, nameTokens: List<String> = emptyList()): File? {
        for (relDir in ICD_DIRS) {
            val dir = File(rootfsDir, relDir)
            if (!dir.isDirectory) continue
            val jsons = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()
            for (name in exactNames) {
                jsons.firstOrNull { it.name.equals(name, ignoreCase = true) && isIcdUsable(it) }
                    ?.let { return it }
            }
            for (token in nameTokens) {
                jsons.firstOrNull { it.name.contains(token, ignoreCase = true) && isIcdUsable(it) }
                    ?.let { return it }
            }
        }
        return null
    }

    /** Fichero de librería que declara un JSON ICD dentro del rootfs. */
    private fun icdLibraryFile(json: File): File? {
        if (!json.isFile) return null
        return runCatching {
            val obj = JSONObject(json.readText())
            val lib = obj.optJSONObject("ICD")?.optString("library_path")?.takeIf { it.isNotBlank() }
                ?: obj.optString("library_path").takeIf { it.isNotBlank() }
                ?: return@runCatching null
            if (lib.startsWith("/")) {
                File(rootfsDir, lib.removePrefix("/"))
            } else {
                val rel = lib.removePrefix("./")
                LIB_DIRS.asSequence()
                    .map { File(rootfsDir, "$it/$rel") }
                    .firstOrNull { it.isFile }
                    ?: File(json.parentFile, rel)
            }
        }.getOrNull()
    }

    /** El JSON existe y la librería Vulkan que declara está dentro del rootfs. */
    private fun isIcdUsable(json: File): Boolean =
        icdLibraryFile(json)?.isFile == true

    /** Búsqueda binaria simple (sensible a mayúsculas solo por ASCII) en la lib. */
    private fun libraryContainsToken(json: File, token: String): Boolean = runCatching {
        val file = icdLibraryFile(json) ?: return false
        val needle = token.lowercase()
        if (needle.isEmpty()) return false
        val buf = ByteArray(64 * 1024)
        var carry = ByteArray(0)
        file.inputStream().buffered().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                val data = carry + buf.copyOf(read)
                if (String(data, Charsets.ISO_8859_1).lowercase().contains(needle)) return true
                val keep = minOf(data.size, needle.length - 1)
                carry = if (keep > 0) data.copyOfRange(data.size - keep, data.size) else ByteArray(0)
            }
        }
        false
    }.getOrDefault(false)

    private fun isHardwareIcd(file: File): Boolean {
        val name = file.name.lowercase()
        return !name.contains("lvp") && !name.contains("swiftshader") && !name.contains("lavapipe")
    }

    private fun guestPathOf(file: File): String {
        val root = rootfsDir.absolutePath.trimEnd('/')
        val path = file.absolutePath
        return if (path.startsWith("$root/")) "/" + path.removePrefix("$root/") else path
    }

    private fun hostPathForGuest(path: String): String? {
        val clean = path.trim()
        if (clean.isEmpty()) return null
        if (File(clean).isFile) return clean
        if (clean.startsWith("/")) {
            val host = File(rootfsDir, clean.removePrefix("/"))
            if (host.isFile) return host.absolutePath
        }
        return null
    }

    // ------------------------------------------------------------------
    //  Crash-guard simple por (gameId, icdPath)
    // ------------------------------------------------------------------

    private fun guardKey(gameId: String?, icdPath: String?): String? {
        val id = gameId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = icdPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return "$id|$path"
    }

    private fun isFailureRecorded(key: String): Boolean = synchronized(lock) {
        prefs.getStringSet(KEY_FAILURES, emptySet()).orEmpty().contains(key)
    }

    companion object {
        const val VK_ICD_FILENAMES = "VK_ICD_FILENAMES"
        const val VK_DRIVER_FILES = "VK_DRIVER_FILES"
        const val DXVK_FILTER_DEVICE_NAME = "DXVK_FILTER_DEVICE_NAME"
        const val VK_LOADER_LAYERS_DISABLE = "VK_LOADER_LAYERS_DISABLE"

        private const val PREFS = "gpu_router"
        private const val KEY_FINGERPRINT = "fingerprint"
        private const val KEY_ROOTFS_VERSION = "rootfs_version"
        private const val KEY_FAMILY = "family"
        private const val KEY_DETAIL = "detail"
        private const val KEY_FAILURES = "icd_failures"
        private const val KEY_PANVK_FINGERPRINT = "panvk_fingerprint"
        private const val KEY_PANVK_KERNEL_RELEASE = "panvk_kernel_release"
        private const val KEY_PANVK_KERNEL_VERSION = "panvk_kernel_version"
        private const val KEY_PANVK_ROOTFS_VERSION = "panvk_rootfs_version"
        private const val KEY_PANVK_BUNDLE_ID = "panvk_bundle_id"
        private const val KEY_PANVK_ASSET_SHA256 = "panvk_asset_sha256"
        private const val KEY_PANVK_DEVICE_NAME = "panvk_device_name"
        private const val LVP_ICD = "lvp_icd.json"

        private val ICD_DIRS = listOf(
            "usr/share/vulkan/icd.d",
            "etc/vulkan/icd.d",
            "usr/local/share/vulkan/icd.d",
        )
        private val LIB_DIRS = listOf(
            "usr/lib/aarch64-linux-gnu",
            "usr/lib",
            "lib/aarch64-linux-gnu",
            "lib",
            "usr/local/lib",
        )
    }
}

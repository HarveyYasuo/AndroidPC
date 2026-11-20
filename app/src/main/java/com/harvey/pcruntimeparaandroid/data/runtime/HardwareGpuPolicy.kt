package com.harvey.pcruntimeparaandroid.data.runtime

/** No CPU renderer is permitted in public game launch paths. */
internal enum class HardwareGraphicsApi { VULKAN, OPENGL }

internal enum class FirebaseQaRoute(val mode: String, val reason: String) {
    KNOWN_MODEL("known_model", "approved_model"),
    TURNIP_730_REFERENCE("matching_reference", "turnip_730_api34"),
    PANVK_G57_CANDIDATE("candidate_probe", "panvk_g57_api34"),
    ABI_UNSUPPORTED("discovery", "abi_unsupported"),
    VULKAN_UNCONFIRMED("discovery", "android_vulkan_unconfirmed"),
    PROFILE_UNKNOWN("discovery", "no_matching_reference"),
    ASSETS_MISSING("discovery", "reference_assets_missing");

    val runsDxvk: Boolean get() = this == KNOWN_MODEL || this == TURNIP_730_REFERENCE || this == PANVK_G57_CANDIDATE
}

internal data class VerifiedHardwareGpu(
    val api: HardwareGraphicsApi,
    val deviceName: String,
    /** The exact hardware ICD proved by the same probe, if manually selected. */
    val icdPath: String? = null,
    val vulkanVendorId: UInt? = null,
    val vulkanDeviceId: UInt? = null,
    val vulkanDriverId: String? = null,
)

/**
 * Fail-closed interpretation of the renderer selected inside the guest.
 *
 * Android's FEATURE_VULKAN_HARDWARE_VERSION indicates an OS capability, not
 * that Wine/Box64/DXVK sees that GPU. Only a successful guest-side probe is
 * eligible. Vulkaninfo must enumerate a real GPU; glxinfo must explicitly
 * report accelerated OpenGL. Unknown/missing output is NOT success.
 */
internal object HardwareGpuPolicy {
    private val software = Regex(
        """llvmpipe|lavapipe|softpipe|swrast|softwar[e]|swiftshader|virgl.*soft|mesa.*cpu|\bwarp\b|\blvp\b|\bllvmpipe\b""",
        RegexOption.IGNORE_CASE,
    )
    private val hardwareVulkanType = setOf(
        "PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU",
        "PHYSICAL_DEVICE_TYPE_DISCRETE_GPU",
        "INTEGRATED_GPU", "DISCRETE_GPU",
    )
    private val gpuHeading = Regex("""(?m)^\s*GPU\d+:\s*$""")
    private val attr = Regex("""(?m)^\s*([A-Za-z][A-Za-z0-9_]*)\s*=\s*(.+?)\s*$""")
    private val renderer = Regex("""(?im)^\s*OpenGL renderer string:\s*(.+?)\s*$""")
    private val acceleration = Regex("""(?im)^\s*Accelerated:\s*(yes|no)\s*$""")
    private val adrenoChip = Regex("""\bAdreno\b[^\d]*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val onePlus10tModels = setOf("OP5552L1", "CPH2413", "CPH2415", "CPH2417")

    fun qaAdrenoChip(apiLevel: Int, manufacturer: String, device: String, model: String, interactiveAdb: Boolean): Int? {
        if (apiLevel != 34) return null
        return when {
            interactiveAdb && manufacturer.equals("samsung", ignoreCase = true) &&
                (device.equals("dm2q", ignoreCase = true) || model.startsWith("SM-S916", ignoreCase = true)) -> 740
            manufacturer.equals("oneplus", ignoreCase = true) &&
                (device.equals("OP5552L1", ignoreCase = true) || model.uppercase() in onePlus10tModels) -> 730
            !interactiveAdb && model == "CPH2449" -> 740
            else -> null
        }
    }

    fun matchesAdrenoChip(name: String, chip: Int): Boolean =
        !software.containsMatchIn(name) && adrenoChip.find(name)?.groupValues?.get(1)?.toIntOrNull() == chip

    /** Firebase reference proven on CPH2415. A family name alone does not authorize this ICD. */
    fun matchesFirebaseTurnip730Host(apiLevel: Int, primaryAbi: String?, gpu: AndroidVulkanResult): Boolean =
        primaryAbi == "arm64-v8a" && apiLevel == 34 && gpu.hardwareConfirmed &&
            gpu.apiVersion == "1.1.128" && gpu.vendorId == 0x5143u && gpu.deviceId == 0x07030002u

    /** Observed Android profile for the A14 candidate. Guest presentation still needs its own test. */
    fun matchesFirebasePanvkG57Host(apiLevel: Int, primaryAbi: String?, gpu: AndroidVulkanResult): Boolean =
        primaryAbi == "arm64-v8a" && apiLevel == 34 && gpu.hardwareConfirmed &&
            gpu.apiVersion == "1.1.177" && gpu.vendorId == 0x13b5u && gpu.deviceId == 0x90930010u &&
            gpu.deviceName.equals("Mali-G57 MC2", ignoreCase = true)

    fun matchesFirebasePanvkG57Guest(gpu: VerifiedHardwareGpu): Boolean =
        gpu.api == HardwareGraphicsApi.VULKAN && gpu.vulkanVendorId == 0x13b5u &&
            gpu.vulkanDeviceId == 0x90930010u && gpu.deviceName.equals("Mali-G57 MC2", ignoreCase = true) &&
            gpu.vulkanDriverId in setOf("DRIVER_ID_MESA_PANVK", "VK_DRIVER_ID_MESA_PANVK")

    fun firebaseQaRoute(
        apiLevel: Int, primaryAbi: String?, knownModel: Boolean, hasReferenceAssets: Boolean, gpu: AndroidVulkanResult,
    ): FirebaseQaRoute = when {
        primaryAbi != "arm64-v8a" -> FirebaseQaRoute.ABI_UNSUPPORTED
        knownModel && apiLevel == 34 -> FirebaseQaRoute.KNOWN_MODEL
        !gpu.hardwareConfirmed -> FirebaseQaRoute.VULKAN_UNCONFIRMED
        matchesFirebaseTurnip730Host(apiLevel, primaryAbi, gpu) ->
            if (hasReferenceAssets) FirebaseQaRoute.TURNIP_730_REFERENCE else FirebaseQaRoute.ASSETS_MISSING
        matchesFirebasePanvkG57Host(apiLevel, primaryAbi, gpu) ->
            if (hasReferenceAssets) FirebaseQaRoute.PANVK_G57_CANDIDATE else FirebaseQaRoute.ASSETS_MISSING
        else -> FirebaseQaRoute.PROFILE_UNKNOWN
    }

    fun matchesFirebaseTurnip730Guest(gpu: VerifiedHardwareGpu): Boolean =
        matchesQaTurnipChip(gpu, 730) && isTurnip730VulkanId(gpu)

    private fun isTurnip730VulkanId(gpu: VerifiedHardwareGpu): Boolean =
        gpu.vulkanVendorId == 0x5143u && gpu.vulkanDeviceId == 0x07030002u &&
            (gpu.vulkanDriverId == "DRIVER_ID_MESA_TURNIP" || gpu.vulkanDriverId == "VK_DRIVER_ID_MESA_TURNIP")

    fun matchesQaTurnipChip(gpu: VerifiedHardwareGpu, chip: Int): Boolean {
        if (gpu.api != HardwareGraphicsApi.VULKAN) return false
        if (matchesAdrenoChip(gpu.deviceName, chip)) return true
        // Mesa calls chip 0x07030002 FD725 (Adreno 730 v3 / 725 v1).
        return chip == 730 && matchesAdrenoChip(gpu.deviceName, 725) && isTurnip730VulkanId(gpu)
    }

    private fun keyValue(block: String, key: String): String? =
        attr.findAll(block).firstOrNull { it.groupValues[1] == key }
            ?.groupValues?.get(2)?.trim()

    private fun vulkanId(value: String?): UInt? =
        if (value?.startsWith("0x", ignoreCase = true) == true) value.substring(2).toUIntOrNull(16)
        else value?.toUIntOrNull()

    fun vulkan(output: String, exitCode: Int, requirePanvk: Boolean = false): VerifiedHardwareGpu? {
        if (exitCode != 0 || output.length > 512_000) return null
        val groups = gpuHeading.findAll(output).toList()
        if (groups.isEmpty()) return null
        // vulkaninfo can expose multiple ICDs. A positive device type AND a
        // non-software device/driver are mandatory; don't trust the GPU name alone.
        for ((index, group) in groups.withIndex()) {
            val end = groups.getOrNull(index + 1)?.range?.first ?: output.length
            val section = output.substring(group.range.last + 1, end)
            val type = keyValue(section, "deviceType")?.uppercase() ?: continue
            val name = keyValue(section, "deviceName") ?: continue
            val driver = keyValue(section, "driverName").orEmpty()
            val driverId = keyValue(section, "driverID").orEmpty()
            if (name.isBlank() || type !in hardwareVulkanType ||
                software.containsMatchIn(name) ||
                software.containsMatchIn(driver) ||
                software.containsMatchIn(driverId)
            ) continue
            if (requirePanvk && (!name.contains("Mali", ignoreCase = true) ||
                    (!driver.equals("panvk", ignoreCase = true) &&
                        !driverId.equals("DRIVER_ID_MESA_PANVK", ignoreCase = true) &&
                        !driverId.equals("VK_DRIVER_ID_MESA_PANVK", ignoreCase = true)))
            ) continue
            // Filter DXVK to precisely this GPU name. An unavailable device
            // must fail to create D3D, not silently select a CPU Vulkan ICD.
            return VerifiedHardwareGpu(
                HardwareGraphicsApi.VULKAN, name,
                vulkanVendorId = vulkanId(keyValue(section, "vendorID")),
                vulkanDeviceId = vulkanId(keyValue(section, "deviceID")),
                vulkanDriverId = driverId,
            )
        }
        return null
    }

    fun opengl(output: String, exitCode: Int): VerifiedHardwareGpu? {
        if (exitCode != 0 || output.length > 256_000) return null
        val name = renderer.find(output)?.groupValues?.get(1)?.trim() ?: return null
        if (name.isBlank() || software.containsMatchIn(name)) return null
        if (!acceleration.find(output).let { it?.groupValues?.get(1)?.equals("yes", true) == true }) {
            return null
        }
        return VerifiedHardwareGpu(HardwareGraphicsApi.OPENGL, name)
    }

    /**
     * Relevant failure evidence from the real guest probe, not generic
     * "GPU unconfirmed". Bounded so a noisy Vulkan loader cannot flood logs.
     * Output is diagnostic only and NEVER changes the fail-closed decision.
     */
    fun failureSummary(api: HardwareGraphicsApi, output: String, exitCode: Int): String {
        val expected = when (api) {
            HardwareGraphicsApi.VULKAN -> listOf(
                "deviceName", "deviceType", "driverName", "driverID", "vendorID", "deviceID",
            )
            HardwareGraphicsApi.OPENGL -> listOf(
                "OpenGL renderer string:", "OpenGL vendor string:",
                "Accelerated:", "direct rendering:",
            )
        }
        fun driverFailure(line: String): Boolean =
            line.contains("cannot open shared object", ignoreCase = true) ||
                line.contains("permission denied", ignoreCase = true) ||
                line.contains("not permitted", ignoreCase = true) ||
                line.contains("wrong ELF class", ignoreCase = true) ||
                line.contains("undefined symbol", ignoreCase = true)
        val relevant = output.lineSequence()
            .map { it.trim().replace(Regex("""\s+"""), " ") }
            .filter { line ->
                line.isNotEmpty() && (
                    expected.any { line.startsWith(it, ignoreCase = true) } ||
                    line.contains("VK_ERROR_", ignoreCase = true) ||
                    line.contains("ERROR:", ignoreCase = true) ||
                    line.contains("MESA-LOADER:", ignoreCase = true) ||
                    line.contains("failed to", ignoreCase = true) ||
                    line.contains("cannot ", ignoreCase = true) ||
                    line.contains("no drivers", ignoreCase = true) ||
                    line.contains("No such file", ignoreCase = true) ||
                    line.contains("not found", ignoreCase = true) ||
                    driverFailure(line)
                )
            }
            .distinct()
            .sortedBy { if (driverFailure(it)) 0 else 1 }
            .take(6)
            .map { it.take(160) }
            .toList()
        return "exit=$exitCode" +
            if (relevant.isNotEmpty()) " | " + relevant.joinToString(" | ")
            else " | el comando no devolvió datos gráficos concluyentes"
    }

    fun rejectSoftwareName(value: String): Boolean = software.containsMatchIn(value)

    /** Don't reject a GPU merely because Vulkan enumerated an unused CPU ICD. */
    fun softwareRendererSelected(logLine: String): Boolean {
        if (!software.containsMatchIn(logLine)) return false
        return listOf(
            "Creating device:",
            "Using device:",
            "Selected device:",
            "OpenGL renderer",
            "GL_RENDERER",
            "renderer string:",
        ).any { marker -> logLine.contains(marker, ignoreCase = true) }
    }
}

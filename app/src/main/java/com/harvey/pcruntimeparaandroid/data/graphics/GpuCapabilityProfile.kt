package com.harvey.pcruntimeparaandroid.data.graphics

import kotlinx.serialization.Serializable

/**
 * AGB - Adaptive Graphics Bridge.
 *
 * Persistent, versioned description of what an Android GPU *demonstrably*
 * exposes through the platform Vulkan driver. Produced by the native probe in
 * `androidpc_agb_probe.c` and parsed here so the result is testable on the JVM.
 *
 * Important: a capability listed here is a *declared* capability, not a proven
 * working feature. Only capabilities exercised by a real test may be promoted to
 * "verified" (see [CapabilityState]).
 */
@Serializable
data class GpuCapabilityProfile(
    val schema: Int = SCHEMA,
    val status: String,
    val capturedAtEpochMs: Long = 0L,
    val fingerprint: GraphicsFingerprint,
    val device: GpuDeviceInfo,
    val driver: GpuDriverInfo? = null,
    val ids: GpuIds = GpuIds(),
    val limits: Map<String, Long> = emptyMap(),
    val features: Map<String, Boolean> = emptyMap(),
    val extensions: Set<String> = emptySet(),
    val formats: Map<String, Boolean> = emptyMap(),
    val queues: List<GpuQueueFamily> = emptyList(),
    val memory: GpuMemoryInfo = GpuMemoryInfo(),
    val subgroup: GpuSubgroupInfo? = null,
    val ahb: AhbCapability? = null,
    val pseudoCapabilities: Map<String, Boolean> = emptyMap(),
    val diagnostics: List<String> = emptyList(),
    val rawBytes: Int = 0,
) {
    val profiled: Boolean get() = status == STATUS_PROFILED
    val vendor: GpuVendor get() = GpuVendor.fromVendorId(device.vendorId)
    val family: GpuArchitectureFamily get() = GpuArchitectureFamily.guess(device.name, vendor)

    fun feature(name: String): Boolean = features[name] == true
    fun extension(name: String): Boolean = extensions.contains(name)
    fun format(name: String): Boolean = formats[name] == true
    fun capability(name: String): Boolean = pseudoCapabilities[name] == true
    fun limit(name: String): Long? = limits[name]

    val apiMajor: Int get() = device.apiVersion.substringBefore('.').toIntOrNull() ?: 0
    val apiMinor: Int get() = device.apiVersion.split('.').getOrNull(1)?.toIntOrNull() ?: 0

    fun supportsAtLeast(major: Int, minor: Int): Boolean =
        apiMajor > major || (apiMajor == major && apiMinor >= minor)

    /** Only capabilities backed by an explicit positive driver answer. */
    fun declaredSummary(): List<String> = buildList {
        if (feature("dynamicRendering") || extension("VK_KHR_dynamic_rendering")) add("dynamic rendering")
        if (feature("timelineSemaphore")) add("timeline semaphore")
        if (feature("descriptorIndexing")) add("descriptor indexing")
        if (feature("shaderFloat16")) add("FP16 shaders")
        if (feature("storageBuffer16BitAccess")) add("FP16 storage")
        if (feature("shaderInt16")) add("INT16 shaders")
        if (feature("computeFullSubgroups")) add("full subgroups")
        if (capability("ahardwarebuffer")) add("AHardwareBuffer (importación de buffers verificada)")
        if (capability("externalSemaphoreFd")) add("external semaphore (fd, verificado)")
        if (feature("graphicsPipelineLibrary")) add("graphics pipeline library")
    }

    companion object {
        const val SCHEMA = 1
        const val STATUS_PROFILED = "PROFILED"
    }
}

/** Where a capability answer came from, so UI never overstates driver support. */
enum class CapabilityState(val label: String) {
    DECLARED("declarada por el driver"),
    VERIFIED("verificada en este dispositivo"),
    UNAVAILABLE("no disponible"),
    UNVERIFIED("sin verificar"),
    BROKEN("defectuosa (detectada por prueba)"),
}

@Serializable
data class GpuDeviceInfo(
    val name: String,
    val deviceType: Int,
    val vendorId: Long,
    val deviceId: Long,
    val apiVersion: String,
    val driverVersion: String,
    val integrated: Boolean = deviceType == 1,
) {
    val deviceTypeLabel: String
        get() = when (deviceType) {
            0 -> "Otro"
            1 -> "GPU integrada"
            2 -> "GPU dedicada"
            3 -> "CPU"
            4 -> "GPU virtual"
            else -> "Desconocido"
        }
}

@Serializable
data class GpuDriverInfo(
    val id: Int = 0,
    val name: String = "",
    val info: String = "",
    val conformance: String = "",
)

@Serializable
data class GpuIds(
    val deviceUuid: String? = null,
    val driverUuid: String? = null,
    val pipelineCacheUuid: String? = null,
)

@Serializable
data class GpuQueueFamily(
    val index: Int,
    val flags: Int,
    val count: Int,
    val timestampBits: Int,
    val graphics: Boolean,
    val compute: Boolean,
    val transfer: Boolean,
)

@Serializable
data class GpuMemoryInfo(
    val heaps: List<GpuMemoryHeap> = emptyList(),
    val types: List<GpuMemoryType> = emptyList(),
) {
    val deviceLocalBytes: Long get() = heaps.filter { it.deviceLocal }.sumOf { it.size }
}

@Serializable
data class GpuMemoryHeap(val size: Long, val flags: Int) {
    /** VK_MEMORY_HEAP_DEVICE_LOCAL_BIT = 0x1 */
    val deviceLocal: Boolean get() = flags and 0x1 != 0
}

@Serializable
data class GpuMemoryType(val heapIndex: Int, val flags: Int) {
    /** VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT = 0x1, HOST_VISIBLE = 0x2, HOST_COHERENT = 0x4. */
    val deviceLocal: Boolean get() = flags and 0x1 != 0
    val hostVisible: Boolean get() = flags and 0x2 != 0
    val hostCoherent: Boolean get() = flags and 0x4 != 0
}

@Serializable
data class GpuSubgroupInfo(
    val size: Int = 0,
    val stages: Long = 0,
    val operations: Long = 0,
    val quadOperations: Boolean = false,
)

@Serializable
data class AhbCapability(
    val importable: Boolean = false,
    val exportable: Boolean = false,
    val dedicatedOnly: Boolean = false,
    val compatibleHandles: Long = 0,
    val features: Long = 0,
    /** Buffer and image external properties are separate driver queries. */
    val imageImportable: Boolean = false,
    val imageExportable: Boolean = false,
    val imageCompatibleHandles: Long = 0,
    val imageFeatures: Long = 0,
)

/**
 * Everything that, when it changes, invalidates a stored profile:
 * driver, Android build, runtime graphics stack, selected backend and the
 * profiler itself. A cached profile whose fingerprint no longer matches must be
 * recalibrated instead of reused.
 */
@Serializable
data class GraphicsFingerprint(
    val profilerSchema: Int = GpuCapabilityProfile.SCHEMA,
    val driverVersion: String = "",
    val apiVersion: String = "",
    val vendorId: Long = 0,
    val deviceId: Long = 0,
    val androidSdk: Int = 0,
    val androidRelease: String = "",
    val androidBuildId: String = "",
    val runtimeId: String = "",
    val backendId: String = "",
) {
    fun matches(other: GraphicsFingerprint): Boolean =
        profilerSchema == other.profilerSchema &&
            driverVersion == other.driverVersion &&
            apiVersion == other.apiVersion &&
            vendorId == other.vendorId &&
            deviceId == other.deviceId &&
            androidSdk == other.androidSdk &&
            androidRelease == other.androidRelease &&
            androidBuildId == other.androidBuildId &&
            runtimeId == other.runtimeId &&
            backendId == other.backendId

    fun describeChanges(other: GraphicsFingerprint): List<String> = buildList {
        if (driverVersion != other.driverVersion) add("controlador ${driverVersion.ifBlank { "?" }} → ${other.driverVersion.ifBlank { "?" }}")
        if (apiVersion != other.apiVersion) add("Vulkan $apiVersion → ${other.apiVersion}")
        if (vendorId != other.vendorId || deviceId != other.deviceId) add("GPU distinta")
        if (androidSdk != other.androidSdk || androidRelease != other.androidRelease) add("Android $androidRelease/$androidSdk → ${other.androidRelease}/${other.androidSdk}")
        if (androidBuildId != other.androidBuildId) add("build del sistema cambiado")
        if (runtimeId != other.runtimeId) add("runtime gráfico cambiado")
        if (backendId != other.backendId) add("backend cambiado")
        if (profilerSchema != other.profilerSchema) add("perfilador actualizado")
    }.ifEmpty { listOf("sin cambios relevantes") }
}

enum class GpuVendor(val label: String) {
    ARM_MALI("ARM Mali"),
    QUALCOMM_ADRENO("Qualcomm Adreno"),
    IMAGINATION("Imagination PowerVR"),
    AMD("AMD (Xclipse)"),
    INTEL("Intel"),
    NVIDIA("NVIDIA"),
    UNKNOWN("Desconocido");

    companion object {
        fun fromVendorId(vendorId: Long): GpuVendor = when (vendorId) {
            0x13B5L -> ARM_MALI
            0x5143L -> QUALCOMM_ADRENO
            0x1010L -> IMAGINATION
            0x1002L -> AMD
            0x8086L -> INTEL
            0x10DEL -> NVIDIA
            else -> UNKNOWN
        }
    }
}

/**
 * Best-effort architecture family. It is a *complement* to capability checks,
 * never a substitute: two devices of the same family can expose different
 * extensions and features.
 */
enum class GpuArchitectureFamily(val label: String) {
    MALI_MIDGARD("Mali Midgard"),
    MALI_BIFROST("Mali Bifrost"),
    MALI_VALHALL("Mali Valhall o posterior"),
    ADRENO("Adreno"),
    POWERVR("PowerVR"),
    XCLIPSE("Samsung Xclipse"),
    UNKNOWN("Sin clasificar");

    companion object {
        private val valhallOrNewer = listOf(
            "G57", "G68", "G77", "G78", "G310", "G510", "G610", "G615", "G710", "G715",
        )
        private val bifrost = listOf("G31", "G51", "G52", "G71", "G72", "G76")

        fun guess(deviceName: String, vendor: GpuVendor): GpuArchitectureFamily {
            val name = deviceName.uppercase()
            return when (vendor) {
                GpuVendor.QUALCOMM_ADRENO -> ADRENO
                GpuVendor.IMAGINATION -> POWERVR
                GpuVendor.AMD -> XCLIPSE
                GpuVendor.ARM_MALI -> when {
                    name.contains("MALI-T") -> MALI_MIDGARD
                    bifrost.any { name.contains(it) } -> MALI_BIFROST
                    valhallOrNewer.any { name.contains(it) } -> MALI_VALHALL
                    else -> UNKNOWN
                }
                else -> UNKNOWN
            }
        }
    }
}

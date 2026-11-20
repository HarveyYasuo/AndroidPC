package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import com.harvey.pcruntimeparaandroid.data.runtime.FirebaseQaRoute
import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGpuPolicy
import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGraphicsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareGpuPolicyTest {
    @Test fun routesTheA14MaliProfileToAnUnverifiedPanvkCandidate() {
        val raw = "HARDWARE|name=Mali-G57 MC2|type=1|api=1.1.177|vendor=5045|device=2425552912|queue=0"
        fun route(value: String = raw, sdk: Int = 34, assets: Boolean = true) = HardwareGpuPolicy.firebaseQaRoute(
            sdk, "arm64-v8a", knownModel = false, hasReferenceAssets = assets, gpu = AndroidVulkanProbe.parse(value),
        )

        val candidate = route()
        assertEquals(FirebaseQaRoute.PANVK_G57_CANDIDATE, candidate)
        assertEquals("candidate_probe", candidate.mode)
        assertEquals("panvk_g57_api34", candidate.reason)
        assertEquals(FirebaseQaRoute.PROFILE_UNKNOWN, route(sdk = 35))
        assertEquals(FirebaseQaRoute.ASSETS_MISSING, route(assets = false))
        assertEquals(FirebaseQaRoute.PROFILE_UNKNOWN, route(value = raw.replace("2425552912", "2425552913")))
        assertEquals(FirebaseQaRoute.PROFILE_UNKNOWN, route(value = raw.replace("1.1.177", "1.1.178")))
    }

    @Test fun requiresTheExactMaliG57AndPanvkInTheGuestBeforeRunningDxvk() {
        val guest = """
            GPU0:
                vendorID = 0x13b5
                deviceID = 0x90930010
                deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
                deviceName = Mali-G57 MC2
                driverID = DRIVER_ID_MESA_PANVK
                driverName = panvk
        """.trimIndent()
        fun matches(raw: String, exit: Int = 0): Boolean = HardwareGpuPolicy.vulkan(raw, exit, requirePanvk = true)
            ?.let(HardwareGpuPolicy::matchesFirebasePanvkG57Guest) == true

        assertEquals(true, matches(guest))
        assertEquals(false, matches(guest, exit = 1))
        assertEquals(false, matches(guest.replace("0x90930010", "0x90930011")))
        assertEquals(false, matches(guest.replace("DRIVER_ID_MESA_PANVK", "DRIVER_ID_ARM_PROPRIETARY")))
        assertEquals(false, matches(guest.replace("Mali-G57 MC2", "llvmpipe")))
    }

    @Test fun routesUnknownFirebaseHardwareWithoutRelyingOnItsModelName() {
        val probe = AndroidVulkanProbe.parse(
            "HARDWARE|name=Adreno (TM) 730|type=1|api=1.1.128|vendor=20803|device=117637122|queue=0",
        )
        fun route(api: Int = 34, abi: String = "arm64-v8a", known: Boolean = false, assets: Boolean = true) =
            HardwareGpuPolicy.firebaseQaRoute(api, abi, known, assets, probe)

        assertEquals(FirebaseQaRoute.TURNIP_730_REFERENCE, route())
        assertEquals(FirebaseQaRoute.KNOWN_MODEL, route(known = true))
        assertEquals(FirebaseQaRoute.PROFILE_UNKNOWN, route(api = 35))
        assertEquals(FirebaseQaRoute.ASSETS_MISSING, route(assets = false))
        assertEquals(FirebaseQaRoute.ABI_UNSUPPORTED, route(abi = "x86_64"))
    }

    @Test fun keepsUnknownChipRevisionsAndSoftwareInDiscovery() {
        val raw = "HARDWARE|name=Adreno (TM) 730|type=1|api=1.1.128|vendor=20803|device=117637122|queue=0"
        for (other in listOf(raw.replace("117637122", "117637121"), raw.replace("20803", "5045"),
            raw.replace("1.1.128", "1.1.129"))) {
            assertEquals(FirebaseQaRoute.PROFILE_UNKNOWN,
                HardwareGpuPolicy.firebaseQaRoute(34, "arm64-v8a", false, true, AndroidVulkanProbe.parse(other)))
        }
        val software = AndroidVulkanProbe.parse(raw.replace("Adreno (TM) 730", "SwiftShader"))
        assertEquals(FirebaseQaRoute.VULKAN_UNCONFIRMED,
            HardwareGpuPolicy.firebaseQaRoute(34, "arm64-v8a", false, true, software))
    }

    @Test fun interactiveAdrenoProbeAcceptsGalaxyS23PlusOnApi34() {
        assertEquals(740, HardwareGpuPolicy.qaAdrenoChip(34, "samsung", "dm2q", "SM-S916B", interactiveAdb = true))
        assertEquals(740, HardwareGpuPolicy.qaAdrenoChip(34, "Samsung", "dm2qxxx", "SM-S916U1", interactiveAdb = true))
        assertEquals(740, HardwareGpuPolicy.qaAdrenoChip(34, "samsung", "dm2q", "Galaxy S23+", interactiveAdb = true))
    }

    @Test fun interactiveAdrenoProbeIdentifiesOnePlus10tByDeviceOrModel() {
        assertEquals(730, HardwareGpuPolicy.qaAdrenoChip(34, "OnePlus", "OP5552L1", "OnePlus 10T", interactiveAdb = true))
        assertEquals(730, HardwareGpuPolicy.qaAdrenoChip(34, "OnePlus", "", "OP5552L1", interactiveAdb = false))
        for (model in listOf("CPH2413", "CPH2415", "CPH2417")) {
            assertEquals(730, HardwareGpuPolicy.qaAdrenoChip(34, "OnePlus", "unknown", model, interactiveAdb = true))
        }
        assertNull(HardwareGpuPolicy.qaAdrenoChip(35, "OnePlus", "OP5552L1", "CPH2417", interactiveAdb = true))
    }

    @Test fun interactiveAdrenoProbeRejectsOtherHardwareAndApiLevels() {
        assertNull(HardwareGpuPolicy.qaAdrenoChip(35, "samsung", "dm2q", "SM-S916B", interactiveAdb = true))
        assertNull(HardwareGpuPolicy.qaAdrenoChip(34, "samsung", "dm3q", "SM-S918B", interactiveAdb = true))
        assertNull(HardwareGpuPolicy.qaAdrenoChip(34, "samsung", "a50", "SM-A505F", interactiveAdb = true))
        assertNull(HardwareGpuPolicy.qaAdrenoChip(34, "OnePlus", "salami", "CPH2449", interactiveAdb = true))
        assertEquals(740, HardwareGpuPolicy.qaAdrenoChip(34, "OnePlus", "salami", "CPH2449", interactiveAdb = false))
    }

    @Test fun interactiveAdrenoProbeRequiresHardwareRendererName() {
        assertEquals(true, HardwareGpuPolicy.matchesAdrenoChip("Turnip Adreno (TM) 740", 740))
        assertEquals(true, HardwareGpuPolicy.matchesAdrenoChip("Adreno (TM) 730", 730))
        assertEquals(true, HardwareGpuPolicy.matchesAdrenoChip("Turnip Adreno (TM) 730", 730))
        assertEquals(false, HardwareGpuPolicy.matchesAdrenoChip("Adreno (TM) 7400", 740))
        assertEquals(false, HardwareGpuPolicy.matchesAdrenoChip("Adreno 730", 740))
        assertEquals(false, HardwareGpuPolicy.matchesAdrenoChip("Adreno 740 (SwiftShader)", 740))
    }

    @Test fun acceptsKnownAdreno730RevisionUnderTurnips725Name() {
        val output = """
            GPU0:
                vendorID = 0x5143
                deviceID = 0x07030002
                deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
                deviceName = Turnip Adreno (TM) 725
                driverID = DRIVER_ID_MESA_TURNIP
                driverName = turnip Mesa driver
        """.trimIndent()
        fun matches(value: String, chip: Int = 730): Boolean =
            HardwareGpuPolicy.vulkan(value, 0)?.let { HardwareGpuPolicy.matchesQaTurnipChip(it, chip) } == true

        assertEquals(true, matches(output))
        assertEquals(true, matches(output.replace("0x07030002", "117637122")))
        assertEquals(false, matches(output, chip = 740))
        assertEquals(false, matches(output.replace("0x07030002", "0x07030001")))
        assertEquals(false, matches(output.replace("0x07030002", "")))
        assertEquals(false, matches(output.replace("0x5143", "0x8086")))
        assertEquals(false, matches(output.replace("DRIVER_ID_MESA_TURNIP", "DRIVER_ID_QUALCOMM_PROPRIETARY")))
        assertEquals(false, matches(output.replace("PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU", "PHYSICAL_DEVICE_TYPE_CPU")))

        fun reference(value: String): Boolean =
            HardwareGpuPolicy.vulkan(value, 0)?.let(HardwareGpuPolicy::matchesFirebaseTurnip730Guest) == true
        assertEquals(true, reference(output))
        val sameName = output.replace("(TM) 725", "(TM) 730")
        assertEquals(true, reference(sameName))
        assertEquals(false, reference(sameName.replace("0x07030002", "0x07030001")))
        assertEquals(false, reference(sameName.replace("DRIVER_ID_MESA_TURNIP", "DRIVER_ID_QUALCOMM_PROPRIETARY")))
    }

    @Test fun requiresPanvkAndMaliOnTheSamePhysicalDevice() {
        val output = """
            GPU0:
                deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
                deviceName = Mali-G72
                driverName = ARM
            GPU1:
                deviceType = PHYSICAL_DEVICE_TYPE_CPU
                deviceName = llvmpipe
                driverName = panvk
        """.trimIndent()
        assertNull(HardwareGpuPolicy.vulkan(output, 0, requirePanvk = true))
        assertEquals(
            "Mali-G72",
            HardwareGpuPolicy.vulkan(output.replace("driverName = ARM", "driverName = panvk"),
                0, requirePanvk = true)?.deviceName,
        )
    }

    @Test fun rejectsTheExactLlvmpipeSeenInAvakinLog() {
        val log = """Devices:
GPU0:
    deviceType = PHYSICAL_DEVICE_TYPE_CPU
    deviceName = llvmpipe (LLVM 20.1.2, 128 bits)
    driverName = llvmpipe"""
        assertNull(HardwareGpuPolicy.vulkan(log, 0))
    }

    @Test fun permitsVerifiedHardwareVulkan() {
        val log = """Devices:
GPU0:
    deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
    deviceName = Adreno (TM) 740
    driverName = turnip"""
        val result = HardwareGpuPolicy.vulkan(log, 0)
        assertEquals(HardwareGraphicsApi.VULKAN, result?.api)
        assertEquals("Adreno (TM) 740", result?.deviceName)
    }

    @Test fun rejectsVirtualGpuWithoutProofOfPhysicalHardware() {
        val log = """GPU0:
    deviceType = PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU
    deviceName = Generic VirtIO
    driverName = virtual"""
        assertNull(HardwareGpuPolicy.vulkan(log, 0))
    }

    @Test fun findsRealHardwareEvenWhenUnusedCpuIcdIsListedFirst() {
        val log = """GPU0:
    deviceType = PHYSICAL_DEVICE_TYPE_CPU
    deviceName = llvmpipe (LLVM 20)
    driverName = llvmpipe
GPU1:
    deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
    deviceName = Mali-G78
    driverName = PanVK"""
        assertEquals("Mali-G78", HardwareGpuPolicy.vulkan(log, 0)?.deviceName)
    }

    @Test fun rejectsActualCpuDeviceButNotItsEnumeration() {
        assertEquals(
            true,
            HardwareGpuPolicy.softwareRendererSelected("info: Creating device: llvmpipe"),
        )
        assertEquals(
            false,
            HardwareGpuPolicy.softwareRendererSelected("info: Found device: llvmpipe"),
        )
    }

    @Test fun rejectsSoftwareDisguisedAsGpu() {
        val log = """GPU0:
    deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU
    deviceName = llvmpipe (LLVM)
    driverName = llvmpipe"""
        assertNull(HardwareGpuPolicy.vulkan(log, 0))
    }

    @Test fun failsClosedWhenNoProbeOrFailedCommand() {
        assertNull(HardwareGpuPolicy.vulkan("", 0))
        assertNull(HardwareGpuPolicy.vulkan("GPU0:\n deviceType = PHYSICAL_DEVICE_TYPE_CPU", 0))
        assertNull(HardwareGpuPolicy.vulkan("GPU0:\n deviceType = INTEGRATED_GPU\n deviceName = GPU", -1))
    }

    @Test fun rejectsSoftwareOpenGlEvenWithDirectRendering() {
        val log = """direct rendering: Yes
Accelerated: yes
OpenGL renderer string: llvmpipe (LLVM 20.1.2)"""
        assertNull(HardwareGpuPolicy.opengl(log, 0))
    }

    @Test fun requiresExplicitOpenGlHardwareAcceleration() {
        assertNull(
            HardwareGpuPolicy.opengl("OpenGL renderer string: Adreno 740", 0),
        )
        val log = """Extended renderer info:
Accelerated: yes
OpenGL renderer string: Zink (Adreno 740)"""
        assertEquals(HardwareGraphicsApi.OPENGL, HardwareGpuPolicy.opengl(log, 0)?.api)
    }

    @Test fun reportsRealVulkanLoaderFailureInsteadOfGenericError() {
        val output = """
ERROR: [Loader Message] Code 0 : setup_loader_term_phys_devs: Failed to detect any valid GPUs
vkEnumeratePhysicalDevices failed with VK_ERROR_INITIALIZATION_FAILED
""".trimIndent()
        val result = HardwareGpuPolicy.failureSummary(
            HardwareGraphicsApi.VULKAN, output, 1,
        )
        org.junit.Assert.assertTrue(result.contains("exit=1"))
        org.junit.Assert.assertTrue(result.contains("VK_ERROR_INITIALIZATION_FAILED"))
    }

    @Test fun identifiesOpenGlSoftwareRendererAndAcceleration() {
        val output = """
name of display: :0
direct rendering: Yes
Extended renderer info:
Accelerated: no
OpenGL vendor string: Mesa
OpenGL renderer string: llvmpipe (LLVM 19)
OpenGL core profile version string: 4.5
""".trimIndent()
        val result = HardwareGpuPolicy.failureSummary(
            HardwareGraphicsApi.OPENGL, output, 0,
        )
        org.junit.Assert.assertTrue(result.contains("llvmpipe"))
        org.junit.Assert.assertTrue(result.contains("Accelerated: no"))
        org.junit.Assert.assertTrue(result.contains("exit=0"))
    }

    @Test fun prioritizesDriverDependencyAndPermissionErrorsAfterGenericLoaderOutput() {
        val output = (1..12).joinToString("\n") { "ERROR: generic $it" } +
            "\nlibvulkan_freedreno.so: libdrm.so.2: cannot open shared object file" +
            "\nopen /dev/kgsl-3d0: Permission denied"
        val report = HardwareGpuPolicy.failureSummary(HardwareGraphicsApi.VULKAN, output, 1)
        org.junit.Assert.assertTrue(report.contains("libdrm.so.2"))
        org.junit.Assert.assertTrue(report.contains("Permission denied"))
        org.junit.Assert.assertTrue(report.length <= 1050)
    }

    @Test fun diagnosticOutputIsBounded() {
        val output = (1..30).joinToString("\n") { "ERROR: number $it" }
        val result = HardwareGpuPolicy.failureSummary(
            HardwareGraphicsApi.VULKAN, output, 1,
        )
        org.junit.Assert.assertTrue(result.length <= 1050)
        org.junit.Assert.assertTrue(result.contains("number 6"))
        org.junit.Assert.assertFalse(result.contains("number 7"))
    }

    @Test fun rejectsFailedGlxinfoAndUnknownRenderer() {
        assertNull(
            HardwareGpuPolicy.opengl("Accelerated: yes\nOpenGL renderer string: softpipe", 0),
        )
        assertNull(
            HardwareGpuPolicy.opengl("Accelerated: yes\nOpenGL renderer string: Vulkan GPU", 1),
        )
    }
}

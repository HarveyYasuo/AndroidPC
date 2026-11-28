package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.graphics.GpuArchitectureFamily
import com.harvey.pcruntimeparaandroid.data.graphics.GpuCapabilityParser
import com.harvey.pcruntimeparaandroid.data.graphics.GpuVendor
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capability document below mirrors what the native probe prints on a Mali
 * G72 (Galaxy A50) so the parser and the router are tested without a device.
 */
private val MALI_G72_PROFILE = """
    AGB=1
    devices.total=1
    devices.software=0
    devices.other=0
    status=PROFILED
    device.name=Mali-G72
    device.type=1
    device.vendor=0x13B5
    device.id=0x60000000
    device.api=1.1.177
    device.driverVersion=0x00501000
    device.hostUnifiedMemory=1
    limit.maxImageDimension2D=8192
    limit.maxComputeWorkGroupInvocations=256
    limit.maxStorageBufferRange=134217728
    extensions.count=3
    ext.VK_KHR_swapchain=1
    ext.VK_KHR_external_memory=1
    ext.VK_KHR_external_semaphore_fd=1
    queue.count=2
    queue.0.flags=0x07
    queue.0.count=1
    queue.0.timestampBits=64
    queue.0.graphics=1
    queue.0.compute=1
    queue.0.transfer=1
    queue.1.flags=0x03
    queue.1.count=1
    queue.1.timestampBits=64
    queue.1.graphics=1
    queue.1.compute=1
    queue.1.transfer=0
    memory.heapCount=1
    memory.heap.0.size=4294967296
    memory.heap.0.flags=0x01
    memory.typeCount=2
    memory.type.0.heap=0
    memory.type.0.flags=0x07
    memory.type.1.heap=0
    memory.type.1.flags=0x0B
    feature.geometryShader=1
    feature.textureCompressionASTC_LDR=1
    feature.textureCompressionETC2=1
    feature.textureCompressionBC=0
    feature.shaderInt16=1
    feature.storageBuffer16BitAccess=1
    feature.timelineSemaphore=1
    feature.descriptorIndexing=1
    feature.dynamicRendering=0
    feature.shaderFloat16=1
    feature.graphicsPipelineLibrary=0
    subgroup.size=16
    subgroup.stages=0x0000000B
    subgroup.operations=0x00000007
    subgroup.quadOperations=1
    format.R8G8B8A8_UNORM=1
    format.BC1_RGBA_UNORM_BLOCK=0
    format.BC7_UNORM_BLOCK=0
    format.ASTC_8x8_UNORM_BLOCK=1
    format.ETC2_R8G8B8_UNORM_BLOCK=1
    cap.ahardwarebuffer=0
    cap.externalMemory=1
    cap.externalMemoryFd=1
    cap.externalSemaphoreFd=1
    cap.swapchain=1
    driver.id=14
    driver.name=panvk
    driver.info=Mesa 24.x
    uuid.device=0123456789abcdef0123456789abcdef
""".trimIndent()

private val ADRENO_PROFILE = MALI_G72_PROFILE
    .replace("device.name=Mali-G72", "device.name=Adreno (TM) 730")
    .replace("device.vendor=0x13B5", "device.vendor=0x5143")
    .replace("driver.name=panvk", "driver.name=turnip")

class GpuCapabilityParserTest {

    private val fingerprint = GraphicsFingerprint(androidSdk = 34, androidRelease = "14", androidBuildId = "UP1A")

    @Test
    fun `parses device identity and driver`() {
        val profile = GpuCapabilityParser.parse(MALI_G72_PROFILE, fingerprint, 1234L)

        assertTrue(profile.profiled)
        assertEquals("Mali-G72", profile.device.name)
        assertEquals(0x13B5L, profile.device.vendorId)
        assertEquals("1.1.177", profile.device.apiVersion)
        assertEquals("0x00501000", profile.device.driverVersion)
        assertEquals(GpuVendor.ARM_MALI, profile.vendor)
        assertEquals(GpuArchitectureFamily.MALI_BIFROST, profile.family)
        assertTrue(profile.supportsAtLeast(1, 1))
        assertFalse(profile.supportsAtLeast(1, 2))
        assertEquals("panvk", profile.driver?.name)
        assertEquals("0123456789abcdef0123456789abcdef", profile.ids.deviceUuid)
    }

    @Test
    fun `parses capabilities, queues, memory and formats`() {
        val profile = GpuCapabilityParser.parse(MALI_G72_PROFILE, fingerprint)

        assertTrue(profile.feature("timelineSemaphore"))
        assertFalse(profile.feature("dynamicRendering"))
        assertTrue(profile.extension("VK_KHR_external_semaphore_fd"))
        assertTrue(profile.format("ASTC_8x8_UNORM_BLOCK"))
        assertFalse(profile.format("BC7_UNORM_BLOCK"))
        assertEquals(2, profile.queues.size)
        assertEquals(2, profile.queues.count { it.graphics })
        assertEquals(4294967296L, profile.memory.deviceLocalBytes)
        assertEquals(8192L, profile.limit("maxImageDimension2D"))
        assertEquals(16, profile.subgroup?.size)
        assertTrue(profile.pseudoCapabilities["externalMemoryFd"] == true)
        assertNull(profile.ahb)
    }

    @Test
    fun `fingerprint takes driver and api from the probe`() {
        val profile = GpuCapabilityParser.parse(MALI_G72_PROFILE, fingerprint)

        assertEquals("0x00501000", profile.fingerprint.driverVersion)
        assertEquals("1.1.177", profile.fingerprint.apiVersion)
        assertEquals(0x13B5L, profile.fingerprint.vendorId)
        assertEquals(34, profile.fingerprint.androidSdk)
    }

    @Test
    fun `failed probe never claims a profile`() {
        val profile = GpuCapabilityParser.parse("status=NO_DEVICE\nerror=0", fingerprint)

        assertFalse(profile.profiled)
        assertEquals("GPU desconocida", profile.device.name)
        assertEquals(0, profile.extensions.size)
    }

    @Test
    fun `environment changes are reported and block reuse`() {
        val stored = GraphicsFingerprint(
            driverVersion = "0x00501000",
            apiVersion = "1.1.177",
            androidSdk = 34,
            androidRelease = "14",
            androidBuildId = "UP1A",
            runtimeId = "prort+wine+box64:0.9.0",
            backendId = "android-vulkan-native",
        )
        val updated = stored.copy(androidBuildId = "UP2B", runtimeId = "prort+wine+box64:0.9.1")

        assertTrue(stored.matches(stored.copy()))
        assertFalse(stored.matches(updated))
        val reasons = stored.describeChanges(updated)
        assertEquals(2, reasons.size)
        assertTrue(reasons.any { it.contains("build") })
        assertTrue(reasons.any { it.contains("runtime") })
        assertNotNull(GraphicsFingerprint(androidSdk = 33).describeChanges(GraphicsFingerprint(androidSdk = 34)))
    }

    @Test
    fun `adreno profile is classified as Adreno`() {
        val profile = GpuCapabilityParser.parse(ADRENO_PROFILE, fingerprint)

        assertEquals(GpuVendor.QUALCOMM_ADRENO, profile.vendor)
        assertEquals(GpuArchitectureFamily.ADRENO, profile.family)
    }
}

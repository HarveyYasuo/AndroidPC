package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGpuPolicy
import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGraphicsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareGpuPolicyTest {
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

    @Test fun rejectsFailedGlxinfoAndUnknownRenderer() {
        assertNull(
            HardwareGpuPolicy.opengl("Accelerated: yes\nOpenGL renderer string: softpipe", 0),
        )
        assertNull(
            HardwareGpuPolicy.opengl("Accelerated: yes\nOpenGL renderer string: Vulkan GPU", 1),
        )
    }
}

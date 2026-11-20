package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidVulkanProbeTest {
    @Test fun confirmsRealIntegratedGpuReport() {
        val r = AndroidVulkanProbe.parse(
            "HARDWARE|name=Mali-G72|type=1|api=1.1.0|vendor=5045|device=0|queue=0"
        )
        assertTrue(r.hardwareConfirmed)
        assertEquals("Mali-G72", r.deviceName)
        assertEquals(5045u, r.vendorId)
        assertEquals(0u, r.deviceId)
    }

    @Test fun rejectsCpuAndInvalidHardwareClaims() {
        assertFalse(AndroidVulkanProbe.parse(
            "HARDWARE|name=llvmpipe|type=1|api=1.1.0").hardwareConfirmed)
        assertFalse(AndroidVulkanProbe.parse(
            "HARDWARE|name=Mali-G72|type=4|api=1.1.0").hardwareConfirmed)
        assertFalse(AndroidVulkanProbe.parse("NO_DEVICE|count=0").hardwareConfirmed)
    }

    @Test fun guestAccessCannotBeImpliedByHostProbe() {
        val r = AndroidVulkanProbe.parse(
            "HARDWARE|name=Mali-G72|type=1|api=1.1.0")
        assertTrue(r.hardwareConfirmed)
        // Only the guest-side verifier may return VerifiedHardwareGpu.
        assertEquals("HARDWARE", r.status)
    }
}

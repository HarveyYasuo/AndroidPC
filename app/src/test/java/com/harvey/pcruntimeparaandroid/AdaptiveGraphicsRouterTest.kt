package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.graphics.AdaptiveGraphicsRouter
import com.harvey.pcruntimeparaandroid.data.graphics.GpuCapabilityParser
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsFingerprint
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsRouteKind
import com.harvey.pcruntimeparaandroid.data.graphics.RouteReadiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveGraphicsRouterTest {

    private val fingerprint = GraphicsFingerprint(androidSdk = 34, androidRelease = "14")

    private fun maliProfile(transform: (String) -> String = { it }) = GpuCapabilityParser.parse(
        transform(
            """
            status=PROFILED
            device.name=Mali-G72
            device.type=1
            device.vendor=0x13B5
            device.id=0x60000000
            device.api=1.1.177
            device.driverVersion=0x00501000
            queue.count=1
            queue.0.flags=0x07
            queue.0.count=1
            queue.0.graphics=1
            queue.0.compute=1
            queue.0.transfer=1
            feature.timelineSemaphore=1
            feature.textureCompressionASTC_LDR=1
            ext.VK_KHR_external_memory=1
            ahb.buffer.importable=1
            ahb.buffer.exportable=1
            ahb.buffer.features=0x6
            ahb.buffer.compatibleHandles=0x400
            ext.VK_KHR_external_memory_fd=1
            cap.externalSemaphoreFd=1
            """.trimIndent(),
        ),
        fingerprint,
    )

    @Test
    fun `no profile means no accelerated route`() {
        val plan = AdaptiveGraphicsRouter.plan(null)

        assertFalse(plan.accelerationAvailable)
        assertNull(plan.recommended)
        assertTrue(plan.routes.isEmpty())
    }

    @Test
    fun `unconfirmed probe blocks every route`() {
        val profile = GpuCapabilityParser.parse("status=NO_DEVICE\nerror=0", fingerprint)
        val plan = AdaptiveGraphicsRouter.plan(profile)

        assertFalse(plan.accelerationAvailable)
        assertNull(plan.recommended)
        assertTrue(plan.routes.all { it.readiness == RouteReadiness.BLOCKED })
    }

    @Test
    fun `mali bifrost recommends panvk and keeps agb experimental`() {
        val plan = AdaptiveGraphicsRouter.plan(maliProfile())
        val panvk = plan.routes.first { it.kind == GraphicsRouteKind.PANVK_KBASE }
        val agb = plan.routes.first { it.kind == GraphicsRouteKind.AGB_NATIVE }
        val turnip = plan.routes.first { it.kind == GraphicsRouteKind.TURNIP }

        assertTrue(plan.accelerationAvailable)
        assertEquals(RouteReadiness.CANDIDATE, panvk.readiness)
        assertEquals(RouteReadiness.EXPERIMENTAL, agb.readiness)
        assertEquals(RouteReadiness.BLOCKED, turnip.readiness)
        assertEquals(GraphicsRouteKind.PANVK_KBASE, plan.recommended)
    }

    @Test
    fun `agb is blocked without verified external memory`() {
        val profile = maliProfile { text ->
            text.replace("ahb.buffer.importable=1", "ahb.buffer.importable=0")
        }
        val agb = AdaptiveGraphicsRouter.plan(profile).routes.first { it.kind == GraphicsRouteKind.AGB_NATIVE }

        assertEquals(RouteReadiness.BLOCKED, agb.readiness)
        assertTrue(agb.blockers.any { it.contains("AHardwareBuffer") })
    }

    @Test
    fun `agb requires vulkan 1_1`() {
        val profile = maliProfile { it.replace("device.api=1.1.177", "device.api=1.0.70") }
        val agb = AdaptiveGraphicsRouter.plan(profile).routes.first { it.kind == GraphicsRouteKind.AGB_NATIVE }

        assertEquals(RouteReadiness.BLOCKED, agb.readiness)
        assertTrue(agb.blockers.any { it.contains("Vulkan 1.1") })
    }

    @Test
    fun `adreno recommends turnip and never panvk`() {
        val profile = maliProfile {
            it.replace("device.name=Mali-G72", "device.name=Adreno (TM) 730")
                .replace("device.vendor=0x13B5", "device.vendor=0x5143")
        }
        val plan = AdaptiveGraphicsRouter.plan(profile)
        val turnip = plan.routes.first { it.kind == GraphicsRouteKind.TURNIP }
        val panvk = plan.routes.first { it.kind == GraphicsRouteKind.PANVK_KBASE }

        assertEquals(RouteReadiness.CANDIDATE, turnip.readiness)
        assertEquals(RouteReadiness.BLOCKED, panvk.readiness)
        assertEquals(GraphicsRouteKind.TURNIP, plan.recommended)
    }

    @Test
    fun `midgard is blocked for panvk`() {
        val profile = maliProfile { it.replace("device.name=Mali-G72", "device.name=Mali-T880") }
        val panvk = AdaptiveGraphicsRouter.plan(profile).routes.first { it.kind == GraphicsRouteKind.PANVK_KBASE }

        assertEquals(RouteReadiness.BLOCKED, panvk.readiness)
        assertTrue(panvk.blockers.any { it.contains("Midgard") })
    }

    @Test
    fun `stable system vulkan baseline is always offered`() {
        val baseline = AdaptiveGraphicsRouter.plan(maliProfile())
            .routes.first { it.kind == GraphicsRouteKind.SYSTEM_VULKAN }

        assertEquals(RouteReadiness.BASELINE, baseline.readiness)
    }
}

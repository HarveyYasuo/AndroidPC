package com.harvey.pcruntimeparaandroid.data.telemetry

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test

class TelemetryTransportTest {
    @Test
    fun `no telemetry network transport is enabled in 0_7_8`() = runBlocking {
        assertFalse(TelemetrySink.UPLOAD_ENABLED)
        assertFalse(TelemetrySink.send(emptyList()))
    }
}

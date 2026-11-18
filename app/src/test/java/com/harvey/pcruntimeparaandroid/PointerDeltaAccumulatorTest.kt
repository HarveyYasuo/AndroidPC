package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import org.junit.Assert.assertEquals
import org.junit.Test

class PointerDeltaAccumulatorTest {
    @Test fun fractionalMovesAccumulate() {
        val a = PointerDeltaAccumulator()
        repeat(3) { assertEquals(0 to 0, a.accumulate(0.25f, 0.25f)) }
        assertEquals(1 to 1, a.accumulate(0.25f, 0.25f))
    }

    @Test fun resetClearsPreviousGesture() {
        val a = PointerDeltaAccumulator()
        a.accumulate(0.75f, -0.75f)
        a.reset()
        assertEquals(0 to 0, a.accumulate(0.4f, -0.4f))
        assertEquals(1 to -1, a.accumulate(0.6f, -0.6f))
    }

    @Test fun oppositeDirectionsCancel() {
        val a = PointerDeltaAccumulator()
        assertEquals(0 to 0, a.accumulate(0.4f, -0.4f))
        assertEquals(0 to 0, a.accumulate(-0.4f, 0.4f))
        assertEquals(1 to -1, a.accumulate(1f, -1f))
    }

    @Test fun invalidSamplesAreIgnored() {
        val a = PointerDeltaAccumulator()
        assertEquals(0 to 0, a.accumulate(Float.NaN, 5f))
        assertEquals(0 to 0, a.accumulate(Float.POSITIVE_INFINITY, 5f))
        assertEquals(1 to 2, a.accumulate(1f, 2f))
    }
}

package com.harvey.pcruntimeparaandroid.data.display

/**
 * Carries subpixel mouse movement between touch events within one gesture.
 * Use one instance per gesture, or call reset() at ACTION_DOWN.
 */
class PointerDeltaAccumulator {
    private var fractionalX = 0f
    private var fractionalY = 0f

    fun reset() {
        fractionalX = 0f
        fractionalY = 0f
    }

    fun accumulate(dx: Float, dy: Float): Pair<Int, Int> {
        if (!dx.isFinite() || !dy.isFinite()) return 0 to 0
        val x = fractionalX + dx
        val y = fractionalY + dy
        val wholeX = x.toInt()
        val wholeY = y.toInt()
        fractionalX = x - wholeX
        fractionalY = y - wholeY
        return wholeX to wholeY
    }
}

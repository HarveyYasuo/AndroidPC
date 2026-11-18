package com.harvey.pcruntimeparaandroid.data.display

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A physical X11 keycode and whether Shift is required to produce the symbol. */
internal data class X11TextKeyStroke(
    val keycode: Int,
    val shift: Boolean,
)

/**
 * Resolve the two standard X11 key levels directly from GetKeyboardMapping.
 * Never guess an Android keycode or assume the user's Xvfb keyboard layout.
 */
internal object X11TextKeymap {
    fun decode(
        firstKeycode: Int,
        keycodeCount: Int,
        symbolsPerKeycode: Int,
        reply: ByteArray,
    ): Map<Long, X11TextKeyStroke> {
        if (symbolsPerKeycode <= 0 || keycodeCount <= 0) return emptyMap()
        val result = HashMap<Long, X11TextKeyStroke>()
        val buffer = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN)
        for (offset in 0 until keycodeCount) {
            for (level in 0 until minOf(2, symbolsPerKeycode)) {
                val position = (offset.toLong() * symbolsPerKeycode + level) * 4L
                if (position + 4L > reply.size || position < 0L) break
                val symbol = buffer.getInt(position.toInt()).toLong() and 0xffffffffL
                if (symbol != 0L) {
                    result.putIfAbsent(
                        symbol,
                        X11TextKeyStroke(firstKeycode + offset, level == 1),
                    )
                }
            }
        }
        return result
    }

    /** Printable ASCII and characters in Latin-1 if provided by the X server. */
    fun keysym(char: Char): Long? = when {
        char == '\n' || char == '\r' -> 0xff0dL
        char == '\t' -> 0xff09L
        char.code in 0x20..0x7e -> char.code.toLong()
        char.code in 0xa0..0xff -> char.code.toLong()
        else -> null
    }
}

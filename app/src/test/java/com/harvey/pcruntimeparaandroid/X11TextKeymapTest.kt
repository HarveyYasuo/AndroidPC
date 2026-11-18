package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.display.X11TextKeymap
import com.harvey.pcruntimeparaandroid.data.display.X11TextKeyStroke
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class X11TextKeymapTest {
    @Test fun upperCaseUsesShiftLevel() {
        val raw = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt('a'.code)
            putInt('A'.code)
            putInt('1'.code)
            putInt('!'.code)
        }.array()
        val map = X11TextKeymap.decode(8, 2, 2, raw)
        assertEquals(X11TextKeyStroke(8, false), map['a'.code.toLong()])
        assertEquals(X11TextKeyStroke(8, true), map['A'.code.toLong()])
        assertEquals(X11TextKeyStroke(9, false), map['1'.code.toLong()])
        assertEquals(X11TextKeyStroke(9, true), map['!'.code.toLong()])
    }

    @Test fun unsupportedCharactersAreNotInvented() {
        assertNull(X11TextKeymap.keysym('漢'))
        assertEquals('ñ'.code.toLong(), X11TextKeymap.keysym('ñ'))
        assertEquals(0xff0dL, X11TextKeymap.keysym('\n'))
    }

    @Test fun incompleteKeyboardReplyDoesNotReadPastBuffer() {
        val raw = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt('a'.code).array()
        val map = X11TextKeymap.decode(8, 3, 2, raw)
        assertEquals(1, map.size)
    }
}

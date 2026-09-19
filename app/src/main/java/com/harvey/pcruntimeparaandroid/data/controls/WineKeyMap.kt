package com.harvey.pcruntimeparaandroid.data.controls

import android.view.KeyEvent

/**
 * Traducción de códigos Android (KeyEvent) a códigos de tecla de Wine/X11 (VK).
 * Se usa para mapear los controles virtuales y el teclado/gamepad físico a las
 * teclas que espera el juego dentro del prefix.
 */
object WineKeyMap {

    /** Etiqueta, KeyEvent de Android, VK de Wine. */
    val COMMON_KEYS: List<Triple<String, Int, Int>> = buildList {
        // Letras A-Z
        for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            val letter = ('A' + (code - KeyEvent.KEYCODE_A)).toString()
            add(Triple(letter, code, 'A'.code + (code - KeyEvent.KEYCODE_A)))
        }
        // Números 0-9
        for (i in 0..9) {
            add(Triple(i.toString(), KeyEvent.KEYCODE_0 + i, '0'.code + i))
        }
        // Fila de acciones
        add(Triple("Espacio", KeyEvent.KEYCODE_SPACE, 0x20))
        add(Triple("Entrar", KeyEvent.KEYCODE_ENTER, 0x0D))
        add(Triple("Escape", KeyEvent.KEYCODE_ESCAPE, 0x1B))
        add(Triple("Tab", KeyEvent.KEYCODE_TAB, 0x09))
        add(Triple("Shift Izq.", KeyEvent.KEYCODE_SHIFT_LEFT, 0xE1))
        add(Triple("Shift Der.", KeyEvent.KEYCODE_SHIFT_RIGHT, 0xE2))
        add(Triple("Ctrl Izq.", KeyEvent.KEYCODE_CTRL_LEFT, 0xE3))
        add(Triple("Alt Izq.", KeyEvent.KEYCODE_ALT_LEFT, 0xE4))
        add(Triple("Flecha arriba", KeyEvent.KEYCODE_DPAD_UP, 0x26))
        add(Triple("Flecha abajo", KeyEvent.KEYCODE_DPAD_DOWN, 0x28))
        add(Triple("Flecha izq.", KeyEvent.KEYCODE_DPAD_LEFT, 0x25))
        add(Triple("Flecha der.", KeyEvent.KEYCODE_DPAD_RIGHT, 0x27))
        add(Triple("Inicio", KeyEvent.KEYCODE_HOME, 0x24))
        add(Triple("Fin", KeyEvent.KEYCODE_MOVE_END, 0x23))
        add(Triple("Av Pág", KeyEvent.KEYCODE_PAGE_DOWN, 0x22))
        add(Triple("Re Pág", KeyEvent.KEYCODE_PAGE_UP, 0x21))
        for (i in 1..12) {
            add(Triple("F$i", KeyEvent.KEYCODE_F1 + (i - 1), 0x70 + (i - 1)))
        }
    }

    /** Devuelve el código Wine VK del [keyCode] de Android conocido, o -1. */
    fun vkFor(keyCode: Int): Int =
        COMMON_KEYS.firstOrNull { it.second == keyCode }?.third ?: -1

    /** Primera tecla de la lista (para macros y botones sencillos). */
    fun labelForVk(vk: Int): String =
        COMMON_KEYS.firstOrNull { it.third == vk }?.first ?: "Tecla $vk"

    /** Android key code para un VK dado. */
    fun keyCodeForVk(vk: Int): Int =
        COMMON_KEYS.firstOrNull { it.third == vk }?.second ?: 0
}
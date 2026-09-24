package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlPlacement
import com.harvey.pcruntimeparaandroid.data.controls.ControlZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Geometría del estilo «Bandas»: cada control debe caer en su zona y las bandas
 * deben medir lo que toca según la proporción del framebuffer.
 */
class ControlPlacementTest {

    /** A50 en horizontal (pantalla 20.8:9) con área de juego 4:3. */
    private val screen = 1560f / 720f
    private val viewport = 4f / 3f

    /** Ancho de banda esperado: (1 - (4:3)/(20.8:9)) / 2 ≈ 0.192 de la pantalla. */
    private val band = (1f - viewport / screen) / 2f

    @Test
    fun `la banda izquierda ocupa el borde izquierdo`() {
        val control = ControlBinding(zone = ControlZone.LEFT_BAND, x = 0.5f, y = 0.5f, size = 1f)
        val rect = ControlPlacement.place(control, screen, viewport)
        assertEquals(0f, rect.left, 0.005f)
        assertEquals(band, rect.right, 0.005f)
        // El control se centra dentro de la banda.
        assertEquals(band / 2f, (rect.left + rect.right) / 2f, 0.005f)
    }

    @Test
    fun `la banda derecha ocupa el borde derecho`() {
        val control = ControlBinding(zone = ControlZone.RIGHT_BAND, x = 0.5f, y = 0.5f, size = 1f)
        val rect = ControlPlacement.place(control, screen, viewport)
        assertEquals(1f - band, rect.left, 0.005f)
        assertEquals(1f, rect.right, 0.005f)
    }

    @Test
    fun `la banda derecha respeta la posicion horizontal dentro de la banda`() {
        val izquierda = ControlPlacement.place(
            ControlBinding(zone = ControlZone.RIGHT_BAND, x = 0.25f, y = 0.5f, size = 0.4f),
            screen,
            viewport,
        )
        val derecha = ControlPlacement.place(
            ControlBinding(zone = ControlZone.RIGHT_BAND, x = 0.75f, y = 0.5f, size = 0.4f),
            screen,
            viewport,
        )
        assertTrue(derecha.left > izquierda.right)
        assertEquals(0.4f * band, izquierda.width, 0.005f)
    }

    @Test
    fun `la barra inferior se centra y respeta ancho y alto`() {
        val barra = ControlBinding(
            zone = ControlZone.BOTTOM_BAR, x = 0.5f, y = 0.945f, size = 0.42f, sizeY = 0.085f,
        )
        val rect = ControlPlacement.place(barra, screen, viewport)
        assertEquals(0.42f, rect.width, 0.001f)
        assertEquals(0.085f, rect.height, 0.001f)
        assertEquals(0.5f, (rect.left + rect.right) / 2f, 0.001f)
        assertEquals(0.945f, (rect.top + rect.bottom) / 2f, 0.001f)
    }

    @Test
    fun `zona pantalla mantiene la semantica de los estilos superpuestos`() {
        val control = ControlBinding(zone = ControlZone.SCREEN, x = 0.5f, y = 0.5f, size = 0.4f)
        val rect = ControlPlacement.place(control, screen, viewport)
        assertEquals(0.5f, (rect.left + rect.right) / 2f, 0.001f)
        // El lado se mide sobre el lado corto (alto), como en Clásico/Carbón.
        assertEquals(0.4f / screen, rect.width, 0.001f)
        assertTrue(abs(rect.width - rect.height) < 0.001f)
    }

    @Test
    fun `con framebuffer panoramico las bandas son mas estrechas`() {
        val panorama = ControlPlacement.place(
            ControlBinding(zone = ControlZone.RIGHT_BAND, x = 1f, y = 0.5f, size = 1f),
            screen,
            16f / 9f,
        )
        val cuatroTres = ControlPlacement.place(
            ControlBinding(zone = ControlZone.RIGHT_BAND, x = 1f, y = 0.5f, size = 1f),
            screen,
            viewport,
        )
        // 16:9 deja menos banda que 4:3, así que empieza más a la derecha.
        assertTrue(panorama.left > cuatroTres.left)
        // Recortado al borde derecho de la pantalla (nunca se sale).
        assertEquals(1f, panorama.right, 0.005f)
        assertEquals(1f, cuatroTres.right, 0.005f)
    }

    @Test
    fun `pantalla ya del ratio del framebuffer - sin bandas`() {
        val cuadrado = ControlPlacement.place(
            ControlBinding(zone = ControlZone.LEFT_BAND, x = 1f, y = 0.5f, size = 1f),
            1f,
            4f / 3f,
        )
        // Sin bandas, la zona queda como un punto en el borde (no rompe ni sale de rango).
        assertTrue(cuadrado.left >= 0f && cuadrado.right <= 1f)
    }

    @Test
    fun `sin bandas reales se mantiene un ancho minimo utilizable`() {
        // Framebuffer con la misma proporción que la pantalla (recién cambiado a
        // «Bandas» sin reiniciar): los controles no deben colapsar a la nada.
        val derecha = ControlPlacement.place(
            ControlBinding(zone = ControlZone.RIGHT_BAND, x = 0.5f, y = 0.5f, size = 1f),
            2.17f,
            2.17f,
        )
        val izquierda = ControlPlacement.place(
            ControlBinding(zone = ControlZone.LEFT_BAND, x = 0.5f, y = 0.5f, size = 1f),
            2.17f,
            2.17f,
        )
        assertTrue(izquierda.width >= 0.12f)
        assertTrue(derecha.width >= 0.12f)
        assertTrue(derecha.left > 0.7f)
    }
}

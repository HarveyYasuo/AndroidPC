package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.controls.ControlPlacement
import com.harvey.pcruntimeparaandroid.data.controls.DefaultFramedLayout
import com.harvey.pcruntimeparaandroid.data.controls.ControlZone
import com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure geometry checks: controls must NEVER cover the render viewport. */
class FramedViewportTest {
    private fun overlap(a: com.harvey.pcruntimeparaandroid.data.controls.ControlRect,
                        b: com.harvey.pcruntimeparaandroid.data.controls.ControlRect): Boolean =
        a.left < b.right - 0.0001f && a.right > b.left + 0.0001f &&
            a.top < b.bottom - 0.0001f && a.bottom > b.top + 0.0001f

    @Test
    fun `all framed presets keep every default button outside the game`() {
        for (screenAspect in listOf(16f / 9f, 20f / 9f, 21f / 9f)) {
            for (style in listOf(ControlsStyle.CONSOLE, ControlsStyle.ARCADE, ControlsStyle.CINEMA)) {
                val frame = ControlPlacement.framedViewport(
                    screenAspect, 16f / 9f, style.framedHeightFraction!!,
                )
                assertTrue(frame.left > 0.05f && frame.right < 0.95f)
                assertTrue(frame.top > 0.05f && frame.bottom < 0.95f)
                assertEquals(16f / 9f, frame.width * screenAspect / frame.height, 0.0001f)
                for (control in DefaultFramedLayout.controls) {
                    assertTrue(control.zone != ControlZone.SCREEN)
                    val placed = ControlPlacement.placeOutsideFrame(control, screenAspect, frame)
                    assertTrue("Overlaps in ${style.name}: ${control.label}", !overlap(placed, frame))
                    assertTrue(placed.left >= 0f && placed.right <= 1f)
                    assertTrue(placed.top >= 0f && placed.bottom <= 1f)
                }
            }
        }
    }

    @Test
    fun `changing preset scales game without changing native resolution`() {
        val screen = 20f / 9f
        val aspect = 16f / 9f
        val cinema = ControlPlacement.framedViewport(screen, aspect, ControlsStyle.CINEMA.framedHeightFraction!!)
        val console = ControlPlacement.framedViewport(screen, aspect, ControlsStyle.CONSOLE.framedHeightFraction!!)
        val arcade = ControlPlacement.framedViewport(screen, aspect, ControlsStyle.ARCADE.framedHeightFraction!!)
        assertTrue(cinema.width > console.width && console.width > arcade.width)
        assertTrue(cinema.height > console.height && console.height > arcade.height)
    }

    @Test
    fun `old styles and old persisted values remain available`() {
        assertEquals(ControlsStyle.CLASSIC, ControlsStyle.from("CLASSIC"))
        assertEquals(ControlsStyle.CARBON, ControlsStyle.from("CARBON"))
        assertEquals(ControlsStyle.NEON, ControlsStyle.from("NEON"))
        assertEquals(ControlsStyle.BANDS, ControlsStyle.from("BANDS"))
        assertEquals(null, ControlsStyle.BANDS.framedHeightFraction)
        assertEquals(ControlsStyle.CONSOLE, ControlsStyle.from("CONSOLE"))
    }
}

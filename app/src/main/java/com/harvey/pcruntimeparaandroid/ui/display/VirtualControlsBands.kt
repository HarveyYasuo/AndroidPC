package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.display.X11Input

/**
 * Overlay de controles en **bandas laterales** (diseño «juego al centro»).
 *
 * El framebuffer tiene una proporción de juego (4:3 con este estilo), así que
 * `GameDisplay` dibuja el vídeo centrado y deja bandas negras a los lados: aquí
 * se colocan los controles **dentro de esas bandas**, sin tapar el juego.
 *
 * Es un estilo más (no sustituye a Clásico ni a Carbón mate). Usa un conjunto
 * fijo de controles pensado para este diseño: joystick + WASD (izquierda),
 * clics de ratón + touchpad (derecha), Space (abajo) y Esc/Enter (arriba).
 * PENDIENTE: hacerlo editable en el editor de controles (hoy ese editor aplica
 * a los estilos superpuestos).
 */

private const val VK_W = 0x57
private const val VK_A = 0x41
private const val VK_S = 0x53
private const val VK_D = 0x44
private const val VK_SPACE = 0x20
private const val VK_ESCAPE = 0x1B
private const val VK_RETURN = 0x0D

/** Cristal: relleno tenue + borde claro, como en la referencia. */
private val GlassFill = Color(0x1FFFFFFF)
private val GlassFillStrong = Color(0x33FFFFFF)
private val GlassBorder = Color(0x59FFFFFF)
private val GlassText = Color(0xE6FFFFFF)

@Composable
fun BandsControlsOverlay(
    input: X11Input,
    /** Proporción del framebuffer (ancho/alto): marca dónde empiezan las bandas. */
    framebufferAspect: Float,
    modifier: Modifier = Modifier,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar (se desactiva en Ajustes). */
    haptics: Boolean = true,
) {
    val haptic = LocalHapticFeedback.current
    fun buzz() {
        if (haptics) runCatching { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val screenW = maxWidth
        val screenH = maxHeight
        val screenRatio = screenW.value / screenH.value
        val ratio = if (framebufferAspect > 0f) framebufferAspect else screenRatio
        val viewW: Dp = if (screenRatio > ratio) screenH * ratio else screenW
        val bandW: Dp = ((screenW - viewW) / 2).coerceAtLeast(0.dp)

        // ---- medidas base -------------------------------------------------
        fun at(x: Dp, y: Dp, side: Dp) = Modifier.offset(x = x - side / 2, y = y - side / 2).size(side)

        val leftCx = bandW / 2
        val rightCx = screenW - bandW / 2
        val small = minOf(bandW * 0.44f, screenH * 0.075f).coerceAtLeast(34.dp)
        val wasd = minOf(bandW * 0.30f, screenH * 0.105f).coerceAtLeast(30.dp)
        val stick = minOf(bandW * 0.94f, screenH * 0.36f).coerceAtLeast(72.dp)
        val click = minOf(bandW * 0.42f, screenH * 0.15f).coerceAtLeast(40.dp)

        // ---- banda izquierda: Esc + WASD + joystick -----------------------
        GlassKeyButton("Esc", small, at(leftCx, screenH * 0.055f, small), input, VK_ESCAPE, ::buzz)
        GlassKeyButton("W", wasd, at(leftCx, screenH * 0.26f, wasd), input, VK_W, ::buzz)
        GlassKeyButton("A", wasd, at(leftCx - wasd * 1.12f, screenH * 0.26f + wasd * 1.16f, wasd), input, VK_A, ::buzz)
        GlassKeyButton("S", wasd, at(leftCx, screenH * 0.26f + wasd * 1.16f, wasd), input, VK_S, ::buzz)
        GlassKeyButton("D", wasd, at(leftCx + wasd * 1.12f, screenH * 0.26f + wasd * 1.16f, wasd), input, VK_D, ::buzz)
        GlassJoystick(modifier = at(leftCx, screenH * 0.73f, stick), input = input, cameraSensitivity = cameraSensitivity, onPress = ::buzz)

        // ---- banda derecha: Enter + clics + touchpad ----------------------
        GlassKeyButton("Enter", small, at(rightCx, screenH * 0.055f, small), input, VK_RETURN, ::buzz)
        GlassMouseButton("Click\nIzq.", click, at(rightCx - click * 0.58f, screenH * 0.22f, click), input, 1, ::buzz)
        GlassMouseButton("Click\nDer.", click, at(rightCx + click * 0.58f, screenH * 0.22f, click), input, 3, ::buzz)
        GlassTouchpad(
            modifier = Modifier
                .offset(x = screenW - bandW * 0.94f, y = screenH * 0.33f)
                .size(width = bandW * 0.88f, height = screenH * 0.50f),
            input = input,
            cameraSensitivity = cameraSensitivity,
        )

        // ---- barra inferior: Space ---------------------------------------
        GlassKeyButton(
            "Space",
            screenH * 0.085f,
            Modifier
                .offset(x = screenW / 2 - minOf(viewW * 0.24f, screenW * 0.20f), y = screenH * 0.90f)
                .size(width = minOf(viewW * 0.48f, screenW * 0.40f), height = screenH * 0.085f),
            input,
            VK_SPACE,
            ::buzz,
        )
    }
}

/** Botón de cristal que mantiene pulsada una tecla mientras se toca. */
@Composable
private fun GlassKeyButton(
    label: String,
    side: Dp,
    place: Modifier,
    input: X11Input,
    vk: Int,
    onPress: () -> Unit,
) {
    Box(
        modifier = place
            .clip(RoundedCornerShape(side * 0.22f))
            .background(GlassFill)
            .border(1.dp, GlassBorder, RoundedCornerShape(side * 0.22f))
            .pointerInput(vk) {
                detectTapGestures(
                    onPress = {
                        onPress()
                        Thread({ input.focusGameWindow() }, "xfocus").start()
                        input.key(vk, true)
                        tryAwaitRelease()
                        input.key(vk, false)
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = GlassText, fontSize = 14.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

/** Botón de cristal de ratón (izq./der.). */
@Composable
private fun GlassMouseButton(
    label: String,
    side: Dp,
    place: Modifier,
    input: X11Input,
    button: Int,
    onPress: () -> Unit,
) {
    Box(
        modifier = place
            .clip(RoundedCornerShape(side * 0.22f))
            .background(GlassFill)
            .border(1.dp, GlassBorder, RoundedCornerShape(side * 0.22f))
            .pointerInput(button) {
                detectTapGestures(
                    onPress = {
                        onPress()
                        Thread({ input.focusGameWindow() }, "xfocus").start()
                        input.button(button, true)
                        tryAwaitRelease()
                        input.button(button, false)
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = GlassText, fontSize = 12.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

/** Touchpad: arrastrar mueve el ratón en relativo; tocar sin arrastrar = clic izq. */
@Composable
private fun GlassTouchpad(
    modifier: Modifier,
    input: X11Input,
    cameraSensitivity: Float,
) {
    val shape = RoundedCornerShape(14.dp)
    val sensitivity = 1.6f * cameraSensitivity
    var last = Offset.Zero
    var down = Offset.Zero
    var moved = false

    Box(
        modifier = modifier
            .clip(shape)
            .background(GlassFillStrong)
            .border(1.dp, GlassBorder, shape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val first = awaitFirstDown()
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    last = first.position
                    down = first.position
                    moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.lastOrNull { it.pressed } ?: break
                        val position = change.position
                        if (!moved &&
                            (kotlin.math.abs(position.x - down.x) > 8f || kotlin.math.abs(position.y - down.y) > 8f)
                        ) {
                            moved = true
                            last = down
                        }
                        if (moved) {
                            val dx = ((position.x - last.x) * sensitivity).toInt()
                            val dy = ((position.y - last.y) * sensitivity).toInt()
                            if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                            last = position
                        }
                        change.consume()
                    }
                    if (!moved) {
                        input.button(1, true)
                        Thread.sleep(30)
                        input.button(1, false)
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // Punteado tenue para que se lea como superficie táctil.
            val step = size.minDimension / 7f
            var y = step
            while (y < size.height) {
                var x = step
                while (x < size.width) {
                    drawCircle(Color(0x14FFFFFF), radius = 1.6f, center = Offset(x, y))
                    x += step
                }
                y += step
            }
        }
        Text(
            "Touchpad",
            color = Color(0x99FFFFFF),
            fontSize = 11.sp,
            modifier = Modifier.offset(y = (-6).dp),
        )
    }
}

/** Joystick de cristal: mueve con WASD (o el ratón en modo relativo). */
@Composable
private fun GlassJoystick(
    modifier: Modifier,
    input: X11Input,
    cameraSensitivity: Float,
    onPress: () -> Unit,
) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(GlassFill)
            .border(1.dp, GlassBorder, CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    onPress()
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val r = size.width / 2f
                    var pressed = setOf<Int>()

                    fun apply(position: Offset) {
                        var nx = (position.x - cx) / r
                        var ny = (position.y - cy) / r
                        val length = kotlin.math.hypot(nx, ny)
                        if (length > 1f) {
                            nx /= length
                            ny /= length
                        }
                        knob = Offset(nx * r * 0.32f, ny * r * 0.32f)
                        val deadZone = 0.35f
                        val want = buildSet {
                            if (nx < -deadZone || nx > deadZone) add(if (nx > 0) VK_D else VK_A)
                            if (ny < -deadZone || ny > deadZone) add(if (ny > 0) VK_S else VK_W)
                        }
                        (pressed - want).forEach { input.key(it, false) }
                        (want - pressed).forEach { input.key(it, true) }
                        pressed = want
                    }

                    apply(down.position)
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.all { !it.pressed }) break
                        event.changes.lastOrNull { it.pressed }?.let { apply(it.position) }
                    }
                    pressed.forEach { input.key(it, false) }
                    knob = Offset.Zero
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(Color(0x22FFFFFF), radius = r * 0.98f, center = center)
            drawCircle(
                Color(0x40FFFFFF),
                radius = r * 0.34f,
                center = Offset(center.x + knob.x, center.y + knob.y),
            )
        }
    }
}

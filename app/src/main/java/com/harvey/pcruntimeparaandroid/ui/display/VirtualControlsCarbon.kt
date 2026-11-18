package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_LEFT
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_RIGHT
import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlKind
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.JoystickMode
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import kotlinx.coroutines.launch

/**
 * Overlay alternativo de controles virtuales con el estilo **mate carbón** del
 * mando de referencia (pozos, botones abovedados y cruceta). Es **solo visual**:
 * usa exactamente los mismos [ControlBinding] y las mismas llamadas a [X11Input]
 * que el overlay clásico, de modo que el mapeo y el comportamiento no cambian.
 *
 * Se elige en Ajustes → Apariencia → "Estilo de controles en juego".
 */

private const val VK_LEFT = 0x25
private const val VK_UP = 0x26
private const val VK_RIGHT = 0x27
private const val VK_DOWN = 0x28
private const val VK_W = 0x57
private const val VK_A = 0x41
private const val VK_S = 0x53
private const val VK_D = 0x44
private const val VK_SPACE = 0x20
private const val VK_RETURN = 0x0D
private const val VK_ESCAPE = 0x1B
private const val VK_SHIFT = 0x10

private val CarbonWellOuter = Color(0xFF09090C)
private val CarbonFaceStart = Color(0xFF2C2C31)
private val CarbonFaceEnd = Color(0xFF161619)
private val CarbonPressStart = Color(0xFF141416)
private val CarbonPressEnd = Color(0xFF222226)
private val CarbonLetterActive = Color(0xFFE4E4E7)
private val CarbonLetterPressed = Color(0xFF8E8E93)
private val CarbonHighlight = Color(0xFF383840)

@Composable
fun CarbonControlsOverlay(
    layout: ControlLayout,
    input: X11Input,
    modifier: Modifier = Modifier,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar los botones (se puede desactivar en Ajustes). */
    haptics: Boolean = true,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val w = maxWidth
        val h = maxHeight
        val unit = minOf(w, h)
        layout.controls.forEach { c ->
            val side = unit * c.size
            val place = Modifier
                .offset(x = w * c.x - side / 2, y = h * c.y - side / 2)
                .size(side)
            when (c.kind) {
                ControlKind.BUTTON, ControlKind.MACRO, ControlKind.GESTURE ->
                    CarbonActionButton(c, input, place, haptics)
                ControlKind.DPAD -> CarbonDpad(c, input, place)
                ControlKind.JOYSTICK -> CarbonJoystick(c, input, place, cameraSensitivity)
                ControlKind.MOUSE -> CarbonMouseArea(c, input, place)
                ControlKind.TOUCHPAD -> CarbonTouchpad(c, input, place, cameraSensitivity)
            }
        }
    }
}

/** Botón circular mate con pozo, cara abovedada y hundimiento al pulsar. */
@Composable
private fun CarbonActionButton(c: ControlBinding, input: X11Input, place: Modifier, haptics: Boolean = true) {
    var pressed by remember { mutableStateOf(false) }
    val keys = if (c.keys.isNotEmpty()) c.keys else listOf(carbonDefaultVk(c.label))
    val haptic = LocalHapticFeedback.current
    Box(
        modifier = place.pointerInput(c.id) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    if (haptics) {
                        runCatching { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                    }
                    keys.forEach { carbonSendCode(input, it, true) }
                    tryAwaitRelease()
                    keys.forEach { carbonSendCode(input, it, false) }
                    pressed = false
                },
            )
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(CarbonWellOuter, radius = r, center = center)
            drawCircle(
                brush = if (pressed) {
                    Brush.radialGradient(
                        colors = listOf(CarbonPressStart, CarbonPressEnd),
                        center = center,
                        radius = r,
                    )
                } else {
                    Brush.radialGradient(
                        colors = listOf(CarbonFaceStart, CarbonFaceEnd),
                        center = Offset(center.x - r * 0.18f, center.y - r * 0.24f),
                        radius = r * 1.6f,
                    )
                },
                radius = r * 0.86f,
                center = center,
            )
            drawCircle(
                color = CarbonHighlight.copy(alpha = if (pressed) 0.25f else 0.6f),
                radius = r * 0.86f,
                center = center,
                style = Stroke(width = r * 0.05f),
            )
        }
        Text(
            text = c.label,
            color = if (pressed) CarbonLetterPressed else CarbonLetterActive,
            fontWeight = FontWeight.Bold,
            fontSize = (c.size * 40f).coerceIn(11f, 30f).sp,
        )
    }
}

/** Cruceta con pozo circular; misma detección de 4 zonas que el estilo clásico. */
@Composable
private fun CarbonDpad(c: ControlBinding, input: X11Input, place: Modifier) {
    val keys = if (c.keys.size >= 4) c.keys else listOf(VK_LEFT, VK_UP, VK_RIGHT, VK_DOWN)
    var pressedDir by remember { mutableStateOf(-1) }
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                fun dirOf(o: Offset): Int {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val dx = o.x - cx
                    val dy = o.y - cy
                    return if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        if (dx > 0) 2 else 0
                    } else {
                        if (dy < 0) 1 else 3
                    }
                }
                var dir = dirOf(down.position)
                pressedDir = dir
                input.key(keys[dir], true)
                while (true) {
                    val ev = awaitPointerEvent()
                    if (ev.changes.all { !it.pressed }) break
                    val p = ev.changes.lastOrNull { it.pressed }?.position ?: continue
                    val nd = dirOf(p)
                    if (nd != dir) {
                        input.key(keys[dir], false)
                        input.key(keys[nd], true)
                        dir = nd
                        pressedDir = nd
                    }
                }
                input.key(keys[dir], false)
                pressedDir = -1
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(CarbonWellOuter, radius = r, center = center)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF1A1A1E), Color(0xFF0B0B0E)),
                    center = center,
                    radius = r,
                ),
                radius = r * 0.94f,
                center = center,
            )
            val arm = r * 0.30f
            val len = r * 0.90f
            val active = Color(0xFF33333A)
            val idle = Color(0xFF242428)
            drawRoundRect(
                color = if (pressedDir == 1 || pressedDir == 3) active else idle,
                topLeft = Offset(center.x - arm / 2f, center.y - len),
                size = Size(arm, len * 2f),
                cornerRadius = CornerRadius(arm * 0.5f, arm * 0.5f),
            )
            drawRoundRect(
                color = if (pressedDir == 0 || pressedDir == 2) active else idle,
                topLeft = Offset(center.x - len, center.y - arm / 2f),
                size = Size(len * 2f, arm),
                cornerRadius = CornerRadius(arm * 0.5f, arm * 0.5f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF141417), Color(0xFF222228)),
                    center = center,
                ),
                radius = arm * 0.42f,
                center = center,
            )
        }
    }
}

/** Stick analógico (MOVE → WASD; RELATIVE → ratón), con copa mate cóncava. */
@Composable
private fun CarbonJoystick(
    c: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = size.width / 2f
                var pressed = setOf<Int>()
                val joystickDelta = PointerDeltaAccumulator()

                fun apply(o: Offset) {
                    var nx = (o.x - cx) / r
                    var ny = (o.y - cy) / r
                    val len = kotlin.math.hypot(nx, ny)
                    if (len > 1f) {
                        nx /= len
                        ny /= len
                    }
                    knob = Offset(nx * r * 0.34f, ny * r * 0.34f)
                    if (c.joystickMode == JoystickMode.RELATIVE) {
                        val s = 12f * cameraSensitivity
                        val (dx, dy) = joystickDelta.accumulate(nx * s, ny * s)
                        if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                    } else {
                        val dz = 0.35f
                        val want = buildSet {
                            if (nx < -dz || nx > dz) add(if (nx > 0) VK_D else VK_A)
                            if (ny < -dz || ny > dz) add(if (ny > 0) VK_S else VK_W)
                        }
                        (pressed - want).forEach { input.key(it, false) }
                        (want - pressed).forEach { input.key(it, true) }
                        pressed = want
                    }
                }

                apply(down.position)
                while (true) {
                    val ev = awaitPointerEvent()
                    if (ev.changes.all { !it.pressed }) break
                    ev.changes.lastOrNull { it.pressed }?.let { apply(it.position) }
                }
                pressed.forEach { input.key(it, false) }
                knob = Offset.Zero
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(CarbonWellOuter, radius = r, center = center)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF202026), Color(0xFF0B0B0E)),
                    center = center,
                    radius = r,
                ),
                radius = r * 0.94f,
                center = center,
            )
            val capR = r * 0.72f
            val capCenter = center + knob
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2E2E34), Color(0xFF18181C)),
                    center = Offset(capCenter.x - capR * 0.25f, capCenter.y - capR * 0.3f),
                    radius = capR * 1.6f,
                ),
                radius = capR,
                center = capCenter,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF0F0F12), Color(0xFF1E1E23)),
                    center = Offset(capCenter.x - capR * 0.2f, capCenter.y - capR * 0.2f),
                    radius = capR,
                ),
                radius = capR * 0.66f,
                center = capCenter,
            )
        }
    }
}

/** Área de ratón absoluta con aspecto de pequeña tecla carbón. */
@Composable
private fun CarbonMouseArea(c: ControlBinding, input: X11Input, place: Modifier) {
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                input.moveAbs(down.position.x.toInt(), down.position.y.toInt())
                while (true) {
                    val ev = awaitPointerEvent()
                    if (ev.changes.all { !it.pressed }) break
                    ev.changes.lastOrNull { it.pressed }?.let {
                        input.moveAbs(it.position.x.toInt(), it.position.y.toInt())
                    }
                }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(CarbonWellOuter, radius = r, center = center)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2C2C31), Color(0xFF161619)),
                    center = Offset(center.x - r * 0.18f, center.y - r * 0.24f),
                    radius = r * 1.4f,
                ),
                radius = r * 0.84f,
                center = center,
            )
        }
        Text("🖱", color = CarbonLetterActive, fontSize = 16.sp)
    }
}

/** Touchpad relativo con acabado carbón: arrastrar mueve la cámara; tocar = clic izq. */
@Composable
private fun CarbonTouchpad(c: ControlBinding, input: X11Input, place: Modifier, cameraSensitivity: Float) {
    val sensitivity = 1.6f * cameraSensitivity
    val clickScope = rememberCoroutineScope()
    var last = Offset.Zero
    var down = Offset.Zero
    var moved = false
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val first = awaitFirstDown()
                val touchDelta = PointerDeltaAccumulator()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                last = first.position
                down = first.position
                moved = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val change = ev.changes.lastOrNull { it.pressed } ?: break
                    val position = change.position
                    if (!moved &&
                        (kotlin.math.abs(position.x - down.x) > 8f || kotlin.math.abs(position.y - down.y) > 8f)
                    ) {
                        moved = true
                        last = down
                    }
                    if (moved) {
                        val (dx, dy) = touchDelta.accumulate(
                            (position.x - last.x) * sensitivity,
                            (position.y - last.y) * sensitivity,
                        )
                        if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                        last = position
                    }
                    change.consume()
                }
                if (!moved) {
                    clickScope.launch {
                        input.button(1, true)
                        try {
                            kotlinx.coroutines.delay(30)
                        } finally {
                            input.button(1, false)
                        }
                    }
                }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(CarbonWellOuter, radius = r, center = center)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2C2C31), Color(0xFF161619)),
                    center = Offset(center.x - r * 0.18f, center.y - r * 0.24f),
                    radius = r * 1.4f,
                ),
                radius = r * 0.86f,
                center = center,
            )
        }
        Text("▤", color = CarbonLetterActive, fontSize = 16.sp)
    }
}

private fun carbonSendCode(input: X11Input, code: Int, down: Boolean) {
    when (code) {
        CONTROL_MOUSE_LEFT -> input.button(1, down)
        CONTROL_MOUSE_RIGHT -> input.button(3, down)
        else -> input.key(code, down)
    }
}

private fun carbonDefaultVk(label: String): Int = when (label) {
    "×", "X", "A" -> VK_SPACE
    "○", "O", "B" -> VK_ESCAPE
    "△", "T", "Y" -> VK_RETURN
    "□", "S" -> VK_SHIFT
    else -> VK_SPACE
}

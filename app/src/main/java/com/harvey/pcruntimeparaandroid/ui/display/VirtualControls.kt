package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_LEFT
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_RIGHT
import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlKind
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.JoystickMode
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input

/** VK de Windows usados por defecto. */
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

/**
 * Overlay de controles virtuales sobre el juego. Dibuja los controles del
 * perfil ([ControlLayout]) y traduce los toques a eventos X (teclas/ratón) vía
 * [X11Input].
 */
@Composable
fun VirtualControlsOverlay(
    layout: ControlLayout,
    input: X11Input,
    modifier: Modifier = Modifier,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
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
                    ActionButton(c, input, place)
                ControlKind.DPAD -> DpadControl(c, input, place)
                ControlKind.JOYSTICK -> JoystickControl(c, input, place, cameraSensitivity)
                ControlKind.MOUSE, ControlKind.TOUCHPAD -> MouseArea(c, input, place)
            }
        }
    }
}

@Composable
private fun ActionButton(c: ControlBinding, input: X11Input, place: Modifier) {
    var pressed by remember { mutableStateOf(false) }
    val keys = if (c.keys.isNotEmpty()) c.keys else listOf(defaultVk(c.label))
    Box(
        modifier = place
            .clip(CircleShape)
            .background(
                if (pressed) Color(0xCC22C55E) else Color(0x55FFFFFF)
            )
            .pointerInput(c.id) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        Thread({ input.focusGameWindow() }, "xfocus").start()
                        keys.forEach { sendCode(input, it, true) }
                        tryAwaitRelease()
                        keys.forEach { sendCode(input, it, false) }
                        pressed = false
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = c.label,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (c.size * 46f).coerceIn(11f, 34f).sp,
        )
    }
}

/** Cruz de dirección: 4 zonas (izq/arriba/der/abajo) según dónde se toque. */
@Composable
private fun DpadControl(c: ControlBinding, input: X11Input, place: Modifier) {
    val keys = if (c.keys.size >= 4) c.keys
    else listOf(VK_LEFT, VK_UP, VK_RIGHT, VK_DOWN)
    var pressedDir by remember { mutableStateOf(-1) }
    Box(
        modifier = place
            .clip(CircleShape)
            .background(Color(0x44000000))
            .pointerInput(c.id) {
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
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = size.minDimension / 2f
            drawCircle(Color(0x88FFFFFF), radius = r, style = Stroke(2f))
            val d = r * 0.5f
            val s = r * 0.26f
            val normal = Color(0xCCFFFFFF)
            val active = Color(0xFF22C55E)
            fun tri(x: Float, y: Float, dir: Int, col: Color) {
                val p = Path()
                when (dir) {
                    0 -> {
                        p.moveTo(x - s, y); p.lineTo(x + s * 0.4f, y - s)
                        p.lineTo(x + s * 0.4f, y + s)
                    }
                    1 -> {
                        p.moveTo(x, y - s); p.lineTo(x - s, y + s * 0.4f)
                        p.lineTo(x + s, y + s * 0.4f)
                    }
                    2 -> {
                        p.moveTo(x + s, y); p.lineTo(x - s * 0.4f, y - s)
                        p.lineTo(x - s * 0.4f, y + s)
                    }
                    else -> {
                        p.moveTo(x, y + s); p.lineTo(x - s, y - s * 0.4f)
                        p.lineTo(x + s, y - s * 0.4f)
                    }
                }
                p.close()
                drawPath(p, col)
            }
            tri(cx - d, cy, 0, if (pressedDir == 0) active else normal)
            tri(cx, cy - d, 1, if (pressedDir == 1) active else normal)
            tri(cx + d, cy, 2, if (pressedDir == 2) active else normal)
            tri(cx, cy + d, 3, if (pressedDir == 3) active else normal)
        }
    }
}

/** Joystick analógico: MOVE -> teclas (WASD); RELATIVE -> ratón. */
@Composable
private fun JoystickControl(
    c: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    val radius = 0.5f
    Box(
        modifier = place
            .clip(CircleShape)
            .background(Color(0x44000000))
            .pointerInput(c.id) {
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
                        if (len > 1f) { nx /= len; ny /= len }
                        knob = Offset(nx * r * 0.4f, ny * r * 0.4f)
                        if (c.joystickMode == JoystickMode.RELATIVE) {
                            val s = 12f * cameraSensitivity
                            val (dx, dy) = joystickDelta.accumulate(nx * s, ny * s)
                            if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                        } else {
                            val dz = 0.35f
                            val want = buildSet {
                                if (nx < -dz || nx > dz) {
                                    add(if (nx > 0) VK_D else VK_A)
                                }
                                if (ny < -dz || ny > dz) {
                                    add(if (ny > 0) VK_S else VK_W)
                                }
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
            drawCircle(Color(0x88FFFFFF), radius = r, style = Stroke(2f))
            drawCircle(
                color = Color(0xAA22C55E),
                radius = r * 0.42f,
                center = center + knob,
            )
        }
    }
}

/** Área que mueve el puntero de forma absoluta (ratón). */
@Composable
private fun MouseArea(c: ControlBinding, input: X11Input, place: Modifier) {
    Box(
        modifier = place
            .clip(CircleShape)
            .background(Color(0x33000000))
            .pointerInput(c.id) {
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
    ) {
        Text("🖱", color = Color.White)
    }
}

/** Envía una tecla VK o una acción de ratón (códigos especiales negativos). */
private fun sendCode(input: X11Input, code: Int, down: Boolean) {
    when (code) {
        CONTROL_MOUSE_LEFT -> input.button(1, down)
        CONTROL_MOUSE_RIGHT -> input.button(3, down)
        else -> input.key(code, down)
    }
}

/** VK por defecto para un botón etiquetado △ ○ × □ (mapeo común). */
private fun defaultVk(label: String): Int = when (label) {
    "×", "X", "A" -> VK_SPACE
    "○", "O", "B" -> VK_ESCAPE
    "△", "T", "Y" -> VK_RETURN
    "□", "S" -> VK_SHIFT
    else -> VK_SPACE
}

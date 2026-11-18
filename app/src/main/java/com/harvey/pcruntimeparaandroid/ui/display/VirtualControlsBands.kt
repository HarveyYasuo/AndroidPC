package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_LEFT
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_RIGHT
import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlKind
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.ControlPlacement
import com.harvey.pcruntimeparaandroid.data.controls.JoystickMode
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import kotlinx.coroutines.launch

/**
 * Overlay del estilo **«Bandas»** (juego al centro), acabado «táctil» oscuro con
 * acentos cian (spec de referencia: botones slate con bisel interior, resalte cian
 * al pulsar, touchpad con malla de puntos y esquinas HUD, joystick con anillo,
 * muerto punteado y pomo con degradado).
 *
 * Los controles se colocan según la zona de cada uno ([ControlPlacement]) dentro
 * de las bandas laterales; el layout es el del perfil (editable en «Controles»).
 */

private const val VK_W = 0x57
private const val VK_A = 0x41
private const val VK_S = 0x53
private const val VK_D = 0x44
private const val VK_UP = 0x26
private const val VK_LEFT = 0x25
private const val VK_RIGHT = 0x27
private const val VK_DOWN = 0x28

// Paleta del spec.
private val TactileTop = Color(0x802D3748)
private val TactileBottom = Color(0xBF0F172A)
private val TactileBorder = Color(0x2EFFFFFF)
private val PressedTop = Color(0x8C0891B2)
private val PressedBottom = Color(0xB30E748C)
private val PressedBorder = Color(0xCC38BDF8)
private val TextLight = Color(0xFFF1F5F9)
private val Cyan = Color(0xFF38BDF8)
private val Slate = Color(0xFF94A3B8)
private val Amber = Color(0xFFF59E0B)
private val PadBackground = Color(0xFF0B0F19)
private val WellTop = Color(0xE6121A26)
private val WellBottom = Color(0xF20B0F19)

private fun tactileBrush(pressed: Boolean): Brush = Brush.verticalGradient(
    listOf(if (pressed) PressedTop else TactileTop, if (pressed) PressedBottom else TactileBottom),
)

private fun labelStyle(size: Int = 14) = TextStyle(
    color = TextLight,
    fontWeight = FontWeight.Bold,
    fontSize = size.sp,
    letterSpacing = 0.5.sp,
    shadow = Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 4f),
)

private fun captionStyle(color: Color, size: Int = 9) = TextStyle(
    color = color,
    fontWeight = FontWeight.Medium,
    fontSize = size.sp,
    letterSpacing = 1.sp,
)

@Composable
fun BandsControlsOverlay(
    layout: ControlLayout,
    input: X11Input,
    /** Framebuffer actual: define la proporción del área de juego y el mapeo absoluto. */
    config: DisplayConfig?,
    modifier: Modifier = Modifier,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar (se desactiva en Ajustes). */
    haptics: Boolean = true,
    /** When set, all controls are constrained to the outer black frame. */
    framedHeightFraction: Float? = null,
) {
    val haptic = LocalHapticFeedback.current
    fun buzz() {
        if (haptics) runCatching { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val screenW = maxWidth
        val screenH = maxHeight
        val screenAspect = screenW.value / screenH.value
        val viewportAspect = config?.let { it.width.toFloat() / it.height } ?: screenAspect
        val frame = framedHeightFraction?.let {
            ControlPlacement.framedViewport(screenAspect, viewportAspect, it)
        }

        layout.controls.forEach { control ->
            val rect = if (frame != null) {
                ControlPlacement.placeOutsideFrame(control, screenAspect, frame)
            } else ControlPlacement.place(control, screenAspect, viewportAspect)
            if (rect.width <= 0f || rect.height <= 0f) return@forEach
            val place = Modifier
                .offset(x = screenW * rect.left, y = screenH * rect.top)
                .size(width = screenW * rect.width, height = screenH * rect.height)
            when (control.kind) {
                ControlKind.BUTTON, ControlKind.MACRO, ControlKind.GESTURE ->
                    TactileButton(control, input, place, ::buzz)
                ControlKind.JOYSTICK ->
                    TactileJoystick(control, input, place, cameraSensitivity, ::buzz)
                ControlKind.TOUCHPAD ->
                    TactileTouchpad(control, input, place, cameraSensitivity, ::buzz)
                ControlKind.MOUSE ->
                    TactileMouseArea(control, input, place, config, ::buzz)
                ControlKind.DPAD ->
                    TactileDpad(control, input, place, ::buzz)
            }
        }
    }
}

/** Teclas efectivas de un control (por defecto, las de su etiqueta si es WASD). */
private fun keysOf(control: ControlBinding): List<Int> = when {
    control.keys.isNotEmpty() -> control.keys
    control.label.equals("W", true) -> listOf(VK_W)
    control.label.equals("A", true) -> listOf(VK_A)
    control.label.equals("S", true) -> listOf(VK_S)
    control.label.equals("D", true) -> listOf(VK_D)
    else -> emptyList()
}

private fun press(input: X11Input, key: Int, down: Boolean) {
    when (key) {
        CONTROL_MOUSE_LEFT -> input.button(1, down)
        CONTROL_MOUSE_RIGHT -> input.button(3, down)
        else -> input.key(key, down)
    }
}

@Composable
private fun Bezel(colorTop: Color, colorBottom: Color) {
    Canvas(Modifier.fillMaxSize()) {
        val inset = 1.5f
        drawLine(
            color = colorTop,
            start = Offset(inset, inset),
            end = Offset(size.width - inset, inset),
            strokeWidth = 1.5f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = colorBottom,
            start = Offset(inset, size.height - 1.5f),
            end = Offset(size.width - inset, size.height - 1.5f),
            strokeWidth = 3f,
            cap = StrokeCap.Round,
        )
    }
}

/** Botón táctil: slate con bisel; al pulsar, cian con borde resaltado y escala. */
@Composable
private fun TactileButton(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    onPress: () -> Unit,
) {
    val keys = keysOf(control)
    var pressed by remember { mutableStateOf(false) }
    val isBar = control.sizeY != null
    val isLeftClick = CONTROL_MOUSE_LEFT in keys
    val isRightClick = CONTROL_MOUSE_RIGHT in keys

    BoxWithConstraints(place) {
        val side = minOf(maxWidth, maxHeight)
        val isWide = maxWidth > maxHeight * 2.2f
        val shape = RoundedCornerShape(side * if (isBar) 0.5f else 0.28f)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val scale = if (pressed) 0.97f else 1f
                    scaleX = scale
                    scaleY = scale
                }
                .clip(shape)
                .background(tactileBrush(pressed), shape)
                .border(1.dp, if (pressed) PressedBorder else TactileBorder, shape)
                .pointerInput(control.id) {
                    detectTapGestures(
                        onPress = {
                            pressed = true
                            onPress()
                            Thread({ input.focusGameWindow() }, "xfocus").start()
                            keys.forEach { press(input, it, true) }
                            tryAwaitRelease()
                            keys.forEach { press(input, it, false) }
                            pressed = false
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Bezel(Color(0x4DFFFFFF), Color(0x8C000000))
            when {
                // Barra ancha: mostrar la tecla que configuró el usuario,
                // no un código hexadecimal ni una acción específica del juego.
                isBar && isWide -> Text(
                    text = "⎵  " + control.label.ifBlank { "Espacio" },
                    style = labelStyle(12),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                // Clics de ratón: etiqueta + subtítulo del spec.
                isLeftClick || isRightClick -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        control.label,
                        style = labelStyle(10),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (isLeftClick) "Ataque" else "Acción",
                        style = captionStyle(if (isLeftClick) Cyan else Amber, 8),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                else -> Text(control.label, style = labelStyle(14), textAlign = TextAlign.Center)
            }
        }
    }
}

/** Cruz de dirección táctil (4 teclas). */
@Composable
private fun TactileDpad(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    onPress: () -> Unit,
) {
    val keys = if (control.keys.size >= 4) control.keys else listOf(VK_LEFT, VK_UP, VK_RIGHT, VK_DOWN)
    fun side(vk: Int) = ControlBinding(
        kind = ControlKind.BUTTON,
        id = "${control.id}-$vk",
        label = when (vk) {
            VK_UP -> "▲"
            VK_DOWN -> "▼"
            VK_LEFT -> "◀"
            else -> "▶"
        },
        sizeY = 0.5f,
        keys = listOf(vk),
    )
    Box(place) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val half = maxWidth / 2
            val halfH = maxHeight / 2
            TactileButton(side(keys[1]), input, Modifier.offset(x = half / 2, y = 0.dp).size(half, halfH), onPress)
            TactileButton(side(keys[0]), input, Modifier.offset(x = 0.dp, y = halfH / 2).size(half, halfH), onPress)
            TactileButton(side(keys[2]), input, Modifier.offset(x = half, y = halfH / 2).size(half, halfH), onPress)
            TactileButton(side(keys[3]), input, Modifier.offset(x = half / 2, y = halfH).size(half, halfH), onPress)
        }
    }
}

/** Joystick: anillo, marcas cardinales, muerto punteado y pomo con degradado. */
@Composable
private fun TactileJoystick(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
    onPress: () -> Unit,
) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier = place
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(listOf(WellTop, WellBottom)),
                CircleShape,
            )
            .border(1.dp, Color(0x99718096), CircleShape)
            .pointerInput(control.id) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    onPress()
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val r = size.width / 2f
                    var pressedKeys = setOf<Int>()
                    val joystickDelta = PointerDeltaAccumulator()

                    fun apply(position: Offset) {
                        var nx = (position.x - cx) / r
                        var ny = (position.y - cy) / r
                        val length = kotlin.math.hypot(nx, ny)
                        if (length > 1f) {
                            nx /= length
                            ny /= length
                        }
                        knob = Offset(nx * r * 0.34f, ny * r * 0.34f)
                        if (control.joystickMode == JoystickMode.RELATIVE) {
                            val scale = 12f * cameraSensitivity
                            val (dx, dy) = joystickDelta.accumulate(nx * scale, ny * scale)
                            if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                        } else {
                            val deadZone = 0.35f
                            val want = buildSet {
                                if (nx < -deadZone || nx > deadZone) add(if (nx > 0) VK_D else VK_A)
                                if (ny < -deadZone || ny > deadZone) add(if (ny > 0) VK_S else VK_W)
                            }
                            (pressedKeys - want).forEach { input.key(it, false) }
                            (want - pressedKeys).forEach { input.key(it, true) }
                            pressedKeys = want
                        }
                    }

                    apply(down.position)
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.all { !it.pressed }) break
                        event.changes.lastOrNull { it.pressed }?.let { apply(it.position) }
                    }
                    pressedKeys.forEach { input.key(it, false) }
                    knob = Offset.Zero
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            // Muerto punteado (cian) y marcas cardinales.
            drawCircle(
                color = Cyan.copy(alpha = 0.30f),
                radius = r * 0.45f,
                center = center,
                style = Stroke(width = 1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 8f))),
            )
            val markOffset = r * 0.82f
            listOf(
                Offset(center.x, center.y - markOffset),
                Offset(center.x, center.y + markOffset),
                Offset(center.x - markOffset, center.y),
                Offset(center.x + markOffset, center.y),
            ).forEach { drawCircle(Slate.copy(alpha = 0.7f), radius = 2f, center = it) }
            // Pomo con degradado radial y anillo interior.
            val knobCenter = Offset(center.x + knob.x, center.y + knob.y)
            val knobRadius = r * 0.46f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2A3447), Color(0xFF151D2A), Color(0xFF080C14)),
                    center = Offset(knobCenter.x - knobRadius * 0.3f, knobCenter.y - knobRadius * 0.35f),
                    radius = knobRadius * 1.6f,
                ),
                radius = knobRadius,
                center = knobCenter,
            )
            drawCircle(
                color = Color(0x3DFFFFFF),
                radius = knobRadius,
                center = knobCenter,
                style = Stroke(width = 1.5f),
            )
            drawCircle(
                color = Color(0x66121827),
                radius = knobRadius * 0.55f,
                center = knobCenter,
                style = Stroke(width = 2f),
            )
            drawCircle(Color(0xFF0B0F19), radius = knobRadius * 0.16f, center = knobCenter)
        }
    }
}

/** Touchpad: malla de puntos, esquinas HUD y etiqueta central. */
@Composable
private fun TactileTouchpad(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
    onPress: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val sensitivity = 1.6f * cameraSensitivity
    val clickScope = rememberCoroutineScope()
    var last = Offset.Zero
    var down = Offset.Zero
    var moved = false

    Box(
        modifier = place
            .clip(shape)
            .background(PadBackground.copy(alpha = (0.75f + control.opacity * 0.35f).coerceIn(0.75f, 1f)), shape)
            .border(1.dp, Color(0xCC334155), shape)
            .pointerInput(control.id) {
                awaitEachGesture {
                    val first = awaitFirstDown()
                    val touchDelta = PointerDeltaAccumulator()
                    onPress()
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
            // Malla de puntos (equivalente al patrón CSS de 8 px).
            val step = 10f
            val dot = Color(0x1FFFFFFF)
            var y = step / 2f
            while (y < size.height) {
                var x = step / 2f
                while (x < size.width) {
                    drawCircle(dot, radius = 1.1f, center = Offset(x, y))
                    x += step
                }
                y += step
            }
            // Esquinas HUD cian.
            val arm = size.minDimension * 0.10f
            val pad = 8f
            val hud = Cyan.copy(alpha = 0.5f)
            listOf(
                Offset(pad, pad) to Offset(1f, 1f),
                Offset(size.width - pad, pad) to Offset(-1f, 1f),
                Offset(pad, size.height - pad) to Offset(1f, -1f),
                Offset(size.width - pad, size.height - pad) to Offset(-1f, -1f),
            ).forEach { (corner, dir) ->
                drawLine(hud, corner, Offset(corner.x + arm * dir.x, corner.y), strokeWidth = 2f, cap = StrokeCap.Round)
                drawLine(hud, corner, Offset(corner.x, corner.y + arm * dir.y), strokeWidth = 2f, cap = StrokeCap.Round)
            }
        }
        Text(
            "TOUCHPAD (Pointer Delta)",
            style = captionStyle(Slate, 9),
            modifier = Modifier
                .background(Color(0x99151E2B), RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** Área de ratón absoluto: la posición del dedo dentro del área mapea a la pantalla. */
@Composable
private fun TactileMouseArea(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    config: DisplayConfig?,
    onPress: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val clickScope = rememberCoroutineScope()
    Box(
        modifier = place
            .clip(shape)
            .background(PadBackground.copy(alpha = 0.85f), shape)
            .border(1.dp, Color(0xCC334155), shape)
            .pointerInput(control.id) {
                var dragged = false
                awaitEachGesture {
                    val first = awaitFirstDown()
                    onPress()
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    dragged = false

                    fun move(position: Offset) {
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        val height = size.height.toFloat().coerceAtLeast(1f)
                        val nx = (position.x / width).coerceIn(0f, 1f)
                        val ny = (position.y / height).coerceIn(0f, 1f)
                        if (config != null) {
                            input.moveAbs((nx * config.width).toInt(), (ny * config.height).toInt())
                        }
                    }

                    move(first.position)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.lastOrNull { it.pressed } ?: break
                        dragged = true
                        move(change.position)
                        change.consume()
                    }
                    if (!dragged) {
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
        Text(control.label, style = captionStyle(Slate, 10))
    }
}

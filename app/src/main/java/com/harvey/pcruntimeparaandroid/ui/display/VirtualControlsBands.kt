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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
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
import com.harvey.pcruntimeparaandroid.data.display.X11Input

/**
 * Overlay del estilo **«Bandas»** (juego al centro).
 *
 * En este estilo el framebuffer tiene una proporción de juego (4:3 o 16:9), así
 * que `GameDisplay` dibuja el vídeo centrado con bandas negras a los lados: aquí
 * se colocan los controles **dentro de las bandas**, según la zona de cada
 * control ([ControlPlacement]), sin tapar el juego.
 *
 * Es un estilo más: Clásico y Carbón mate siguen igual. El layout es el del
 * perfil activo (editable en «Controles»), y todos los controles se dibujan con
 * el acabado de cristal de este estilo.
 */

private const val VK_W = 0x57
private const val VK_A = 0x41
private const val VK_S = 0x53
private const val VK_D = 0x44
private const val VK_UP = 0x26
private const val VK_LEFT = 0x25
private const val VK_RIGHT = 0x27
private const val VK_DOWN = 0x28

private val GlassText = Color(0xF2FFFFFF)
private val GlassBorder = Color(0x73FFFFFF)

/** Relleno de cristal con degradado (más claro arriba), según la opacidad del control. */
private fun glassBrush(opacity: Float): Brush {
    val alpha = opacity.coerceIn(0.05f, 0.6f)
    return Brush.verticalGradient(
        listOf(
            Color(0xFFDCEBFA).copy(alpha = alpha),
            Color(0xFFFFFFFF).copy(alpha = alpha * 0.35f),
        ),
    )
}

/** Etiqueta con sombra suave: se lee bien sobre escenas claras u oscuras. */
private val glassTextStyle = TextStyle(
    color = GlassText,
    fontWeight = FontWeight.SemiBold,
    shadow = Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 4f),
)

@Composable
fun BandsControlsOverlay(
    layout: ControlLayout,
    input: X11Input,
    /** Framebuffer actual (define la proporción del área de juego y el mapeo absoluto). */
    config: DisplayConfig?,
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
        val screenAspect = screenW.value / screenH.value
        val viewportAspect = config?.let { it.width.toFloat() / it.height } ?: screenAspect

        layout.controls.forEach { control ->
            val rect = ControlPlacement.place(control, screenAspect, viewportAspect)
            if (rect.width <= 0f || rect.height <= 0f) return@forEach
            val place = Modifier
                .offset(x = screenW * rect.left, y = screenH * rect.top)
                .size(width = screenW * rect.width, height = screenH * rect.height)
            when (control.kind) {
                ControlKind.BUTTON, ControlKind.MACRO, ControlKind.GESTURE ->
                    GlassActionButton(control, input, place, ::buzz)
                ControlKind.JOYSTICK ->
                    GlassJoystick(control, input, place, cameraSensitivity, ::buzz)
                ControlKind.TOUCHPAD ->
                    GlassTouchpad(control, input, place, cameraSensitivity, ::buzz)
                ControlKind.MOUSE ->
                    GlassMouseArea(control, input, place, config, ::buzz)
                ControlKind.DPAD ->
                    GlassDpad(control, input, place, ::buzz)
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

/** Botón de cristal: mantiene pulsadas sus teclas (o clics de ratón) mientras se toca. */
@Composable
private fun GlassActionButton(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    onPress: () -> Unit,
) {
    val keys = keysOf(control)
    BoxWithConstraints(place) {
        val shape = RoundedCornerShape(minOf(maxWidth, maxHeight) * 0.30f)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(shape)
                .background(glassBrush(control.opacity), shape)
                .border(1.dp, GlassBorder, shape)
                .pointerInput(control.id) {
                    detectTapGestures(
                        onPress = {
                            onPress()
                            Thread({ input.focusGameWindow() }, "xfocus").start()
                            keys.forEach { press(input, it, true) }
                            tryAwaitRelease()
                            keys.forEach { press(input, it, false) }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                control.label,
                style = glassTextStyle,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Cruz de dirección en cristal (4 teclas). */
@Composable
private fun GlassDpad(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    onPress: () -> Unit,
) {
    val keys = if (control.keys.size >= 4) control.keys else listOf(VK_LEFT, VK_UP, VK_RIGHT, VK_DOWN)
    fun side(vk: Int) = ControlBinding(kind = ControlKind.BUTTON, id = "${control.id}-$vk", opacity = control.opacity, keys = listOf(vk))
    Box(place) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val half = maxWidth / 2
            val halfH = maxHeight / 2
            GlassActionButton(side(keys[1]), input, Modifier.offset(x = half / 2, y = 0.dp).size(half, halfH), onPress) // arriba
            GlassActionButton(side(keys[0]), input, Modifier.offset(x = 0.dp, y = halfH / 2).size(half, halfH), onPress) // izq.
            GlassActionButton(side(keys[2]), input, Modifier.offset(x = half, y = halfH / 2).size(half, halfH), onPress)   // der.
            GlassActionButton(side(keys[3]), input, Modifier.offset(x = half / 2, y = halfH).size(half, halfH), onPress)   // abajo
        }
    }
}

/** Joystick de cristal: MOVE → WASD; RELATIVE → ratón relativo. */
@Composable
private fun GlassJoystick(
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
            .background(glassBrush(control.opacity), CircleShape)
            .border(1.dp, GlassBorder, CircleShape)
            .pointerInput(control.id) {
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
                        if (control.joystickMode == JoystickMode.RELATIVE) {
                            val scale = 12f * cameraSensitivity
                            input.moveRel((nx * scale).toInt(), (ny * scale).toInt())
                        } else {
                            val deadZone = 0.35f
                            val want = buildSet {
                                if (nx < -deadZone || nx > deadZone) add(if (nx > 0) VK_D else VK_A)
                                if (ny < -deadZone || ny > deadZone) add(if (ny > 0) VK_S else VK_W)
                            }
                            (pressed - want).forEach { input.key(it, false) }
                            (want - pressed).forEach { input.key(it, true) }
                            pressed = want
                        }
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
                Color(0x59FFFFFF),
                radius = r * 0.32f,
                center = Offset(center.x + knob.x, center.y + knob.y),
            )
        }
    }
}

/** Touchpad: arrastrar mueve el ratón en relativo; tocar sin arrastrar = clic izq. */
@Composable
private fun GlassTouchpad(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
    onPress: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val sensitivity = 1.6f * cameraSensitivity
    var last = Offset.Zero
    var down = Offset.Zero
    var moved = false

    Box(
        modifier = place
            .clip(shape)
            .background(glassBrush(control.opacity), shape)
            .border(1.dp, GlassBorder, shape)
            .pointerInput(control.id) {
                awaitEachGesture {
                    val first = awaitFirstDown()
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
        Text(
            control.label,
            color = Color(0x99FFFFFF),
            fontSize = 11.sp,
            modifier = Modifier.offset(y = (-6).dp),
        )
    }
}

/** Área de ratón absoluto: la posición del dedo dentro del área mapea a la pantalla. */
@Composable
private fun GlassMouseArea(
    control: ControlBinding,
    input: X11Input,
    place: Modifier,
    config: DisplayConfig?,
    onPress: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = place
            .clip(shape)
            .background(glassBrush(control.opacity), shape)
            .border(1.dp, GlassBorder, shape)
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
                        input.button(1, true)
                        Thread.sleep(30)
                        input.button(1, false)
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text(
            control.label,
            color = Color(0x99FFFFFF),
            fontSize = 11.sp,
            modifier = Modifier.offset(y = (-6).dp),
        )
    }
}

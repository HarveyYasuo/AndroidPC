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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mouse
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_LEFT
import com.harvey.pcruntimeparaandroid.data.controls.CONTROL_MOUSE_RIGHT
import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlKind
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.JoystickMode
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Overlay de controles virtuales con el estilo **negro brillante + acentos
 * neón** del mando de referencia: botones esféricos lacados, cruceta metálica
 * con botones hundidos, gatillos en trapecio y un anillo neón
 * violeta→rosa que se enciende al pulsar.
 *
 * Es **solo visual**: usa exactamente los mismos [ControlBinding] y las mismas
 * llamadas a [X11Input] que el resto de overlays, de modo que el mapeo y el
 * comportamiento no cambian.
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

/** Extremos del degradado de marca: violeta a la izquierda, rosa a la derecha. */
private val NeonPurple = Color(0xFFBE00FC)
private val NeonPink = Color(0xFFFE0051)

private val NeonGreen = Color(0xFF7CC63F)
private val NeonRed = Color(0xFFEE3B3B)
private val NeonBlue = Color(0xFF2FB3F0)
private val NeonYellow = Color(0xFFFFD93B)
private val NeonMagenta = Color(0xFFE85BA8)

private val LabelSilver = Color(0xFFD7D7DB)
private val LabelDim = Color(0xFFA9A9AF)
private val InkBlack = Color(0xFF050506)

/** Etiquetas que se dibujan como gatillo/bumper en trapecio en vez de esfera. */
private val ShoulderLabels = setOf("LB", "RB", "LT", "RT", "L1", "R1", "L2", "R2")

private fun neonGradient(left: Float, right: Float): Brush =
    Brush.linearGradient(
        colors = listOf(NeonPurple, NeonPink),
        start = Offset(left, 0f),
        end = Offset(right, 0f),
    )

private fun neonAccent(label: String): Color = when (label.trim().uppercase()) {
    "A", "△" -> NeonGreen
    "B", "○" -> NeonRed
    "X", "×", "✕" -> NeonBlue
    "Y" -> NeonYellow
    "□" -> NeonMagenta
    else -> LabelSilver
}

/**
 * Escala del texto según la etiqueta: las letras de una consola ocupan casi
 * toda la esfera, mientras que las palabras largas ("Click izq.") deben caber.
 */
private fun labelScale(label: String): Float = when {
    label.length <= 1 -> 0.44f
    label.length == 2 -> 0.38f
    label.length == 3 -> 0.30f
    label.length == 4 -> 0.25f
    else -> 0.19f
}

@Composable
fun NeonControlsOverlay(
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
                    NeonActionButton(c, input, place, side, haptics)
                ControlKind.DPAD -> NeonDpad(c, input, place)
                ControlKind.JOYSTICK -> NeonJoystick(c, input, place, cameraSensitivity)
                ControlKind.MOUSE -> NeonMouseArea(c, input, place)
                ControlKind.TOUCHPAD -> NeonTouchpad(c, input, place, cameraSensitivity)
            }
        }
    }
}

/**
 * Botón esférico lacado. Si la etiqueta es de gatillo (LB/RB/LT/RT) se dibuja
 * como trapecio biselado, inclinado hacia el borde de la pantalla donde esté.
 */
@Composable
private fun NeonActionButton(
    c: ControlBinding,
    input: X11Input,
    place: Modifier,
    side: Dp,
    haptics: Boolean,
) {
    var pressed by remember { mutableStateOf(false) }
    val keys = if (c.keys.isNotEmpty()) c.keys else listOf(neonDefaultVk(c.label))
    val haptic = LocalHapticFeedback.current
    val accent = neonAccent(c.label)
    val shoulder = c.label.trim().uppercase() in ShoulderLabels
    val density = LocalDensity.current
    val sidePx = with(density) { side.toPx() }
    val scale = labelScale(c.label) * if (shoulder) 0.82f else 1f
    val fontSp = with(density) { (sidePx * scale).toSp() }
    val faceAlpha = (0.72f + c.opacity * 0.28f).coerceIn(0.55f, 1f)

    Box(
        modifier = place.pointerInput(c.id) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    Thread({ input.focusGameWindow() }, "xfocus").start()
                    if (haptics) {
                        runCatching { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                    }
                    keys.forEach { neonSendCode(input, it, true) }
                    tryAwaitRelease()
                    keys.forEach { neonSendCode(input, it, false) }
                    pressed = false
                },
            )
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            if (shoulder) {
                drawShoulder(
                    pressed = pressed,
                    alpha = faceAlpha,
                    tilt = if (c.x < 0.5f) 7f else -7f,
                    bright = c.label.trim().uppercase().let { it.startsWith("LT") || it.startsWith("RT") },
                )
            } else {
                drawOrbFace(pressed = pressed, alpha = faceAlpha)
            }
        }
        Text(
            text = c.label,
            color = if (shoulder) {
                if (pressed) Color.White else LabelSilver
            } else {
                if (pressed) accent else accent.copy(alpha = 0.95f)
            },
            fontWeight = FontWeight.Bold,
            fontSize = fontSp,
            maxLines = 1,
            softWrap = false,
            style = TextStyle(
                // Halo tenue del color de la letra, como el lacado de la referencia.
                shadow = Shadow(
                    color = if (shoulder) Color.Black.copy(alpha = 0.55f)
                    else accent.copy(alpha = if (pressed) 0.95f else 0.45f),
                    offset = Offset.Zero,
                    blurRadius = sidePx * if (pressed) 0.10f else 0.06f,
                ),
            ),
        )
    }
}

/** Esfera lacada: sombra, bisel metálico, cara con degradado y brillo superior. */
private fun DrawScope.drawOrbFace(pressed: Boolean, alpha: Float) {
    val r = size.minDimension / 2f
    val c = center

    // Sombra suave bajo el botón.
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0.60f to Color.Black.copy(alpha = 0.55f),
                1f to Color.Transparent,
            ),
            center = Offset(c.x, c.y + r * 0.12f),
            radius = r * 1.10f,
        ),
        radius = r * 1.10f,
        center = Offset(c.x, c.y + r * 0.12f),
    )
    // Aro exterior oscuro.
    drawCircle(InkBlack, radius = r, center = c, alpha = alpha)
    // Bisel: luz arriba, sombra abajo (el degradado angular empieza en las 3 en punto).
    drawCircle(
        brush = Brush.sweepGradient(
            0.00f to Color(0xFF101013),
            0.12f to Color(0xFF1E1E22),
            0.25f to Color(0xFF0B0B0D),
            0.38f to Color(0xFF1A1A1E),
            0.50f to Color(0xFF0C0C0E),
            0.62f to Color(0xFF2E2E34),
            0.72f to Color(0xFF6A6A72),
            0.75f to Color(0xFFD8D8E0),
            0.78f to Color(0xFF7A7A82),
            0.86f to Color(0xFF34343A),
            1.00f to Color(0xFF101013),
        ),
        radius = r * 0.972f,
        center = c,
        alpha = alpha,
        style = Stroke(width = r * 0.075f),
    )
    // Cara
    drawCircle(
        brush = Brush.radialGradient(
            colors = if (pressed) {
                listOf(Color(0xFF111113), Color(0xFF060607))
            } else {
                listOf(Color(0xFF2B2B2E), Color(0xFF151517), Color(0xFF08080A))
            },
            center = Offset(c.x - r * 0.22f, c.y - r * 0.40f),
            radius = r * 1.7f,
        ),
        radius = r * 0.902f,
        center = c,
        alpha = alpha,
    )
    // Brillo superior recortado a la cara.
    val face = Path().apply {
        addOval(Rect(Offset(c.x - r * 0.902f, c.y - r * 0.902f), Size(r * 1.804f, r * 1.804f)))
    }
    clipPath(face) {
        drawOval(
            brush = Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.13f * alpha),
                    Color.White.copy(alpha = 0.02f * alpha),
                    Color.Transparent,
                ),
                startY = c.y - r * 0.90f,
                endY = c.y + r * 0.15f,
            ),
            topLeft = Offset(c.x - r * 0.55f, c.y - r * 0.90f),
            size = Size(r * 1.10f, r * 1.05f),
        )
    }
    // Arco especular del borde superior.
    drawArc(
        color = Color.White.copy(alpha = 0.30f * alpha),
        startAngle = 202f,
        sweepAngle = 136f,
        useCenter = false,
        topLeft = Offset(c.x - r * 0.862f, c.y - r * 0.862f),
        size = Size(r * 1.724f, r * 1.724f),
        style = Stroke(width = r * 0.032f, cap = StrokeCap.Round),
    )
    if (pressed) {
        // Anillo neón de pulsación (violeta → rosa).
        drawCircle(
            brush = neonGradient(c.x - r, c.x + r),
            radius = r * 0.884f,
            center = c,
            style = Stroke(width = (r * 0.062f).coerceAtLeast(2f)),
        )
    }
}

/** Trapecio biselado de gatillo/bumper. `tilt` en grados hacia el centro. */
private fun DrawScope.drawShoulder(pressed: Boolean, alpha: Float, tilt: Float, bright: Boolean) {
    val w = size.minDimension * 0.94f
    val h = size.minDimension * 0.80f
    val path = shoulderPath(center.x, center.y, w, h, tilt, w * 0.17f)

    // Sombra proyectada.
    val shadow = Path().apply { addPath(path); translate(Offset(0f, h * 0.06f)) }
    drawPath(shadow, Color.Black.copy(alpha = 0.45f * alpha))

    drawPath(
        path = path,
        brush = Brush.verticalGradient(
            colors = if (bright) {
                listOf(Color(0xFF818187), Color(0xFF585860), Color(0xFF2F2F34))
            } else {
                listOf(Color(0xFF65656B), Color(0xFF3C3C42), Color(0xFF202024))
            },
            startY = center.y - h / 2f,
            endY = center.y + h / 2f,
        ),
        alpha = alpha,
    )
    // Bisel claro en el borde.
    drawPath(path, Color.White.copy(alpha = 0.14f * alpha), style = Stroke(width = 1.4f))
    // Sombra interior en la mitad inferior.
    clipPath(path) {
        drawRect(
            brush = Brush.verticalGradient(
                listOf(Color.Transparent, Color.Black.copy(alpha = 0.35f * alpha)),
                startY = center.y - h * 0.10f,
                endY = center.y + h / 2f,
            ),
            topLeft = Offset(center.x - w, center.y - h),
            size = Size(w * 2f, h * 2f),
        )
    }
    if (pressed) {
        drawPath(
            path = path,
            brush = neonGradient(center.x - w / 2f, center.x + w / 2f),
            style = Stroke(width = (w * 0.022f).coerceAtLeast(2f), join = StrokeJoin.Round),
        )
    }
}

/** Cruz metálica con cuatro botones hundidos y chevrones. */
@Composable
private fun NeonDpad(c: ControlBinding, input: X11Input, place: Modifier) {
    val keys = if (c.keys.size >= 4) c.keys else listOf(VK_LEFT, VK_UP, VK_RIGHT, VK_DOWN)
    var pressedDir by remember { mutableIntStateOf(-1) }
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
                    return if (abs(dx) > abs(dy)) {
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
            val cx = center.x
            val cy = center.y

            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.62f to Color.Black.copy(alpha = 0.5f),
                        1f to Color.Transparent,
                    ),
                    center = Offset(cx, cy + r * 0.10f),
                    radius = r * 1.06f,
                ),
                radius = r * 1.06f,
                center = Offset(cx, cy + r * 0.10f),
            )
            drawCircle(InkBlack, radius = r, center = center)
            // Bisel del plato metálico.
            drawCircle(
                brush = Brush.sweepGradient(
                    0.00f to Color(0xFF101012),
                    0.25f to Color(0xFF4C4C52),
                    0.50f to Color(0xFF101012),
                    0.75f to Color(0xFFD2D2D8),
                    1.00f to Color(0xFF101012),
                ),
                radius = r * 0.972f,
                center = center,
                style = Stroke(width = r * 0.06f),
            )
            // Metal pulido.
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFFC0BBB5),
                    0.28f to Color(0xFF9C9A98),
                    0.55f to Color(0xFF707072),
                    0.80f to Color(0xFF3A3A3D),
                    1.0f to Color(0xFF202023),
                    center = Offset(cx - r * 0.12f, cy - r * 0.24f),
                    radius = r * 1.45f,
                ),
                radius = r * 0.912f,
                center = center,
            )
            // Reflejo cónico suave (metal cepillado).
            drawCircle(
                brush = Brush.sweepGradient(
                    0.00f to Color.White.copy(alpha = 0.10f),
                    0.25f to Color.Black.copy(alpha = 0.18f),
                    0.50f to Color.White.copy(alpha = 0.08f),
                    0.75f to Color.Black.copy(alpha = 0.16f),
                    1.00f to Color.White.copy(alpha = 0.10f),
                ),
                radius = r * 0.912f,
                center = center,
            )
            // Brillo superior del plato.
            drawArc(
                color = Color.White.copy(alpha = 0.35f),
                startAngle = 202f,
                sweepAngle = 136f,
                useCenter = false,
                topLeft = Offset(cx - r * 0.85f, cy - r * 0.85f),
                size = Size(r * 1.70f, r * 1.70f),
                style = Stroke(width = r * 0.035f, cap = StrokeCap.Round),
            )

            // Cuatro botones hundidos.
            val recessLen = r * 0.54f
            val outerHalf = r * 0.27f
            val innerHalf = r * 0.33f
            val dist = r * 0.50f
            val angles = floatArrayOf(180f, -90f, 0f, 90f) // izq, arriba, der, abajo
            angles.forEachIndexed { dir, angle ->
                val path = dpadRecessPath(
                    cx = cx,
                    cy = cy,
                    angleDeg = angle,
                    distance = dist,
                    length = recessLen,
                    outerHalf = outerHalf,
                    innerHalf = innerHalf,
                    corner = r * 0.075f,
                )
                drawPath(path, Color(0xFF050506))
                drawPath(
                    path,
                    Color.White.copy(alpha = 0.10f),
                    style = Stroke(width = r * 0.012f),
                )

                // Chevron.
                val rad = Math.toRadians(angle.toDouble())
                val dirX = cos(rad).toFloat()
                val dirY = sin(rad).toFloat()
                val perpX = -dirY
                val perpY = dirX
                val tipD = dist + recessLen * 0.20f
                val backD = dist - recessLen * 0.12f
                val half = recessLen * 0.21f
                val chevron = Path().apply {
                    moveTo(cx + dirX * backD + perpX * half, cy + dirY * backD + perpY * half)
                    lineTo(cx + dirX * tipD, cy + dirY * tipD)
                    lineTo(cx + dirX * backD - perpX * half, cy + dirY * backD - perpY * half)
                }
                val active = pressedDir == dir
                drawPath(
                    chevron,
                    if (active) Color.White else Color(0xFFB9B9BE),
                    style = Stroke(width = r * 0.028f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                if (active) {
                    drawPath(
                        path = path,
                        brush = neonGradient(cx - r, cx + r),
                        style = Stroke(
                            width = (r * 0.024f).coerceAtLeast(1.8f),
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }
}

/** Segmento trapecial redondeado de la cruceta, orientado hacia `angleDeg`. */
private fun dpadRecessPath(
    cx: Float,
    cy: Float,
    angleDeg: Float,
    distance: Float,
    length: Float,
    outerHalf: Float,
    innerHalf: Float,
    corner: Float,
): Path {
    val rad = Math.toRadians(angleDeg.toDouble())
    val cosA = cos(rad).toFloat()
    val sinA = sin(rad).toFloat()
    fun local(x: Float, y: Float) = Offset(cx + x * cosA - y * sinA, cy + x * sinA + y * cosA)
    // Trapecio: el eje X local es la dirección hacia fuera; el lado exterior es
    // más estrecho que el interior.
    val points = listOf(
        local(distance + length / 2f, outerHalf * 0.90f),
        local(distance - length / 2f, innerHalf),
        local(distance - length / 2f, -innerHalf),
        local(distance + length / 2f, -outerHalf * 0.90f),
    )
    return roundedPolygon(points, corner)
}

/** Stick analógico: anillos tenues en reposo y pomo lacado con anillo neón al usarlo. */
@Composable
private fun NeonJoystick(
    c: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    var active by remember { mutableStateOf(false) }
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                active = true
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = size.width / 2f
                var pressed = setOf<Int>()
                val joystickDelta = PointerDeltaAccumulator()

                fun apply(o: Offset) {
                    var nx = (o.x - cx) / r
                    var ny = (o.y - cy) / r
                    val len = hypot(nx, ny)
                    if (len > 1f) {
                        nx /= len
                        ny /= len
                    }
                    knob = Offset(nx * r * 0.36f, ny * r * 0.36f)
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
                active = false
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            val cx = center.x
            val cy = center.y

            // Pozo apenas insinuado, como en la referencia.
            drawCircle(Color.Black.copy(alpha = 0.20f), radius = r * 0.985f, center = center)
            drawCircle(
                color = Color(0xFF6E6E74).copy(alpha = if (active) 0.10f else 0.42f),
                radius = r * 0.955f,
                center = center,
                style = Stroke(width = 1.6f),
            )
            drawCircle(
                color = Color(0xFF6E6E74).copy(alpha = if (active) 0.08f else 0.28f),
                radius = r * 0.66f,
                center = center,
                style = Stroke(width = 1.2f),
            )
            // Marcas exteriores (arriba/abajo/izq/der).
            val tickOuter = r * 1.02f
            val tickInner = r * 0.87f
            val tickColor = Color(0xFF8A8A90).copy(alpha = if (active) 0.15f else 0.50f)
            listOf(0f, 90f, 180f, 270f).forEach { angle ->
                val rad = Math.toRadians(angle.toDouble())
                val dirX = cos(rad).toFloat()
                val dirY = sin(rad).toFloat()
                drawLine(
                    color = tickColor,
                    start = Offset(cx + dirX * tickInner, cy + dirY * tickInner),
                    end = Offset(cx + dirX * tickOuter, cy + dirY * tickOuter),
                    strokeWidth = r * 0.022f,
                    cap = StrokeCap.Round,
                )
            }
            // Cruz central tenue.
            val crossGap = r * 0.09f
            val crossLen = r * 0.30f
            listOf(0f, 90f, 180f, 270f).forEach { angle ->
                val rad = Math.toRadians(angle.toDouble())
                val dirX = cos(rad).toFloat()
                val dirY = sin(rad).toFloat()
                drawLine(
                    color = tickColor,
                    start = Offset(cx + dirX * crossGap, cy + dirY * crossGap),
                    end = Offset(cx + dirX * crossLen, cy + dirY * crossLen),
                    strokeWidth = r * 0.018f,
                    cap = StrokeCap.Round,
                )
            }

            if (active) {
                drawCircle(
                    brush = neonGradient(cx - r, cx + r),
                    radius = r * 0.955f,
                    center = center,
                    style = Stroke(width = (r * 0.045f).coerceAtLeast(2f)),
                )
                drawPuck(center + knob, r * 0.62f)
            }
        }
    }
}

/** Pomo lacado del stick, con aro metálico y marcas. */
private fun DrawScope.drawPuck(puckCenter: Offset, radius: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to Color(0xFF2C2C2F),
            0.55f to Color(0xFF161618),
            1.0f to Color(0xFF060607),
            center = Offset(puckCenter.x - radius * 0.25f, puckCenter.y - radius * 0.30f),
            radius = radius * 1.6f,
        ),
        radius = radius,
        center = puckCenter,
    )
    drawCircle(
        color = Color(0xFF4A4A50).copy(alpha = 0.75f),
        radius = radius * 0.98f,
        center = puckCenter,
        style = Stroke(width = radius * 0.045f),
    )
    drawArc(
        color = Color.White.copy(alpha = 0.20f),
        startAngle = 205f,
        sweepAngle = 130f,
        useCenter = false,
        topLeft = Offset(puckCenter.x - radius * 0.92f, puckCenter.y - radius * 0.92f),
        size = Size(radius * 1.84f, radius * 1.84f),
        style = Stroke(width = radius * 0.05f, cap = StrokeCap.Round),
    )
    val tickColor = Color(0xFF8A8A90).copy(alpha = 0.45f)
    listOf(0f, 90f, 180f, 270f).forEach { angle ->
        val rad = Math.toRadians(angle.toDouble())
        val dirX = cos(rad).toFloat()
        val dirY = sin(rad).toFloat()
        drawLine(
            color = tickColor,
            start = Offset(puckCenter.x + dirX * radius * 0.22f, puckCenter.y + dirY * radius * 0.22f),
            end = Offset(puckCenter.x + dirX * radius * 0.55f, puckCenter.y + dirY * radius * 0.55f),
            strokeWidth = radius * 0.045f,
            cap = StrokeCap.Round,
        )
    }
}

/** Área de ratón absoluto con icono de puntero. */
@Composable
private fun NeonMouseArea(c: ControlBinding, input: X11Input, place: Modifier) {
    var active by remember { mutableStateOf(false) }
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                active = true
                input.moveAbs(down.position.x.toInt(), down.position.y.toInt())
                while (true) {
                    val ev = awaitPointerEvent()
                    if (ev.changes.all { !it.pressed }) break
                    ev.changes.lastOrNull { it.pressed }?.let {
                        input.moveAbs(it.position.x.toInt(), it.position.y.toInt())
                    }
                }
                active = false
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawOrbFace(pressed = active, alpha = 0.55f)
        }
        Icon(
            imageVector = Icons.Outlined.Mouse,
            contentDescription = null,
            tint = if (active) Color.White else LabelDim,
            modifier = Modifier.fillMaxSize(0.32f),
        )
    }
}

/** Touchpad relativo: arrastrar mueve la cámara; tocar = clic izquierdo. */
@Composable
private fun NeonTouchpad(
    c: ControlBinding,
    input: X11Input,
    place: Modifier,
    cameraSensitivity: Float,
) {
    val sensitivity = 1.6f * cameraSensitivity
    val clickScope = rememberCoroutineScope()
    var last = Offset.Zero
    var down = Offset.Zero
    var moved = false
    var active by remember { mutableStateOf(false) }
    Box(
        modifier = place.clip(CircleShape).pointerInput(c.id) {
            awaitEachGesture {
                val first = awaitFirstDown()
                val touchDelta = PointerDeltaAccumulator()
                Thread({ input.focusGameWindow() }, "xfocus").start()
                active = true
                last = first.position
                down = first.position
                moved = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val change = ev.changes.lastOrNull { it.pressed } ?: break
                    val position = change.position
                    if (!moved &&
                        (abs(position.x - down.x) > 8f || abs(position.y - down.y) > 8f)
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
                active = false
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawOrbFace(pressed = active, alpha = 0.50f)
        }
        Icon(
            imageVector = Icons.Outlined.TouchApp,
            contentDescription = null,
            tint = if (active) Color.White else LabelDim,
            modifier = Modifier.fillMaxSize(0.32f),
        )
    }
}

private fun neonSendCode(input: X11Input, code: Int, down: Boolean) {
    when (code) {
        CONTROL_MOUSE_LEFT -> input.button(1, down)
        CONTROL_MOUSE_RIGHT -> input.button(3, down)
        else -> input.key(code, down)
    }
}

private fun neonDefaultVk(label: String): Int = when (label) {
    "×", "X", "A" -> VK_SPACE
    "○", "O", "B" -> VK_ESCAPE
    "△", "T", "Y" -> VK_RETURN
    "□", "S" -> VK_SHIFT
    else -> VK_SPACE
}

/**
 * Polígono con esquinas redondeadas: recorre los vértices insertando un arco
 * cuadrático de radio `radius` en cada uno.
 */
private fun roundedPolygon(points: List<Offset>, radius: Float): Path {
    val path = Path()
    val n = points.size
    if (n < 3) return path
    val entries = ArrayList<Offset>(n)
    val exits = ArrayList<Offset>(n)
    for (i in 0 until n) {
        val cur = points[i]
        val prev = points[(i + n - 1) % n]
        val next = points[(i + 1) % n]
        val v1x = prev.x - cur.x
        val v1y = prev.y - cur.y
        val v2x = next.x - cur.x
        val v2y = next.y - cur.y
        val l1 = hypot(v1x, v1y).coerceAtLeast(0.0001f)
        val l2 = hypot(v2x, v2y).coerceAtLeast(0.0001f)
        val r = radius.coerceAtMost(minOf(l1, l2) / 2f)
        entries += Offset(cur.x + v1x / l1 * r, cur.y + v1y / l1 * r)
        exits += Offset(cur.x + v2x / l2 * r, cur.y + v2y / l2 * r)
    }
    path.moveTo(exits[n - 1].x, exits[n - 1].y)
    for (i in 0 until n) {
        path.lineTo(entries[i].x, entries[i].y)
        path.quadraticTo(points[i].x, points[i].y, exits[i].x, exits[i].y)
    }
    path.close()
    return path
}

/** Trapecio de gatillo, girado `tilt` grados y con esquinas redondeadas. */
private fun shoulderPath(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    tilt: Float,
    radius: Float,
): Path {
    val hw = w / 2f
    val hh = h / 2f
    val corners = listOf(
        Offset(-hw, -hh),
        Offset(hw, -hh * 0.98f),
        Offset(hw * 0.62f, hh),
        Offset(-hw * 0.74f, hh * 0.94f),
    )
    val rad = Math.toRadians(tilt.toDouble())
    val cosA = cos(rad).toFloat()
    val sinA = sin(rad).toFloat()
    val pts = corners.map { p ->
        Offset(cx + p.x * cosA - p.y * sinA, cy + p.x * sinA + p.y * cosA)
    }
    return roundedPolygon(pts, radius)
}

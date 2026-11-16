package com.harvey.pcruntimeparaandroid.data.controls

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.util.UUID

/** Tipos de control virtual disponibles en el overlay. */
@Serializable
enum class ControlKind(val label: String) {
    BUTTON("Botón"),
    JOYSTICK("Joystick"),
    DPAD("Cruz"),
    MACRO("Macro"),
    GESTURE("Gesto"),
    MOUSE("Ratón (área)"),
    TOUCHPAD("Touchpad (relativo)"),
}

/**
 * Dónde vive un control dentro del estilo «Bandas» (juego al centro).
 * En los estilos superpuestos (Clásico/Carbón) solo se usa [SCREEN].
 */
@Serializable
enum class ControlZone(val label: String) {
    /** Coordenadas relativas a toda la pantalla (como en los estilos superpuestos). */
    SCREEN("Pantalla"),
    /** Banda izquierda: `x` es relativo al ancho de la banda, `y` al alto de pantalla. */
    LEFT_BAND("Banda izq."),
    /** Banda derecha: `x` es relativo al ancho de la banda. */
    RIGHT_BAND("Banda der."),
    /** Franja inferior centrada: `x`/`y` relativos a la pantalla. */
    BOTTOM_BAR("Barra inferior"),
}

@Serializable
enum class MacroStepType {
    KEY,
    MOUSE_LEFT,
    MOUSE_RIGHT,
}

@Serializable
enum class JoystickMode {
    /** El joystick controla el movimiento del personaje (eje analógico). */
    MOVE,
    /** El joystick controla el ratón (cámara) de forma relativa. */
    RELATIVE,
}

@Serializable
enum class Gesture {
    SWIPE_UP,
    SWIPE_DOWN,
    SWIPE_LEFT,
    SWIPE_RIGHT,
    TAP,
}

@Serializable
enum class GamepadButton(val label: String) {
    A("A"), B("B"), X("X"), Y("Y"),
    LB("LB"), RB("RB"), LT("LT"), RT("RT"),
    SELECT("Select"), START("Start"),
    DPAD_UP("Arriba"), DPAD_DOWN("Abajo"), DPAD_LEFT("Izq."), DPAD_RIGHT("Der."),
    L3("L3"), R3("R3"),
}

@Serializable
enum class GamepadAction(val label: String) {
    NONE("—"),
    KEY("Tecla"),
    MOUSE_LEFT("Clic izq."),
    MOUSE_RIGHT("Clic der."),
}

/** Paso de una macro: pulsación de tecla/mouse con retardo. */
@Serializable
data class MacroStep(
    val type: MacroStepType = MacroStepType.KEY,
    /** Código Wine VK para type=KEY. */
    val key: Int = 0,
    val delayMs: Long = 60,
)

@Serializable
data class GamepadMapping(
    val button: GamepadButton,
    val action: GamepadAction = GamepadAction.NONE,
    val key: Int = 0,
)

/** Códigos especiales dentro de [ControlBinding.keys] para acciones de ratón. */
const val CONTROL_MOUSE_LEFT = -1
const val CONTROL_MOUSE_RIGHT = -2

/** Un control colocado sobre la pantalla. Las coordenadas son relativas (0..1). */
@Serializable
data class ControlBinding(
    val id: String = UUID.randomUUID().toString(),
    val kind: ControlKind = ControlKind.BUTTON,
    val label: String = "A",
    val x: Float = 0.5f,
    val y: Float = 0.75f,
    /** Lado del control en unidades de pantalla (0..1). */
    val size: Float = 0.12f,
    val opacity: Float = 0.65f,
    /** Teclas (códigos VK) para BUTTON/MACRO. */
    val keys: List<Int> = emptyList(),
    val macro: List<MacroStep> = emptyList(),
    val gesture: Gesture = Gesture.TAP,
    val joystickMode: JoystickMode = JoystickMode.MOVE,
    val haptic: Boolean = true,
    /** Zona del estilo «Bandas» (por defecto, pantalla completa). */
    val zone: ControlZone = ControlZone.SCREEN,
    /**
     * Alto del control. En zonas de banda se mide igual que [size] (anchos de
     * banda); en [ControlZone.BOTTOM_BAR], en alto de pantalla. `null` = cuadrado.
     */
    val sizeY: Float? = null,
) {
    fun displayLabel(): String = when (kind) {
        ControlKind.BUTTON, ControlKind.MACRO -> label
        ControlKind.JOYSTICK -> "▣"
        ControlKind.DPAD -> "✚"
        ControlKind.GESTURE -> gesture.name.removePrefix("SWIPE_").lowercase()
        ControlKind.MOUSE -> "🖱"
        ControlKind.TOUCHPAD -> "▤"
    }
}

/** Rectángulo en fracciones (0..1) del ancho/alto de la pantalla. */
data class ControlRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/**
 * Coloca un control según su [ControlZone]. Lo usan el overlay de Bandas y la
 * vista previa del editor, así lo que se ve al editar es lo que se juega.
 */
object ControlPlacement {
    /**
     * Ancho mínimo de banda: si el framebuffer tiene la proporción de la pantalla
     * (p. ej. al pasar a «Bandas» en una partida ya en marcha, sin reiniciar), no
     * hay bandas reales y sin este mínimo los controles quedarían invisibles
     * pegados al borde. Con él se solapan un poco sobre el juego, pero se usan.
     */
    private const val MIN_BAND = 0.13f

    fun place(control: ControlBinding, screenAspect: Float, viewportAspect: Float): ControlRect {
        val aspect = if (screenAspect > 0f) screenAspect else 1f
        val viewport = if (viewportAspect > 0f) viewportAspect else aspect
        // Fracción del ancho de pantalla que ocupa el área de juego (letterbox).
        val viewFraction = if (aspect > viewport) viewport / aspect else 1f
        val band = ((1f - viewFraction) / 2f).coerceIn(MIN_BAND, 0.45f)
        return when (control.zone) {
            ControlZone.SCREEN -> {
                val unit = if (aspect > 1f) 1f / aspect else 1f
                centered(control.x, control.y, control.size * unit, (control.sizeY ?: control.size) * unit)
            }
            ControlZone.LEFT_BAND -> {
                val width = control.size * band
                centered(control.x * band, control.y, width, (control.sizeY ?: control.size) * band)
            }
            ControlZone.RIGHT_BAND -> {
                val width = control.size * band
                centered(1f - band + control.x * band, control.y, width, (control.sizeY ?: control.size) * band)
            }
            ControlZone.BOTTOM_BAR ->
                centered(control.x, control.y, control.size, control.sizeY ?: 0.09f)
        }
    }

    /**
     * Rectángulo 100% dentro de la pantalla y con el aspecto del framebuffer.
     * Los tamaños se expresan en fracciones de la pantalla física (landscape).
     * El mismo cálculo se usa para pintar el SurfaceView y colocar los botones.
     */
    fun framedViewport(
        screenAspect: Float,
        contentAspect: Float,
        heightFraction: Float,
        widthFraction: Float = 0.80f,
    ): ControlRect {
        val screen = screenAspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val content = contentAspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val maxW = widthFraction.coerceIn(0.25f, 0.85f)
        val maxH = heightFraction.coerceIn(0.25f, 0.78f)
        val width = minOf(maxW, maxH * content / screen)
        val height = width * screen / content
        return centered(0.5f, 0.5f, width, height)
    }

    /**
     * Modo marco: un control se confina siempre a una región NEGRA exterior al
     * viewport. Los perfiles de zonas existentes conservan sus teclas/acciones.
     * Los controles SCREEN mezclados se trasladan a la banda más cercana.
     */
    fun placeOutsideFrame(
        control: ControlBinding,
        screenAspect: Float,
        viewport: ControlRect,
    ): ControlRect {
        val left = ControlRect(0f, 0f, viewport.left, 1f)
        val right = ControlRect(viewport.right, 0f, 1f, 1f)
        val bottom = ControlRect(viewport.left, viewport.bottom, viewport.right, 1f)
        val inBottom = control.zone == ControlZone.BOTTOM_BAR
        val region = when (control.zone) {
            ControlZone.LEFT_BAND -> left
            ControlZone.RIGHT_BAND -> right
            ControlZone.BOTTOM_BAR -> bottom
            ControlZone.SCREEN -> if (control.x <= 0.5f) left else right
        }
        val unitWidth = region.width.coerceAtLeast(0f)
        val width = (control.size.coerceAtLeast(0f) * unitWidth).coerceAtMost(unitWidth)
        // Side controls remain physically square unless the binding has sizeY.
        val height = if (inBottom) {
            ((control.sizeY ?: 0.55f) * region.height).coerceIn(0f, region.height)
        } else {
            ((control.sizeY ?: control.size) * unitWidth * screenAspect.coerceAtLeast(0.1f))
                .coerceIn(0f, region.height)
        }
        val x = region.left + (if (control.zone == ControlZone.SCREEN) 0.5f else control.x.coerceIn(0f, 1f)) * unitWidth
        val y = if (inBottom) {
            // Legacy Bandas profiles store a screen-absolute y near 0.945.
            region.top + (if (control.y > 0.8f) 0.5f else control.y.coerceIn(0f, 1f)) * region.height
        } else {
            control.y.coerceIn(0f, 1f)
        }
        val leftEdge = (x - width / 2f).coerceIn(region.left, maxOf(region.left, region.right - width))
        val topEdge = (y - height / 2f).coerceIn(region.top, maxOf(region.top, region.bottom - height))
        return ControlRect(leftEdge, topEdge, leftEdge + width, topEdge + height)
    }

    /** Coloca el rectángulo centrado en (cx, cy) sin salirse de la pantalla. */
    private fun centered(cx: Float, cy: Float, width: Float, height: Float): ControlRect {
        val w = width.coerceIn(0f, 1f)
        val h = height.coerceIn(0f, 1f)
        val left = (cx - w / 2f).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        val top = (cy - h / 2f).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        return ControlRect(left, top, left + w, top + h)
    }
}

/** Perfil de controles completo. */
@Serializable
data class ControlLayout(
    /**
     * v2 = layout mando por defecto (cruz + 2 joysticks + △○×□).
     * v3 = □ mapeado a tecla (el clic sintético no surte efecto en Xvfb).
     * v4 = añade zonas (estilo «Bandas») y alto de barra por control.
     */
    val version: Int = 4,
    val controls: List<ControlBinding> = emptyList(),
    val gamepad: List<GamepadMapping> = emptyList(),
)

object ControlCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(layout: ControlLayout): String = runCatching { json.encodeToString(layout) }.getOrDefault("")

    fun decode(raw: String): ControlLayout =
        runCatching { json.decodeFromString<ControlLayout>(raw) }
            .getOrDefault(ControlLayout())
}

/** Controles por defecto (estilo mando): cruz, 2 joysticks y △○×□. */
val DefaultControlLayout = ControlLayout(
    controls = listOf(
        // Cruz de dirección (izquierda)
        ControlBinding(kind = ControlKind.DPAD, label = "✚", x = 0.13f, y = 0.40f, size = 0.20f),
        // Joystick izquierdo: movimiento (WASD)
        ControlBinding(
            kind = ControlKind.JOYSTICK, label = "L", x = 0.15f, y = 0.80f, size = 0.22f,
            joystickMode = JoystickMode.MOVE,
        ),
        // Joystick derecho: cámara (ratón relativo)
        ControlBinding(
            kind = ControlKind.JOYSTICK, label = "R", x = 0.83f, y = 0.80f, size = 0.22f,
            joystickMode = JoystickMode.RELATIVE,
        ),
        // Botones △ ○ × □ (diamante, derecha). Teclas (el clic sintético no
        // funciona en Xvfb). Configurable por perfil.
        // △=Enter, ○=Esc, □=E (usar/interactuar), ×=Space (abajo).
        ControlBinding(
            kind = ControlKind.BUTTON, label = "△", x = 0.89f, y = 0.26f, size = 0.10f,
            keys = listOf(0x0D),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "○", x = 0.96f, y = 0.40f, size = 0.10f,
            keys = listOf(0x1B),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "□", x = 0.82f, y = 0.40f, size = 0.10f,
            keys = listOf(0x45),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "×", x = 0.89f, y = 0.54f, size = 0.10f,
            keys = listOf(0x20),
        ),
    ),
)

/**
 * Controles por defecto del estilo **«Bandas»** (juego al centro, 4:3): joystick
 * y WASD en la banda izquierda, clics y touchpad en la derecha, y Space abajo.
 * Se usa cuando el estilo activo es «Bandas» y el perfil no define zonas.
 */
val DefaultBandsLayout = ControlLayout(
    version = 4,
    controls = listOf(
        // Banda izquierda: Esc + WASD + joystick de movimiento.
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Esc", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.055f, size = 0.44f, opacity = 0.35f, keys = listOf(0x1B),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "W", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.26f, size = 0.30f, opacity = 0.35f, keys = listOf(0x57),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "A", zone = ControlZone.LEFT_BAND,
            x = 0.16f, y = 0.40f, size = 0.30f, opacity = 0.35f, keys = listOf(0x41),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "S", zone = ControlZone.LEFT_BAND,
            x = 0.50f, y = 0.40f, size = 0.30f, opacity = 0.35f, keys = listOf(0x53),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "D", zone = ControlZone.LEFT_BAND,
            x = 0.84f, y = 0.40f, size = 0.30f, opacity = 0.35f, keys = listOf(0x44),
        ),
        ControlBinding(
            kind = ControlKind.JOYSTICK, label = "L", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.73f, size = 0.92f, opacity = 0.30f, joystickMode = JoystickMode.MOVE,
        ),
        // Banda derecha: Enter + clics de ratón + touchpad.
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Enter", zone = ControlZone.RIGHT_BAND,
            x = 0.5f, y = 0.055f, size = 0.44f, opacity = 0.35f, keys = listOf(0x0D),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Click izq.", zone = ControlZone.RIGHT_BAND,
            x = 0.26f, y = 0.20f, size = 0.44f, opacity = 0.35f, keys = listOf(CONTROL_MOUSE_LEFT),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Click der.", zone = ControlZone.RIGHT_BAND,
            x = 0.74f, y = 0.20f, size = 0.44f, opacity = 0.35f, keys = listOf(CONTROL_MOUSE_RIGHT),
        ),
        ControlBinding(
            kind = ControlKind.TOUCHPAD, label = "Touchpad", zone = ControlZone.RIGHT_BAND,
            x = 0.5f, y = 0.60f, size = 0.90f, sizeY = 1.60f, opacity = 0.22f,
        ),
        // Franja inferior: barra Space.
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Space", zone = ControlZone.BOTTOM_BAR,
            x = 0.5f, y = 0.945f, size = 0.42f, sizeY = 0.085f, opacity = 0.35f, keys = listOf(0x20),
        ),
    ),
)

/**
 * Preset **«mando neón»**: reproduce la disposición del mando de consola de
 * referencia (cruceta metálica y stick a la izquierda, ABXY arriba a la derecha,
 * gatillos en las esquinas y LTS/RTS abajo) y añade un stick derecho para la
 * cámara, imprescindible en juegos de PC. Las teclas son un punto de partida
 * habitual y se pueden reasignar en el editor.
 */
val DefaultNeonLayout = ControlLayout(
    version = 4,
    controls = listOf(
        // Cruceta de dirección (teclas de flecha).
        ControlBinding(
            kind = ControlKind.DPAD, label = "✚",
            x = 0.17f, y = 0.30f, size = 0.33f,
        ),
        // Stick izquierdo: movimiento (WASD).
        ControlBinding(
            kind = ControlKind.JOYSTICK, label = "L",
            x = 0.25f, y = 0.72f, size = 0.30f,
            joystickMode = JoystickMode.MOVE,
        ),
        // Stick derecho: cámara (ratón relativo).
        ControlBinding(
            kind = ControlKind.JOYSTICK, label = "R",
            x = 0.75f, y = 0.72f, size = 0.30f,
            joystickMode = JoystickMode.RELATIVE,
        ),
        // ABXY: Space (saltar), Esc (atrás), R (recargar) y E (usar).
        ControlBinding(
            kind = ControlKind.BUTTON, label = "Y",
            x = 0.826f, y = 0.18f, size = 0.145f, keys = listOf(0x45),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "X",
            x = 0.776f, y = 0.29f, size = 0.145f, keys = listOf(0x52),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "B",
            x = 0.876f, y = 0.29f, size = 0.145f, keys = listOf(0x1B),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "A",
            x = 0.826f, y = 0.40f, size = 0.145f, keys = listOf(0x20),
        ),
        // Gatillos: clic izquierdo/derecho; bumpers: Ctrl/Shift.
        ControlBinding(
            kind = ControlKind.BUTTON, label = "LT",
            x = 0.06f, y = 0.19f, size = 0.15f, keys = listOf(CONTROL_MOUSE_LEFT),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "LB",
            x = 0.05f, y = 0.38f, size = 0.15f, keys = listOf(0x11),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "RT",
            x = 0.94f, y = 0.19f, size = 0.15f, keys = listOf(CONTROL_MOUSE_RIGHT),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "RB",
            x = 0.95f, y = 0.38f, size = 0.15f, keys = listOf(0x10),
        ),
        // Botones auxiliares inferiores: Tab (inventario/mapa) y M (mapa).
        ControlBinding(
            kind = ControlKind.BUTTON, label = "LTS",
            x = 0.44f, y = 0.90f, size = 0.12f, keys = listOf(0x09),
        ),
        ControlBinding(
            kind = ControlKind.BUTTON, label = "RTS",
            x = 0.56f, y = 0.90f, size = 0.12f, keys = listOf(0x4D),
        ),
    ),
)

/**
 * Marco horizontal (Consola/Arcade/Cine). La superficie queda en el centro:
 * todos los controles interactivos están en zonas exteriores reales.
 * Este perfil NO reemplaza los perfiles anteriores ni sus mapeos guardados.
 */
val DefaultFramedLayout = ControlLayout(
    version = 4,
    controls = listOf(
        // Mano izquierda: cruceta, movimiento y retroceso.
        ControlBinding(kind = ControlKind.DPAD, label = "✚", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.19f, size = 0.39f),
        ControlBinding(kind = ControlKind.JOYSTICK, label = "L", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.59f, size = 0.82f, joystickMode = JoystickMode.MOVE),
        ControlBinding(kind = ControlKind.BUTTON, label = "Esc", zone = ControlZone.LEFT_BAND,
            x = 0.5f, y = 0.93f, size = 0.27f, keys = listOf(0x1B)),
        // Mano derecha: ABXY y cámara. Las teclas se editan desde el perfil.
        ControlBinding(kind = ControlKind.BUTTON, label = "Y", zone = ControlZone.RIGHT_BAND,
            x = 0.50f, y = 0.18f, size = 0.29f, keys = listOf(0x45)),
        ControlBinding(kind = ControlKind.BUTTON, label = "X", zone = ControlZone.RIGHT_BAND,
            x = 0.21f, y = 0.31f, size = 0.29f, keys = listOf(0x52)),
        ControlBinding(kind = ControlKind.BUTTON, label = "B", zone = ControlZone.RIGHT_BAND,
            x = 0.79f, y = 0.31f, size = 0.29f, keys = listOf(0x1B)),
        ControlBinding(kind = ControlKind.BUTTON, label = "A", zone = ControlZone.RIGHT_BAND,
            x = 0.50f, y = 0.44f, size = 0.29f, keys = listOf(0x20)),
        ControlBinding(kind = ControlKind.JOYSTICK, label = "R", zone = ControlZone.RIGHT_BAND,
            x = 0.5f, y = 0.75f, size = 0.48f, joystickMode = JoystickMode.RELATIVE),
        ControlBinding(kind = ControlKind.BUTTON, label = "RT", zone = ControlZone.RIGHT_BAND,
            x = 0.5f, y = 0.95f, size = 0.26f, keys = listOf(CONTROL_MOUSE_RIGHT)),
        // Acceso inferior sin bloquear la imagen.
        ControlBinding(kind = ControlKind.BUTTON, label = "Space", zone = ControlZone.BOTTOM_BAR,
            x = 0.5f, y = 0.5f, size = 0.38f, sizeY = 0.59f, keys = listOf(0x20)),
    ),
)

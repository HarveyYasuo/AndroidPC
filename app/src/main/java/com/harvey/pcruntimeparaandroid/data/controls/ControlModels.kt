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
) {
    fun displayLabel(): String = when (kind) {
        ControlKind.BUTTON, ControlKind.MACRO -> label
        ControlKind.JOYSTICK -> "▣"
        ControlKind.DPAD -> "✚"
        ControlKind.GESTURE -> gesture.name.removePrefix("SWIPE_").lowercase()
        ControlKind.MOUSE -> "🖱"
    }
}

/** Perfil de controles completo. */
@Serializable
data class ControlLayout(
    /**
     * v2 = layout mando por defecto (cruz + 2 joysticks + △○×□).
     * v3 = □ mapeado a tecla (el clic sintético no surte efecto en Xvfb).
     */
    val version: Int = 3,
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
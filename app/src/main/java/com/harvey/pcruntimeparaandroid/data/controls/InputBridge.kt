package com.harvey.pcruntimeparaandroid.data.controls

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Puente de entrada del launcher hacia el juego. En fases posteriores esta
 * interfaz se conectará al servidor X/Wayland del juego (enviando XTEST o
 * uinput); hoy enruta los eventos a un log y a vibración, de modo que los
 * controles virtuales son funcionales y verificables en el simulador.
 */
interface InputBridge {
    /** Tecla Wine VK presionada (down=true) o soltada (down=false). */
    fun key(vk: Int, down: Boolean)

    /** Botón de ratón: 1 izquierdo, 2 derecho. */
    fun mouseButton(button: Int, down: Boolean, x: Float = 0f, y: Float = 0f)

    /** Movimiento relativo del cursor. */
    fun mouseMove(dx: Float, dy: Float)

    /** Ejecuta una macro con sus pasos y retardos. */
    fun macro(steps: List<MacroStep>)

    /** Última línea de evento generada (para depuración en el simulador). */
    val lastEvent: String?
}

/** Implementación de demostración: log + vibración. */
class LogInputBridge(context: Context) : InputBridge {

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private var _lastEvent: String? = null
    override val lastEvent: String? get() = _lastEvent

    private fun log(event: String) {
        _lastEvent = event
    }

    private fun buzz() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(20)
            }
        }
    }

    override fun key(vk: Int, down: Boolean) {
        log("tecla ${WineKeyMap.labelForVk(vk)} ${if (down) "↓" else "↑"}")
        if (down) buzz()
    }

    override fun mouseButton(button: Int, down: Boolean, x: Float, y: Float) {
        log("mouse botón $button ${if (down) "pulsado" else "soltado"} ($x,$y)")
        if (down) buzz()
    }

    override fun mouseMove(dx: Float, dy: Float) {
        log("mouse → (%+.0f, %+.0f)".format(dx, dy))
    }

    override fun macro(steps: List<MacroStep>) {
        log("macro ${steps.size} pasos")
        buzz()
    }
}
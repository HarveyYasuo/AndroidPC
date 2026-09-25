package com.harvey.pcruntimeparaandroid.data.display

import kotlin.math.roundToInt

/**
 * Parámetros del servidor X embebido (Xvfb) y de su framebuffer.
 *
 * La resolución de render se mantiene deliberadamente moderada (720p por
 * defecto): Xvfb dibuja por software, así que cada píxel de más encarece el
 * render del juego. La presentación en el `SurfaceView` escala en GPU, por lo
 * que subir la ventana no pierde nitidez de forma perceptible.
 */
data class DisplayConfig(
    val displayNumber: Int = 0,
    // Valor neutro por defecto; la sesión usa la resolución del perfil o, si no
    // se especifica, la de la pantalla del dispositivo (ver autoFor).
    val width: Int = 1280,
    val height: Int = 720,
    val depth: Int = 24,
    val dpi: Int = 96,
) {
    /** El framebuffer de Xvfb a 24 bpp ocupa 32 bits por píxel (BGRA/X). */
    val bytesPerPixel: Int get() = 4

    /** Ancho de fila en bytes (32 bpp siempre cae alineado a 4 bytes). */
    val strideBytes: Int get() = width * bytesPerPixel

    /** Tamaño total del framebuffer en bytes. */
    val frameBytes: Int get() = strideBytes * height

    /** Identificador de display para `DISPLAY` (p. ej. `:0`). */
    val displayEnv: String get() = ":$displayNumber"

    /** Cadena `WxHxD` que espera el argumento `-screen` de Xvfb. */
    val screenSpec: String get() = "${width}x${height}x$depth"

    companion object {
        /** Lado largo máximo del render por software (equilibrio rendimiento). */
        private const val MAX_LONG_SIDE = 1280

        /**
         * Configuración "Auto": usa la resolución actual de la pantalla del
         * dispositivo (con su relación de aspecto real) acotando el lado largo.
         * Así se adapta a cualquier móvil en vez de a una resolución fija.
         */
        /**
         * [aspect] fuerza la proporción del framebuffer (p. ej. 4:3 con el estilo
         * «Bandas»): el área de juego queda centrada con bandas laterales para los
         * controles y, de paso, se renderizan menos píxeles. `null` = proporción de
         * la pantalla del dispositivo.
         */
        fun autoFor(context: android.content.Context, aspect: Float? = null): DisplayConfig {
            val dm = context.resources.displayMetrics
            val longSide = maxOf(dm.widthPixels, dm.heightPixels)
            val shortSide = minOf(dm.widthPixels, dm.heightPixels)
            if (aspect != null && aspect > 0f) {
                val width = if (aspect <= longSide.toFloat() / shortSide) {
                    (shortSide * aspect).toInt()
                } else {
                    longSide
                }
                val height = (width / aspect).toInt()
                val constrained = if (maxOf(width, height) > MAX_LONG_SIDE) {
                    MAX_LONG_SIDE.toFloat() / maxOf(width, height)
                } else {
                    1f
                }
                return DisplayConfig(
                    width = ((width * constrained).roundToInt() and 1.inv()).coerceAtLeast(2),
                    height = ((height * constrained).roundToInt() and 1.inv()).coerceAtLeast(2),
                )
            }
            val scale = if (longSide > MAX_LONG_SIDE) MAX_LONG_SIDE.toFloat() / longSide else 1f
            val w = ((longSide * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            val h = ((shortSide * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            return DisplayConfig(width = w, height = h)
        }
    }
}

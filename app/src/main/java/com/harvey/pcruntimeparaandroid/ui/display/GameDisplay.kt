package com.harvey.pcruntimeparaandroid.ui.display

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.controls.ControlPlacement
import com.harvey.pcruntimeparaandroid.data.display.FrameBuffer
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import java.io.File

/**
 * Superficie de presentación del servidor X embebido.
 *
 * El `SurfaceView` se pinta en su propio hilo a la máxima prioridad: lee el
 * framebuffer mmap (`FrameBuffer`) a un `Bitmap` reutilizado y lo dibuja con la
 * GPU (`lockHardwareCanvas`, `FILTER_BITMAP_FLAG`). No hay asignaciones por
 * frame y se saltan los frames idénticos mediante una firma dispersa.
 */
/** Fichero socket X11 del display embebido (mismo cálculo que usaba la vista). */
fun x11SocketFor(config: DisplayConfig, framebuffer: File): File {
    val tmpDir = framebuffer.parentFile?.parentFile ?: File("/tmp")
    return File(tmpDir, ".X11-unix/X${config.displayNumber}")
}

@Composable
fun GameDisplay(
    config: DisplayConfig,
    framebuffer: File,
    input: X11Input,
    modifier: Modifier = Modifier,
    /** Renderer GLES experimental (medido sin mejora neta; software por defecto). */
    gles: Boolean = false,
    /** Multiplicador de sensibilidad del táctil (cámara). */
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Modo marco: porcentaje de alto disponible al renderizar (null = legacy). */
    framedHeightFraction: Float? = null,
) {
    // Sin fondo opaco: debe dejar ver la superficie del SurfaceView (que va
    // detrás de la ventana); un background negro tapaba el vídeo.
    // El SurfaceView se dimensiona con la relación de aspecto del framebuffer:
    // así el búfer se dibuja 1:1 (sin reescalado por CPU) y la GPU lo escala.
    BoxWithConstraints(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // Letterbox exacto: el mayor rectángulo con la relación del framebuffer
        // que cabe en la pantalla (evita que se recorten los bordes).
        val ratio = config.width.toFloat() / config.height.toFloat()
        val frame = framedHeightFraction?.let { fraction ->
            ControlPlacement.framedViewport(
                screenAspect = maxWidth.value / maxHeight.value.coerceAtLeast(1f),
                contentAspect = ratio,
                heightFraction = fraction,
            )
        }
        val w = if (frame != null) maxWidth * frame.width
            else if (maxWidth / maxHeight > ratio) maxHeight * ratio else maxWidth
        val h = if (frame != null) maxHeight * frame.height else w / ratio
        AndroidView(
            modifier = Modifier.width(w).height(h),
            factory = { context ->
                if (gles) {
                    GLXSurfaceView(context, config, framebuffer, input, cameraSensitivity)
                } else {
                    XSurfaceView(context, config, framebuffer, input, cameraSensitivity)
                }
            },
        )
        // Relleno negro exacto del letterbox (dibujado encima del surface solo
        // FUERA del vídeo, para no taparlo). Sin esto se veía el frame previo
        // de la ventana en los laterales.
        val sideBar = (maxWidth - w) / 2
        if (sideBar > androidx.compose.ui.unit.Dp(1f)) {
            Box(
                Modifier.align(Alignment.CenterStart).width(sideBar).fillMaxHeight()
                    .background(androidx.compose.ui.graphics.Color.Black)
            )
            Box(
                Modifier.align(Alignment.CenterEnd).width(sideBar).fillMaxHeight()
                    .background(androidx.compose.ui.graphics.Color.Black)
            )
        }
        val topBar = (maxHeight - h) / 2
        if (topBar > androidx.compose.ui.unit.Dp(1f)) {
            Box(
                Modifier.align(Alignment.TopCenter).height(topBar).fillMaxWidth()
                    .background(androidx.compose.ui.graphics.Color.Black)
            )
            Box(
                Modifier.align(Alignment.BottomCenter).height(topBar).fillMaxWidth()
                    .background(androidx.compose.ui.graphics.Color.Black)
            )
        }
    }
}

/**
 * `SurfaceView` que presenta el framebuffer de Xvfb.
 *
 * Xvfb publica 32 bpp `[B][G][R][X]`; Android guarda `ARGB_8888` como `RGBA`,
 * así que un `ColorMatrix` intercambia R↔B en GPU (coste nulo en CPU) y
 * `setHasAlpha(false)` ignora el byte X (que suele venir a 0).
 */
class XSurfaceView(
    context: Context,
    private val config: DisplayConfig,
    private val framebuffer: File,
    private val input: X11Input,
    camSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
) : SurfaceView(context), SurfaceHolder.Callback {

    @Volatile
    private var running = false
    private var renderThread: Thread? = null

    init {
        holder.addCallback(this)
        // La superficie debe quedar por encima de la ventana; si no, el fondo
        // opaco de Compose la tapa y se ve negro.
        keepScreenOn = true
        isClickable = true
        isFocusable = true
        // Conexión X en segundo plano (no bloquea el hilo de UI).
        Thread({ input.connect() }, "xinput-connect").start()
    }

    // Modo táctil tipo "touchpad": el cursor se mueve en RELATIVO, así el dedo
    // puede estar en cualquier parte y se recoloca levantándolo.
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var movedEnough = false
    private val pointerDelta = PointerDeltaAccumulator()
    /** Escala base 1.6 multiplicada por la sensibilidad elegida en Ajustes. */
    private val sensitivity = 1.6f * camSensitivity

    /**
     * Arrastrar = mover el cursor en **relativo** (`XTestFakeInput` motion,
     * `detail=1`); tocar sin arrastrar = clic izq.
     *
     * Se usa relativo y no `XWarpPointer` absoluto: los juegos de ratón
     * recentran el cursor (`SetCursorPos`) y cualquier posición acumulada en la
     * app queda desincronizada, provocando saltos/giros bruscos al volver a
     * tocar. El relativo sólo depende del desplazamiento del dedo.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dst = computeDst(width, height)
        if (dst.isEmpty) return true
        // Nunca se conecta desde el hilo de UI: eso provocaba un ANR.
        if (!input.ready) return true
        val dw = dst.width().toFloat()
        val dh = dst.height().toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                Thread({ input.focusGameWindow() }, "xfocus").start()
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                movedEnough = false
                pointerDelta.reset()
            }
            MotionEvent.ACTION_MOVE -> {
                // Hasta superar el umbral NO se mueve la cámara: así un toque para
                // disparar (con micro-temblor) no gira la vista. El umbral es el
                // mismo que decide "clic" vs "arrastre".
                if (!movedEnough &&
                    (kotlin.math.abs(event.x - downTouchX) > 8 ||
                        kotlin.math.abs(event.y - downTouchY) > 8)
                ) {
                    movedEnough = true
                    // El arrastre empieza desde el punto de origen, para no perder
                    // el desplazamiento inicial ni dar un salto.
                    lastTouchX = downTouchX
                    lastTouchY = downTouchY
                }
                if (movedEnough) {
                    val (dx, dy) = pointerDelta.accumulate(
                        (event.x - lastTouchX) / dw * config.width * sensitivity,
                        (event.y - lastTouchY) / dh * config.height * sensitivity,
                    )
                    if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!movedEnough) {
                    input.button(1, true)
                    input.button(1, false)
                }
            }
            MotionEvent.ACTION_CANCEL -> Unit
        }
        return true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Búfer a la resolución real del juego: dibujo 1:1 y escalado por GPU.
        runCatching { holder.setFixedSize(config.width, config.height) }
        startRendering()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) = stopRendering()

    override fun onDetachedFromWindow() {
        stopRendering()
        super.onDetachedFromWindow()
    }

    private fun startRendering() {
        if (running) return
        running = true
        renderThread = Thread({
            // Prioridad DISPLAY (-4), NO MAX (-19): con MAX este hilo acaparaba
            // un núcleo completo (read+draw ~15 ms por frame a 60 Hz) y le
            // robaba CPU al juego emulado por box64, bajando sus FPS.
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            }
            renderLoop()
        }, "xserver-display").apply {
            start()
        }
    }

    private fun stopRendering() {
        running = false
        renderThread?.let { runCatching { it.join(400) } }
        renderThread = null
        // No se cierra la conexión X: el inyector es de la SESIÓN, no de la
        // superficie. Cerrarla aquí dejaba al servidor X sin clientes (reset) y
        // rompía las conexiones de Wine -> el juego moría con `BadWindow`.
    }

    private fun renderLoop() {
        val buffer = FrameBuffer(config)
        var attempts = 0
        while (running && !buffer.open(framebuffer) && attempts < 100) {
            Thread.sleep(50)
            attempts++
        }
        if (!buffer.isOpen) {
            Log.w(TAG, "no se pudo abrir el framebuffer: ${framebuffer.absolutePath} (len=${framebuffer.length()})")
            return
        }
        Log.i(
            TAG,
            "framebuffer abierto: ${framebuffer.name} ${buffer.let { framebuffer.length() }}B " +
                "frame=${config.frameBytes} ${config.width}x${config.height}",
        )

        val bitmap = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
        bitmap.setHasAlpha(false)
        // Sin filtro: el reescalado bilineal por CPU es caro y aquí prima el FPS.
        val paint = Paint()
        val src = Rect(0, 0, config.width, config.height)
        var loggedFirstFrame = false
        var frames = 0
        var fpsWindowStart = System.currentTimeMillis()
        var readNs = 0L
        var drawNs = 0L
        var lastChangeAt = 0L

        try {
            while (running) {
                val surface = holder.surface
                if (surface == null || !surface.isValid) {
                    Thread.sleep(8)
                    continue
                }
                // Una sola lectura por frame (firma + copia juntas).
                val t0 = System.nanoTime()
                if (!buffer.readFrame(bitmap)) {
                    // Frame idéntico al anterior: no se redibuja (ahorra swap
                    // R↔B, copia al bitmap y Canvas). Sondeo adaptativo: rápido
                    // mientras hay animación, lento si el juego lleva quieto.
                    val now = System.currentTimeMillis()
                    if (lastChangeAt == 0L) lastChangeAt = now
                    Thread.sleep(if (now - lastChangeAt > 700) 20 else 6)
                    continue
                }
                lastChangeAt = 0L
                val t1 = System.nanoTime()

                val canvas = lockCanvasCompat() ?: continue
                try {
                    canvas.drawColor(Color.BLACK)
                    val dst = computeDst(canvas.width, canvas.height)
                    if (!dst.isEmpty) canvas.drawBitmap(bitmap, src, dst, paint)
                    if (!loggedFirstFrame) {
                        loggedFirstFrame = true
                        Log.i(TAG, "primer frame dibujado · dst=$dst · canvas=${canvas.width}x${canvas.height}")
                    }
                    val t2 = System.nanoTime()
                    readNs += t1 - t0
                    drawNs += t2 - t1
                    frames++
                    val now = System.currentTimeMillis()
                    if (now - fpsWindowStart >= 3000) {
                        val f = frames.coerceAtLeast(1)
                        Log.i(
                            TAG,
                            "FPS=${frames * 1000 / (now - fpsWindowStart)} " +
                                "read=${readNs / 1_000_000.0 / f}ms draw=${drawNs / 1_000_000.0 / f}ms " +
                                "frame=${config.width}x${config.height} bytes=${config.frameBytes}",
                        )
                        frames = 0
                        readNs = 0
                        drawNs = 0
                        fpsWindowStart = now
                    }
                } finally {
                    holder.unlockCanvasAndPost(canvas)
                }
            }
        } catch (t: Throwable) {
            // La sesión terminó o la superficie se destruyó: se sale en silencio.
        } finally {
            buffer.close()
            bitmap.recycle()
        }
    }

    private fun lockCanvasCompat(): Canvas? = holder.lockCanvas()

    /** Rectángulo destino con letterboxing (mantiene la relación de aspecto). */
    private fun computeDst(viewWidth: Int, viewHeight: Int): Rect {
        if (viewWidth <= 0 || viewHeight <= 0) return Rect()
        val srcRatio = config.width.toFloat() / config.height.toFloat()
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        return if (viewRatio > srcRatio) {
            val height = viewHeight
            val width = (height * srcRatio).toInt()
            val left = (viewWidth - width) / 2
            Rect(left, 0, left + width, height)
        } else {
            val width = viewWidth
            val height = (width / srcRatio).toInt()
            val top = (viewHeight - height) / 2
            Rect(0, top, width, top + height)
        }
    }

    companion object {
        private const val TAG = "XDisplay"
    }
}

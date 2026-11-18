package com.harvey.pcruntimeparaandroid.ui.display

import android.content.Context
import android.graphics.Rect
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.MotionEvent
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.display.FrameBuffer
import com.harvey.pcruntimeparaandroid.data.display.PointerDeltaAccumulator
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Renderer **GLES experimental** (aislado): lee el framebuffer de Xvfb a un
 * ByteBuffer directo y lo **sube como textura**; la GPU hace el escalado, el
 * letterbox y el **swap R↔B** (en el shader). Sustituye el blit por software
 * del renderer clásico ([XSurfaceView]).
 *
 * Objetivo: eliminar 2 copias CPU (Bitmap + Canvas) y el swap por CPU.
 */
class GLXSurfaceView(
    context: Context,
    private val config: DisplayConfig,
    private val framebuffer: File,
    private val input: X11Input,
    camSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
) : GLSurfaceView(context) {

    init {
        setEGLContextClientVersion(2)
        setRenderer(SceneRenderer(config, framebuffer))
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    private class SceneRenderer(
        private val config: DisplayConfig,
        private val framebuffer: File,
    ) : Renderer {
        private var program = 0
        private var tex = 0
        private var aPos = 0
        private var aTex = 0
        private var uTex = 0
        private val quad: FloatBuffer = ByteBuffer
            .allocateDirect(4 * 4 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 1f,
                        1f, -1f, 1f, 1f,
                        -1f, 1f, 0f, 0f,
                        1f, 1f, 1f, 0f,
                    )
                )
                position(0)
            }
        private var frame: FrameBuffer? = null
        private var direct: ByteBuffer? = null
        private var viewW = 1
        private var viewH = 1
        private var readNs = 0L
        private var drawNs = 0L
        private var count = 0
        private var windowStart = System.currentTimeMillis()

        override fun onSurfaceCreated(gl: GL10?, eglConfig: EGLConfig?) {
            program = buildProgram(VERT, FRAG)
            aPos = GLES20.glGetAttribLocation(program, "aPos")
            aTex = GLES20.glGetAttribLocation(program, "aTex")
            uTex = GLES20.glGetUniformLocation(program, "uTex")

            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            tex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            // Asigna el almacenamiento UNA vez; cada frame sólo se sube con
            // glTexSubImage2D (glTexImage2D re-asigna y es mucho más lento).
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, config.width, config.height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            Log.i(TAG, "GLES listo")
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width.coerceAtLeast(1)
            viewH = height.coerceAtLeast(1)
        }

        override fun onDrawFrame(gl: GL10?) {
            val fb = frame ?: FrameBuffer(config).also {
                it.open(framebuffer)
                frame = it
                direct = ByteBuffer.allocateDirect(config.frameBytes).order(ByteOrder.nativeOrder())
            }
            val buf = direct ?: return
            if (!fb.isOpen) return

            val t0 = System.nanoTime()
            if (!fb.readFrameDirect(buf)) return
            val t1 = System.nanoTime()

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            buf.position(0)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, config.width, config.height,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf,
            )

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val dst = computeDst(viewW, viewH)
            // GL: origen abajo-izquierda.
            GLES20.glViewport(dst.left, viewH - dst.bottom, dst.width(), dst.height())

            GLES20.glUseProgram(program)
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glUniform1i(uTex, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            val t2 = System.nanoTime()
            readNs += t1 - t0
            drawNs += t2 - t1
            count++
            val now = System.currentTimeMillis()
            if (now - windowStart >= 3000) {
                val c = count.coerceAtLeast(1)
                Log.i(
                    TAG,
                    "GLES FPS=${count * 1000 / (now - windowStart)} " +
                        "read=${readNs / 1_000_000.0 / c}ms draw=${drawNs / 1_000_000.0 / c}ms",
                )
                count = 0
                readNs = 0
                drawNs = 0
                windowStart = now
            }
        }

        private fun computeDst(vw: Int, vh: Int): Rect {
            val srcRatio = config.width.toFloat() / config.height.toFloat()
            val viewRatio = vw.toFloat() / vh.toFloat()
            return if (viewRatio > srcRatio) {
                val h = vh
                val w = (h * srcRatio).toInt()
                val left = (vw - w) / 2
                Rect(left, 0, left + w, h)
            } else {
                val w = vw
                val h = (w / srcRatio).toInt()
                val top = (vh - h) / 2
                Rect(0, top, w, top + h)
            }
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v)
            GLES20.glAttachShader(p, f)
            GLES20.glLinkProgram(p)
            return p
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }

        companion object {
            private const val TAG = "XDisplayGL"
            private const val VERT =
                "attribute vec4 aPos; attribute vec2 aTex; varying vec2 vTex;\n" +
                    "void main(){ vTex=aTex; gl_Position=aPos; }"
            // Swap R<->B: Xvfb entrega BGRX y queremos RGB.
            private const val FRAG =
                "precision mediump float; varying vec2 vTex; uniform sampler2D uTex;\n" +
                    "void main(){ vec4 c=texture2D(uTex,vTex); gl_FragColor=vec4(c.b,c.g,c.r,1.0); }"
        }
    }

    // --- Input (mismo touchpad que el renderer software) ---
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var movedEnough = false
    private val pointerDelta = PointerDeltaAccumulator()
    private val sensitivity = 1.6f * camSensitivity

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!input.ready) return true
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                Thread({ input.focusGameWindow() }, "xfocus").start()
                lastTouchX = event.x; lastTouchY = event.y
                downTouchX = event.x; downTouchY = event.y
                movedEnough = false
                pointerDelta.reset()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!movedEnough &&
                    (kotlin.math.abs(event.x - downTouchX) > 8 ||
                        kotlin.math.abs(event.y - downTouchY) > 8)
                ) {
                    movedEnough = true
                    lastTouchX = downTouchX
                    lastTouchY = downTouchY
                }
                if (movedEnough) {
                    val (dx, dy) = pointerDelta.accumulate(
                        (event.x - lastTouchX) / vw * config.width * sensitivity,
                        (event.y - lastTouchY) / vh * config.height * sensitivity,
                    )
                    if (dx != 0 || dy != 0) input.moveRel(dx, dy)
                    lastTouchX = event.x; lastTouchY = event.y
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
}

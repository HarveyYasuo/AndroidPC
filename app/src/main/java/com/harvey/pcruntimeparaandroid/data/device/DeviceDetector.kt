package com.harvey.pcruntimeparaandroid.data.device

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fase 13 — Descargas Inteligentes. Detecta el terminal y devuelve un
 * [DeviceProfile]:

 *  1. **Arquitectura**: ABIs soportadas (arm64-v8a, armeabi-v7a, x86_64...).
 *  2. **CPU/SoC**: fabricante y modelo del SoC (Build.PROPERTY, con
 *     respaldo en `Hardware`/`BOARD` en Android < 12).
 *  3. **Memoria**: RAM total vía [ActivityManager.getMemoryInfo].
 *  4. **Android**: SDK + versión de lanzamiento.
 *  5. **GPU**: consulta del renderer OpenGL ES sobre un contexto EGL
 *     efímero (`EGL14` + pbuffer), clasificada después con [GpuClassifier].
 *
 * La detección es costosa (crea un contexto EGL) y se ejecuta en segundo
 * plano; el resultado se puede cachear y refrescar manualmente.
 */
class DeviceDetector(private val context: Context) {

    suspend fun detect(): DeviceProfile = withContext(Dispatchers.Default) {
        val abis = listOf(*Build.SUPPORTED_ABIS)
        val primary = abis.firstOrNull() ?: ""
        val gpu = probeGpu()
        val soc = SocCompat.read()
        DeviceProfile(
            abis = abis,
            isArm64 = primary.endsWith("arm64-v8a") || primary.contains("aarch64", ignoreCase = true),
            isX86_64 = primary.contains("x86_64"),
            cores = Runtime.getRuntime().availableProcessors(),
            totalMemoryBytes = totalMemoryBytes(),
            androidSdk = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE,
            socManufacturer = soc?.first ?: "",
            socModel = soc?.second ?: "",
            hardware = Build.HARDWARE,
            gpu = gpu,
        )
    }

    fun totalMemoryBytes(): Long = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem
    }.getOrDefault(0L)

    // ------------------------------------------------------------------
    //  Lectura del SoC compatible con todas las versiones
    // ------------------------------------------------------------------

    private object SocCompat {
        /**
         * Los campos de SoC se introdujeron en API 31. Se leen únicamente
         * en plataformas que los declaran; en versiones anteriores se
         * degrada a Build.HARDWARE (ya capturado en [DeviceProfile]).
         */
        @Suppress("InlinedApi")
        fun read(): Pair<String, String>? =
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER to Build.SOC_MODEL else null
    }

    // ------------------------------------------------------------------
    //  Sondeo de GPU mediante EGL efímero
    // ------------------------------------------------------------------

    private fun probeGpu(): GpuInfo? = runCatching { eglProbe() }.getOrNull()

    private fun eglProbe(): GpuInfo? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            terminate(display)
            return null
        }
        val config = configs[0] ?: run { terminate(display); return null }

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            terminate(display)
            return null
        }

        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE,
        )
        val surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            destroyContext(display, context)
            terminate(display)
            return null
        }

        return try {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                null
            } else {
                GpuInfo(
                    vendor = gles(GLES20.GL_VENDOR),
                    renderer = gles(GLES20.GL_RENDERER),
                    version = gles(GLES20.GL_VERSION),
                )
            }
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    private fun gles(name: Int): String? = GLES20.glGetString(name)?.trim()?.takeIf { it.isNotEmpty() }

    private fun destroyContext(display: EGLDisplay, context: EGLContext) {
        runCatching { EGL14.eglDestroyContext(display, context) }
    }

    private fun terminate(display: EGLDisplay) {
        runCatching { EGL14.eglTerminate(display) }
    }

    companion object {
        /** Umbral general de poca RAM para avisar antes de lanzar un juego. */
        const val LOW_MEMORY_DEVICE_BYTES = 4_831_838_208L // 4.5 GiB
    }
}
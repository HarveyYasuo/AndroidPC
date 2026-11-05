package com.harvey.pcruntimeparaandroid.data.display

import android.graphics.Bitmap
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Lector del framebuffer crudo de Xvfb.
 *
 * Xvfb admite `-fbdir <dir>`: publica la pantalla en un fichero (`Xvfb_screen0`)
 * que es el framebuffer del servidor, precedido por una cabecera XWD (`fbdir`).
 *
 * IMPORTANTE: se lee el fichero en cada frame (no `mmap`), porque el servidor
 * escribe en él desde otro proceso y el mapeo no siempre ve las actualizaciones
 * (provocaba firma constante y bitmap negro). El coste lo absorbe la caché de
 * página. Formato: 32 bpp little-endian `[B][G][R][X]`.
 */
class FrameBuffer(private val config: DisplayConfig) {

    private var raf: RandomAccessFile? = null
    private var offset = 0L
    private val scratch = ByteArray(config.frameBytes)

    val isOpen: Boolean get() = raf != null

    /** Abre el framebuffer [file] en modo lectura. Devuelve false si no está listo. */
    fun open(file: File): Boolean {
        close()
        return runCatching {
            if (!file.isFile) return false
            val length = file.length()
            if (length < config.frameBytes.toLong()) return false
            // Cabecera XWD al principio: los píxeles son los últimos `frameBytes`.
            offset = (length - config.frameBytes.toLong()).coerceAtLeast(0L)
            raf = RandomAccessFile(file, "r")
            true
        }.getOrDefault(false)
    }

    /** Relee el frame actual desde disco al buffer reutilizable. */
    private fun refresh(): Boolean {
        val r = raf ?: return false
        return runCatching {
            r.seek(offset)
            r.readFully(scratch)
            true
        }.getOrDefault(false)
    }

    /** Última firma calculada por [readFrame] (evita una segunda lectura). */
    @Volatile
    var lastSignature: Long = 0L
        private set

    /** ¿Ya se entregó algún frame? (la primera firma siempre cuenta). */
    private var hasFrame = false

    /**
     * Firma dispersa barata sobre el buffer recién leído: muestrea 1 píxel de
     * cada 257. Sirve para no repetir el swap R↔B + copia al bitmap + dibujado
     * cuando el juego no ha producido un frame nuevo (p. ej. a 5-15 FPS).
     */
    private fun sparseHash(): Long {
        val count = scratch.size / 4
        var hash = -3750763034362895579L // FNV offset basis
        var i = 0
        while (i < count) {
            val p = i * 4
            val v = (scratch[p].toInt() and 0xff) or
                ((scratch[p + 1].toInt() and 0xff) shl 8) or
                ((scratch[p + 2].toInt() and 0xff) shl 16) or
                ((scratch[p + 3].toInt() and 0xff) shl 24)
            hash = (hash xor v.toLong()) * 1099511628211L
            i += 257
        }
        return hash
    }

    /**
     * Lee el frame **una sola vez** del fichero y lo copia al [bitmap] reutilizado
     * solo si ha cambiado. Devuelve `false` cuando el frame es idéntico al
     * anterior: el llamante puede saltarse el dibujado y ahorrar CPU (que aquí
     * compite con el propio juego emulado).
     */
    fun readFrame(bitmap: Bitmap): Boolean {
        if (!refresh()) return false
        val hash = sparseHash()
        if (hasFrame && hash == lastSignature) return false
        lastSignature = hash
        hasFrame = true
        // Xvfb entrega BGRX; Android ARGB_8888 espera RGBA: se intercambian R y B
        // (antes se veía todo azul). Una pasada lineal, sin asignaciones.
        var p = 0
        val n = scratch.size
        while (p + 3 < n) {
            val b = scratch[p]
            scratch[p] = scratch[p + 2]
            scratch[p + 2] = b
            p += 4
        }
        return runCatching {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(scratch))
            true
        }.getOrDefault(false)
    }

    /**
     * Variante para el renderer GLES: lee el frame **directo a un ByteBuffer
     * directo** (sin `scratch`) y **sin swap R↔B** (lo hace el shader). Una
     * única copia kernel (page cache → buffer directo).
     */
    fun readFrameDirect(direct: ByteBuffer): Boolean {
        val r = raf ?: return false
        return runCatching {
            direct.clear()
            val ch = r.channel
            ch.position(offset)
            while (direct.hasRemaining()) {
                if (ch.read(direct) < 0) break
            }
            true
        }.getOrDefault(false)
    }

    fun close() {
        runCatching { raf?.close() }
        raf = null
    }
}

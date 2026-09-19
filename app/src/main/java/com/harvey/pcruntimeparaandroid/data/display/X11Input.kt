package com.harvey.pcruntimeparaandroid.data.display

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Cliente X11 mínimo para inyectar puntero y clics en el Xvfb embebido.
 *
 * Habla el protocolo X directamente sobre el socket UNIX del servidor
 * (`runtime/tmp/.X11-unix/X<n>`) y usa la extensión **XTEST**
 * (`XTestFakeInput`) para mover el ratón y pulsar botones. No necesita
 * librerías nativas ni procesos externos.
 */
class X11Input(private val socketFile: File) {

    @Volatile private var socket: LocalSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var rootWindow = 0
    @Volatile private var xtestOpcode = 0

    @Volatile
    var ready: Boolean = false
        private set

    /** keysym X11 -> keycode, consultado al conectar con GetKeyboardMapping. */
    @Volatile
    private var keysymToKeycode: Map<Long, Int> = emptyMap()

    /** Tamaño de pantalla del servidor X (del setup reply). */
    @Volatile
    private var screenW = 0
    @Volatile
    private var screenH = 0

    /** Warp inicial del puntero al centro: solo una vez. */
    @Volatile
    private var didInitialWarp = false

    /** Última posición del puntero (para los clics). */
    @Volatile
    private var cursorX = 0
    @Volatile
    private var cursorY = 0

    private val lock = Any()
    private val connectLock = Any()

    /** Conecta, hace el handshake y localiza la extensión XTEST. */
    fun connect(): Boolean {
        synchronized(connectLock) {
            if (ready) return true
            if (!socketFile.exists()) return false
            Log.i(TAG, "conectando a ${socketFile.absolutePath}")
            runCatching {
                val s = LocalSocket()
                s.connect(
                    LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
                )
                s.soTimeout = 4000
                Log.i(TAG, "conectado")
                val ins = s.inputStream
                val os = s.outputStream

                // Setup request (12 B, little-endian): orden 'l', X11 11.0, sin auth.
                val setup = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put('l'.code.toByte()); put(0)
                    putShort(11); putShort(0)
                    putShort(0); putShort(0)
                    putShort(0)
                }.array()
                os.write(setup); os.flush()
                Log.i(TAG, "setup enviado")

                val head = readExact(ins, 8)
                if (head[0].toInt() != 1) {
                    Log.w(TAG, "setup X falló (status=${head[0]})")
                    runCatching { s.close() }
                    return false
                }
                // Cabecera del setup reply: status(1) unused(1) major(2) minor(2) length(u16).
                val lenUnits = (head[6].toInt() and 0xff) or ((head[7].toInt() and 0xff) shl 8)
                Log.i(TAG, "reply OK · ${lenUnits * 4} B adicionales")
                val rest = readExact(ins, lenUnits * 4)
                val buf = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN)
                val vendorLen = buf.getShort(16).toInt() and 0xffff
                val numScreens = rest[20].toInt() and 0xff
                val numFormats = rest[21].toInt() and 0xff
                var off = 32
                off += (vendorLen + 3) and 3.inv()
                off += numFormats * 8
                if (numScreens >= 1 && off + 24 <= rest.size) {
                    rootWindow = buf.getInt(off)
                    screenW = (rest[off + 20].toInt() and 0xff) or
                        ((rest[off + 21].toInt() and 0xff) shl 8)
                    screenH = (rest[off + 22].toInt() and 0xff) or
                        ((rest[off + 23].toInt() and 0xff) shl 8)
                }

                // QueryExtension("XTEST") -> major opcode.
                val name = "XTEST".toByteArray(Charsets.US_ASCII)
                val pad = (4 - name.size % 4) % 4
                val q = ByteBuffer.allocate(8 + name.size + pad).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put(98)                       // QueryExtension
                    put(0)
                    putShort((2 + (name.size + pad) / 4).toShort())
                    putShort(name.size.toShort())
                    putShort(0)
                    put(name)
                    repeat(pad) { put(0) }
                }.array()
                os.write(q); os.flush()
                val qr = readExact(ins, 32)
                val present = qr[8].toInt() and 0xff
                xtestOpcode = qr[9].toInt() and 0xff

                // GetKeyboardMapping (8..255) para inyectar teclas.
                val firstKc = 8
                val kcCount = 248
                val gm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put(101); put(0); putShort(2)
                    put(firstKc.toByte()); put(kcCount.toByte()); putShort(0)
                }.array()
                os.write(gm); os.flush()
                val gr = readExact(ins, 32)
                val perKeycode = gr[1].toInt() and 0xff
                val glen = ByteBuffer.wrap(gr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val keysymBytes = readExact(ins, glen * 4)
                if (perKeycode > 0) {
                    val kb = ByteBuffer.wrap(keysymBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val map = HashMap<Long, Int>(512)
                    for (i in 0 until kcCount) {
                        for (j in 0 until perKeycode) {
                            val idx = (i * perKeycode + j) * 4
                            if (idx + 4 > keysymBytes.size) break
                            val ks = kb.getInt(idx).toLong() and 0xffffffffL
                            if (ks != 0L) map.putIfAbsent(ks, firstKc + i)
                        }
                    }
                    keysymToKeycode = map
                }

                socket = s
                out = os
                ready = present != 0 && xtestOpcode != 0 && rootWindow != 0
                Log.i(
                    TAG,
                    "X listo: root=0x${rootWindow.toString(16)} XTEST=$xtestOpcode " +
                        "keys=${keysymToKeycode.size}",
                )
            }.onFailure { Log.w(TAG, "conexión X falló: $it") }
            return ready
        }
    }

    /**
     * Movimiento absoluto del puntero con **XWarpPointer** (XTestFakeMotionEvent
     * no movía el cursor de Wine en Xvfb).
     */
    fun moveAbs(x: Int, y: Int) {
        if (!ready) return
        cursorX = x
        cursorY = y
        Log.i(TAG, "warp $x,$y")
        val o = out ?: return
        val req = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(41); put(0); putShort(6)      // XWarpPointer
            putInt(0)                        // src_w = None
            putInt(rootWindow)               // dst_w = root
            putShort(0); putShort(0)         // src_x, src_y
            putShort(0); putShort(0)         // src_width, src_height
            putShort(x.toShort()); putShort(y.toShort())  // dst_x, dst_y
        }.array()
        synchronized(lock) { runCatching { o.write(req); o.flush() } }
    }

    fun button(button: Int, press: Boolean) {
        Log.i(TAG, "btn $button press=$press at ($cursorX,$cursorY)")
        fakeInput(
            if (press) TYPE_BUTTON_PRESS else TYPE_BUTTON_RELEASE,
            button, rootWindow, cursorX, cursorY,
        )
    }

    fun tap(x: Int, y: Int, button: Int = 1) {
        moveAbs(x, y)
        button(button, true)
        button(button, false)
    }

    /** Pulsa/suelta una tecla por su código virtual de Windows (VK_*). */
    fun key(vk: Int, press: Boolean) {
        val keysym = vkToKeysym(vk) ?: run {
            Log.w(TAG, "vk sin keysym: 0x${vk.toString(16)}")
            return
        }
        val keycode = keysymToKeycode[keysym] ?: run {
            Log.w(TAG, "keysym sin keycode: 0x${keysym.toString(16)}")
            return
        }
        fakeInput(if (press) TYPE_KEY_PRESS else TYPE_KEY_RELEASE, keycode, 0, 0, 0)
    }

    /**
     * Movimiento relativo del puntero (joystick de cámara) con **XTEST relativo**
     * (`MotionNotify`, `detail=1`). No usa `XWarpPointer` ni una posición
     * rastreada: al depender sólo del desplazamiento, no salta cuando el juego
     * recentra el cursor ni al alternar entre el táctil y el joystick.
     */
    fun moveRel(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        fakeInput(TYPE_MOTION, 1, rootWindow, dx, dy)
    }

    /**
     * Da el foco de entrada a la primera ventana hija del root (la del juego).
     * Xvfb no tiene gestor de ventanas, así que por defecto el foco es
     * `PointerRoot` y las teclas pueden perderse. Con esto se entregan a Wine.
     */
    fun focusGameWindow(): Boolean {
        if (!ready) return false
        val o = out ?: return false
        return synchronized(lock) {
            runCatching {
                // Foco = PointerRoot (1): las teclas van a la ventana bajo el
                // puntero. El puntero se centra UNA sola vez (si no, cada pulsación
                // re-centraría el ratón y parecería que no se mueve).
                o.write(
                    ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put(42); put(1); putShort(3); putInt(1); putInt(0)  // PointerRoot
                    }.array()
                )
                o.flush()
                if (!didInitialWarp && screenW > 0 && screenH > 0) {
                    didInitialWarp = true
                    moveAbs(screenW / 2, screenH / 2)
                    Log.i(TAG, "foco=PointerRoot; puntero centrado ${screenW}x${screenH}")
                }
                true
            }.getOrElse { Log.w(TAG, "focus falló: $it"); false }
        }
    }

    private fun vkToKeysym(vk: Int): Long? = when {
        vk in 0x41..0x5A -> (vk - 0x41 + 0x61).toLong()      // A-Z -> a-z
        vk in 0x30..0x39 -> vk.toLong()                       // 0-9
        vk in 0x70..0x7B -> (0xffbe + (vk - 0x70)).toLong()   // F1-F12
        vk == 0x20 -> 0x20L                                   // Space
        vk == 0x0D -> 0xff0dL                                 // Enter
        vk == 0x1B -> 0xff1bL                                 // Escape
        vk == 0x09 -> 0xff09L                                 // Tab
        vk == 0x08 -> 0xff08L                                 // Backspace
        vk == 0x10 || vk == 0xA0 -> 0xffe1L                   // Shift
        vk == 0x11 || vk == 0xA2 -> 0xffe3L                   // Ctrl
        vk == 0x12 || vk == 0xA4 -> 0xffe9L                   // Alt
        vk == 0x25 -> 0xff51L                                 // Left
        vk == 0x26 -> 0xff52L                                 // Up
        vk == 0x27 -> 0xff53L                                 // Right
        vk == 0x28 -> 0xff54L                                 // Down
        else -> null
    }

    /** Pregunta la posición actual del puntero (XQueryPointer) para depurar. */
    fun pointerPosition(): Pair<Int, Int>? {
        if (!ready) return null
        val o = out ?: return null
        val ins = socket?.inputStream ?: return null
        val req = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(38)                      // XQueryPointer
            put(0)
            putShort(2)                  // 8 B / 4
            putInt(rootWindow)
        }.array()
        return synchronized(lock) {
            runCatching {
                o.write(req); o.flush()
                val rep = readExact(ins, 32)
                val x = (rep[16].toInt() and 0xff) or ((rep[17].toInt() and 0xff) shl 8)
                val y = (rep[18].toInt() and 0xff) or ((rep[19].toInt() and 0xff) shl 8)
                x to y
            }.getOrNull()
        }
    }

    /**
     * XTestFakeInput (XTEST) en su encoding **real** de 36 B:
     * `type(1) detail(1) unused(2) delay(4) root(4) unused(8) x(2) y(2) unused(8)`
     * (length = 9). `root` sólo es significativo para MotionNotify; para
     * botones/teclas se envía `None`.
     */
    private fun fakeInput(type: Int, detail: Int, root: Int, x: Int, y: Int) {
        if (!ready) return
        val o = out ?: return
        val req = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(xtestOpcode.toByte())
            put(2)                       // XTestFakeInput
            putShort(9)                  // 36 B / 4
            put(type.toByte())
            put(detail.toByte())
            putShort(0)                  // unused
            putInt(0)                    // delay = CurrentTime
            putInt(if (type == TYPE_MOTION) root else 0)
            repeat(8) { put(0) }         // unused (8)
            putShort(x.toShort())
            putShort(y.toShort())
            repeat(8) { put(0) }         // unused (8)
        }.array()
        synchronized(lock) { runCatching { o.write(req); o.flush() } }
    }

    fun close() {
        synchronized(lock) {
            ready = false
            runCatching { socket?.close() }
            socket = null
            out = null
        }
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val data = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(data, read, n - read)
            if (r < 0) throw java.io.EOFException("X: EOF leyendo $n bytes")
            read += r
        }
        return data
    }

    companion object {
        private const val TAG = "XInput"
        private const val TYPE_KEY_PRESS = 2
        private const val TYPE_KEY_RELEASE = 3
        private const val TYPE_BUTTON_PRESS = 4
        private const val TYPE_BUTTON_RELEASE = 5
        private const val TYPE_MOTION = 6
    }
}

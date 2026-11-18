package com.harvey.pcruntimeparaandroid.data.display

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Cliente X11 mínimo para inyectar puntero y clics en el Xvfb embebido.
 *
 * Habla el protocolo X directamente sobre el socket UNIX del servidor
 * (`runtime/tmp/.X11-unix/X<n>`) y usa la extensión **XTEST**
 * (`XTestFakeInput`) para mover el ratón y pulsar botones. No necesita
 * librerías nativas ni procesos externos.
 *
 * La conexión se mantiene **abierta durante toda la sesión**: además de enviar
 * eventos hace de "cliente vivo", de modo que el servidor X nunca se queda sin
 * clientes (un reset del servidor cerraría las conexiones de Wine y el juego
 * moriría con `BadWindow`). Si la conexión se rompe, [connect] la restaura.
 */
data class X11TextResult(
    val sent: Int,
    val unsupported: Int,
    val connected: Boolean,
)

class X11Input(
    private val socketFile: File,
    /** Tamaño de reserva si el servidor no responde a GetGeometry. */
    private val fallbackW: Int = 0,
    private val fallbackH: Int = 0,
) {

    @Volatile private var socket: LocalSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var ins: InputStream? = null
    @Volatile private var rootWindow = 0

    /** Ventana superior del escritorio de Wine (hija del root). */
    @Volatile private var gameWindow = 0
    @Volatile private var xtestOpcode = 0

    /** Sesión cerrada: no se vuelve a conectar. */
    @Volatile private var closed = false

    @Volatile
    var ready: Boolean = false
        private set

    /** keysym X11 -> keycode, consultado al conectar con GetKeyboardMapping. */
    @Volatile
    private var keysymToKeycode: Map<Long, Int> = emptyMap()

    @Volatile private var textKeymap: Map<Long, X11TextKeyStroke> = emptyMap()

    /** Tamaño real de pantalla del servidor X (GetGeometry del root). */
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

    // Un solo worker por sesión; los movimientos se fusionan sin una cola
    // proporcional a la frecuencia de eventos MotionEvent.
    private val motionLock = Any()
    private val motionWorker = Executors.newSingleThreadExecutor { job ->
        Thread(job, "x11-relative-motion").apply { isDaemon = true }
    }
    private var pendingRelX = 0L
    private var pendingRelY = 0L
    private var motionScheduled = false

    val screenWidth: Int get() = screenW
    val screenHeight: Int get() = screenH

    /** Conecta, hace el handshake y localiza la extensión XTEST. */
    fun connect(): Boolean = synchronized(connectLock) {
        if (ready) return@synchronized true
        if (closed) return@synchronized false
        if (!socketFile.exists()) {
            Log.w(TAG, "socket X todavía no existe: ${socketFile.absolutePath}")
            return@synchronized false
        }
        var ok = false
        try {
            Log.i(TAG, "conectando a ${socketFile.absolutePath}")
            val s = LocalSocket()
            s.connect(
                LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
            )
            s.soTimeout = 4000
            val cin = s.inputStream
            val cos = s.outputStream
            socket = s
            ins = cin
            out = cos

            // Setup request (12 B, little-endian): orden 'l', X11 11.0, sin auth.
            val setup = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('l'.code.toByte()); put(0)
                putShort(11); putShort(0)
                putShort(0); putShort(0)
                putShort(0)
            }.array()
            cos.write(setup); cos.flush()

            val head = readExact(cin, 8)
            if (head[0].toInt() != 1) {
                Log.w(TAG, "setup X rechazado (status=${head[0]})")
            } else {
                // Cabecera del setup reply: status(1) unused(1) major(2) minor(2) length(u16).
                val lenUnits = (head[6].toInt() and 0xff) or ((head[7].toInt() and 0xff) shl 8)
                val rest = readExact(cin, lenUnits * 4)
                val vendorLen = u16(rest, 16)
                val numScreens = rest[20].toInt() and 0xff
                val numFormats = rest[21].toInt() and 0xff
                var off = 32 + ((vendorLen + 3) and 3.inv())
                off += numFormats * 8
                if (numScreens >= 1 && off + 24 <= rest.size) {
                    rootWindow = ByteBuffer.wrap(rest, off, 4)
                        .order(ByteOrder.LITTLE_ENDIAN).int
                    screenW = u16(rest, off + 20)
                    screenH = u16(rest, off + 22)
                }
                Log.i(TAG, "setup: vendorLen=$vendorLen screens=$numScreens formats=$numFormats root=0x${rootWindow.toString(16)} ${screenW}x$screenH")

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
                cos.write(q); cos.flush()
                val qr = readExact(cin, 32)
                val present = qr[8].toInt() and 0xff
                xtestOpcode = qr[9].toInt() and 0xff

                // GetKeyboardMapping (8..255) para inyectar teclas.
                val firstKc = 8
                val kcCount = 248
                val gm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put(101); put(0); putShort(2)
                    put(firstKc.toByte()); put(kcCount.toByte()); putShort(0)
                }.array()
                cos.write(gm); cos.flush()
                val gr = readExact(cin, 32)
                val perKeycode = gr[1].toInt() and 0xff
                val glen = ByteBuffer.wrap(gr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val keysymBytes = readExact(cin, glen * 4)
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
                    textKeymap = X11TextKeymap.decode(
                        firstKc, kcCount, perKeycode, keysymBytes,
                    )
                }

                // Tamaño real del root (fuente fiable; el setup a veces no basta).
                runCatching { queryRootGeometry(cos, cin) }
                if (screenW <= 0 || screenH <= 0) {
                    if (fallbackW > 0 && fallbackH > 0) {
                        screenW = fallbackW
                        screenH = fallbackH
                    }
                }
                // Ventana del escritorio de Wine (si ya existe).
                runCatching { topmostChild(cos, cin) }.getOrNull()?.let { if (it != 0) gameWindow = it }

                ready = present != 0 && xtestOpcode != 0 && rootWindow != 0
                ok = ready
                Log.i(
                    TAG,
                    "X listo: root=0x${rootWindow.toString(16)} XTEST=$xtestOpcode " +
                        "keys=${keysymToKeycode.size} screen=${screenW}x$screenH win=0x${gameWindow.toString(16)}",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "conexión X falló: $e")
        }
        if (!ok) markBroken()
        ok
    }

    /**
     * Movimiento absoluto del puntero con **XWarpPointer** (XTestFakeMotionEvent
     * no movía el cursor de Wine en Xvfb).
     */
    fun moveAbs(x: Int, y: Int) {
        if (!ready) return
        val cx = if (screenW > 0) x.coerceIn(0, screenW - 1) else x
        val cy = if (screenH > 0) y.coerceIn(0, screenH - 1) else y
        cursorX = cx
        cursorY = cy
        // Evitar logcat por cada movimiento del mouse.
        val o = out ?: return
        synchronized(lock) {
            try {
                warp(o, cx, cy)
            } catch (e: IOException) {
                onBroken(e)
            }
        }
    }

    fun button(button: Int, press: Boolean) {
        // Conserva el orden sincrónico de pulsar/soltar.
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
     * Sends text composed with Android IME to Wine through the Xvfb keyboard
     * mapping. Does not log or store the input (may contain account details).
     * Characters missing from the current X11 layout are reported, not guessed.
     * Call on Dispatchers.IO; each XTEST request can block on the socket.
     */
    fun typeText(text: String): X11TextResult {
        val limited = text.take(160)
        if (closed || (!ready && !connect()) || !focusGameWindow()) {
            return X11TextResult(0, limited.length, false)
        }
        val shift = keysymToKeycode[0xffe1L] ?: keysymToKeycode[0xffe2L]
        val mapping = textKeymap
        var sent = 0
        var unsupported = 0
        synchronized(lock) {
            for (char in limited) {
                if (!ready) break
                val symbol = X11TextKeymap.keysym(char)
                val stroke = symbol?.let { mapping[it] }
                if (stroke == null || (stroke.shift && shift == null)) {
                    unsupported++
                    continue
                }
                if (stroke.shift) {
                    fakeInput(TYPE_KEY_PRESS, shift!!, 0, 0, 0)
                }
                try {
                    fakeInput(TYPE_KEY_PRESS, stroke.keycode, 0, 0, 0)
                    fakeInput(TYPE_KEY_RELEASE, stroke.keycode, 0, 0, 0)
                } finally {
                    if (stroke.shift) {
                        fakeInput(TYPE_KEY_RELEASE, shift!!, 0, 0, 0)
                    }
                }
                if (ready) sent++
            }
        }
        return X11TextResult(sent, unsupported, ready)
    }

    /**
     * Movimiento relativo del puntero (joystick de cámara) con **XTEST relativo**
     * (`MotionNotify`, `detail=1`). No usa `XWarpPointer` ni una posición
     * rastreada: al depender sólo del desplazamiento, no salta cuando el juego
     * recentra el cursor ni al alternar entre el táctil y el joystick.
     */
    fun moveRel(dx: Int, dy: Int) {
        if ((dx == 0 && dy == 0) || !ready || closed) return
        val schedule = synchronized(motionLock) {
            pendingRelX = (pendingRelX + dx).coerceIn(-MAX_PENDING_DELTA, MAX_PENDING_DELTA)
            pendingRelY = (pendingRelY + dy).coerceIn(-MAX_PENDING_DELTA, MAX_PENDING_DELTA)
            if (motionScheduled) false else {
                motionScheduled = true
                true
            }
        }
        if (schedule) {
            try {
                motionWorker.execute {
                    try {
                        drainRelativeMotion()
                    } catch (error: Exception) {
                        synchronized(motionLock) {
                            pendingRelX = 0L
                            pendingRelY = 0L
                            motionScheduled = false
                        }
                        Log.e(TAG, "Fallo del worker de movimiento X11", error)
                    }
                }
            } catch (_: RejectedExecutionException) {
                synchronized(motionLock) {
                    pendingRelX = 0L
                    pendingRelY = 0L
                    motionScheduled = false
                }
            }
        }
    }

    /** Un solo trabajo pendiente; cada paquete XTEST conserva límites de 16 bits. */
    private fun drainRelativeMotion() {
        while (true) {
            val delta = synchronized(motionLock) {
                if (closed || !ready || (pendingRelX == 0L && pendingRelY == 0L)) {
                    pendingRelX = 0L
                    pendingRelY = 0L
                    motionScheduled = false
                    return
                }
                val dx = pendingRelX.coerceIn(-32767L, 32767L).toInt()
                val dy = pendingRelY.coerceIn(-32767L, 32767L).toInt()
                pendingRelX -= dx
                pendingRelY -= dy
                dx to dy
            }
            fakeInput(TYPE_MOTION, 1, rootWindow, delta.first, delta.second)
        }
    }

    /**
     * Da el foco de entrada a la ventana del escritorio de Wine (la última hija
     * del root). Xvfb no tiene gestor de ventanas: sin esto el foco queda en
     * `PointerRoot` y las teclas pueden perderse. También centra el puntero una
     * sola vez para que los clics absolutos caigan dentro del juego.
     */
    fun focusGameWindow(): Boolean {
        if (!ready && !connect()) return false
        val o = out ?: return false
        val i = ins ?: return false
        return synchronized(lock) {
            try {
                var win = gameWindow
                if (win == 0) win = topmostChild(o, i)
                if (win != 0) {
                    gameWindow = win
                    o.write(
                        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                            put(42)                 // XSetInputFocus
                            put(2)                  // RevertToParent
                            putShort(3)             // 12 B / 4
                            putInt(win)             // window
                            putInt(0)               // time = CurrentTime
                        }.array()
                    )
                    o.flush()
                }
                if (!didInitialWarp && screenW > 0 && screenH > 0) {
                    didInitialWarp = true
                    cursorX = screenW / 2
                    cursorY = screenH / 2
                    warp(o, cursorX, cursorY)
                    Log.i(
                        TAG,
                        "foco en win=0x${win.toString(16)}; puntero centrado ${screenW}x$screenH",
                    )
                } else if (win != 0) {
                    Log.i(TAG, "foco en win=0x${win.toString(16)}")
                }
                true
            } catch (e: IOException) {
                onBroken(e)
                false
            }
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
        val i = ins ?: return null
        val req = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(38)                      // XQueryPointer
            put(0)
            putShort(2)                  // 8 B / 4
            putInt(rootWindow)
        }.array()
        return synchronized(lock) {
            try {
                o.write(req); o.flush()
                val rep = readExact(i, 32)
                u16(rep, 16) to u16(rep, 18)
            } catch (e: IOException) {
                onBroken(e)
                null
            }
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
        send(req)
    }

    /** GetGeometry(10) del root: tamaño autoritativo de la pantalla. */
    private fun queryRootGeometry(o: OutputStream, i: InputStream) {
        o.write(
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(14)                  // XGetGeometry
                put(0)
                putShort(2)
                putInt(rootWindow)
            }.array()
        )
        o.flush()
        val rep = readExact(i, 32)
        if ((rep[0].toInt() and 0xff) != 1) return
        val w = u16(rep, 16)
        val h = u16(rep, 18)
        if (w > 0 && h > 0) {
            screenW = w
            screenH = h
        }
    }

    /** QueryTree(root) -> última hija (la ventana más reciente = escritorio Wine). */
    private fun topmostChild(o: OutputStream, i: InputStream): Int {
        o.write(
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(15)                  // XQueryTree
                put(0)
                putShort(2)
                putInt(rootWindow)
            }.array()
        )
        o.flush()
        val rep = readExact(i, 32)
        if ((rep[0].toInt() and 0xff) != 1) return 0
        val count = u16(rep, 16)
        if (count <= 0) return 0
        val children = readExact(i, count * 4)
        return ByteBuffer.wrap(children).order(ByteOrder.LITTLE_ENDIAN)
            .getInt((count - 1) * 4)
    }

    private fun warp(o: OutputStream, x: Int, y: Int) {
        val req = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(41); put(0); putShort(6)      // XWarpPointer
            putInt(0)                        // src_w = None
            putInt(rootWindow)               // dst_w = root
            putShort(0); putShort(0)         // src_x, src_y
            putShort(0); putShort(0)         // src_width, src_height
            putShort(x.toShort()); putShort(y.toShort())  // dst_x, dst_y
        }.array()
        o.write(req)
        o.flush()
    }

    /** Escritura con detección de desconexión (nunca reconecta en el hilo de UI). */
    private fun send(req: ByteArray): Boolean {
        if (!ready) return false
        val o = out ?: return false
        return try {
            synchronized(lock) { o.write(req); o.flush() }
            true
        } catch (e: IOException) {
            onBroken(e)
            false
        }
    }

    private fun onBroken(e: Throwable) {
        Log.w(TAG, "X caído (${e.message}); se reconectará")
        markBroken()
    }

    /** Cierra el socket y deja la instancia lista para [connect] de nuevo. */
    private fun markBroken() {
        synchronized(lock) {
            ready = false
            runCatching { socket?.close() }
            socket = null
            ins = null
            out = null
            gameWindow = 0
        }
    }

    /** Cierra definitivamente (fin de sesión). */
    fun close() {
        closed = true
        motionWorker.shutdownNow()
        synchronized(motionLock) {
            pendingRelX = 0L
            pendingRelY = 0L
        }
        Log.i(TAG, "close()")
        markBroken()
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

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    companion object {
        private const val TAG = "XInput"
        private const val MAX_PENDING_DELTA = 65_536L
        private const val TYPE_KEY_PRESS = 2
        private const val TYPE_KEY_RELEASE = 3
        private const val TYPE_BUTTON_PRESS = 4
        private const val TYPE_BUTTON_RELEASE = 5
        private const val TYPE_MOTION = 6
    }
}

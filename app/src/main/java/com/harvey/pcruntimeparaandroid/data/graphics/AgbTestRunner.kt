package com.harvey.pcruntimeparaandroid.data.graphics

import android.content.Context
import java.io.File

/**
 * Runs the AGB host plus one end-to-end frame through the socket protocol.
 *
 * This is the Bionic-side rehearsal of the glibc guest: same protocol, same
 * shared-memory fd passing and the same guest-computed geometry/SPIR-V. The
 * resulting PPM stays in `files/agb/` so it can be pulled with ADB.
 */
internal object AgbTestRunner {

    fun run(context: Context): String {
        val dir = File(context.filesDir, "agb")
        if (!dir.exists() && !dir.mkdirs()) return "AGB|fail=agb-dir"
        val socket = File(dir, "host.sock")
        val ppm = File(dir, "triangle-bionic.ppm")

        if (!AgbBridge.start(socket.absolutePath)) {
            return "AGB|fail=host-start|socket=${socket.absolutePath}"
        }
        val physical = AgbBridge.physical()
        val rendered = AgbBridge.selfTest(socket.absolutePath, ppm.absolutePath)
        return physical + "\n" + rendered
    }
}

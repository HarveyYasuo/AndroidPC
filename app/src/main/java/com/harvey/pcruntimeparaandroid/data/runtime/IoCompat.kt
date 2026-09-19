package com.harvey.pcruntimeparaandroid.data.runtime

import java.io.File
import java.io.FileInputStream

/**
 * Lee hasta [n] bytes del inicio de [file].
 *
 * Sustituye a `InputStream.readNBytes` (API 33) para no depender de esa API y
 * funcionar desde minSdk 26.
 */
fun readHead(file: File, n: Int): ByteArray {
    FileInputStream(file).use { ins ->
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = ins.read(buf, read, n - read)
            if (r < 0) break
            read += r
        }
        return if (read == n) buf else buf.copyOf(read)
    }
}

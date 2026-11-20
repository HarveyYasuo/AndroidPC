package com.harvey.pcruntimeparaandroid.data.display

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Summarizes a completed xwd dump without loading the full image. */
internal fun describeXwdCapture(file: File, expectedColor: Int): String = try {
    RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        if (length < 100) return@use "XWD incompleto ($length bytes)"
        // XWD v7 has a big-endian header. The image byte order is stored separately.
        val header = IntArray(20) { input.readInt() }
        val width = header[4]
        val height = header[5]
        val depth = header[3]
        val byteOrder = header[7]
        val bitsPerPixel = header[11]
        val pixelBytes = bitsPerPixel / 8
        val stride = header[12]
        val masks = header.sliceArray(14..16)
        val shifts = masks.map(Integer::numberOfTrailingZeros)
        val rgbMask = masks[0] or masks[1] or masks[2]
        val format = "${width}x$height profundidad=$depth bpp=$bitsPerPixel stride=$stride orden=$byteOrder"
        if (header[1] != 7 || header[2] != 2 || header[6] != 0 || width <= 0 || height <= 0 ||
            depth !in 24..32 || bitsPerPixel !in listOf(24, 32) || byteOrder !in 0..1 ||
            stride < width.toLong() * pixelBytes || Integer.bitCount(rgbMask) != 24 ||
            masks.indices.any { masks[it] ushr shifts[it] != 0xff } ||
            (pixelBytes == 3 && rgbMask ushr 24 != 0)
        ) {
            val rgb = masks.joinToString("/") { "%08x".format(it) }
            return@use "XWD no compatible ($format, v=${header[1]}, tipo=${header[2]}, RGB=$rgb)"
        }

        // The optional map contains 12 bytes per entry. Pixel rows follow it.
        val imageOffset = header[0] + 12L * header[19]
        val expectedLength = imageOffset + stride.toLong() * height
        if (header[0] < 100 || header[19] < 0 || expectedLength != length) {
            return@use "XWD tamaño incoherente ($length bytes, esperado=$expectedLength; $format)"
        }

        var matched = 0
        var center = 0
        for (row in 1..5) {
            val y = height.toLong() * row / 6
            for (column in 1..5) {
                val x = width.toLong() * column / 6
                input.seek(imageOffset + stride * y + pixelBytes * x)
                var packed = 0
                repeat(pixelBytes) { byte ->
                    val shift = if (byteOrder == 0) byte * 8 else (pixelBytes - byte - 1) * 8
                    packed = packed or (input.readUnsignedByte() shl shift)
                }
                val red = (packed and masks[0]) ushr shifts[0]
                val green = (packed and masks[1]) ushr shifts[1]
                val blue = (packed and masks[2]) ushr shifts[2]
                val color = (red shl 16) or (green shl 8) or blue
                if (color == expectedColor) matched++
                if (row == 3 && column == 3) center = color
            }
        }
        "$matched/25 (centro=#${"%06x".format(center)})"
    }
} catch (_: IOException) {
    if (file.exists()) "XWD ilegible" else "XWD ausente"
}

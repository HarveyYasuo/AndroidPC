package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.display.describeXwdCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File

class XwdCaptureTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun readsLittleEndianPixelsWithAColorMap() {
        val capture = writeCapture(32, byteOrder = 0, colors = 2)
        assertEquals("25/25 (centro=#1234ab)", describeXwdCapture(capture, 0x1234ab))
        assertEquals("0/25 (centro=#1234ab)", describeXwdCapture(capture, 0xff00ff))
    }

    @Test fun readsPackedBigEndianPixelsWithRowPadding() {
        val capture = writeCapture(24, byteOrder = 1)
        assertEquals("25/25 (centro=#1234ab)", describeXwdCapture(capture, 0x1234ab))
    }

    @Test fun distinguishesMissingShortAndTruncatedImages() {
        val missing = File(temporary.root, "missing.xwd")
        assertEquals("XWD ausente", describeXwdCapture(missing, 0))
        val short = temporary.newFile().apply { writeBytes(ByteArray(20)) }
        assertEquals("XWD incompleto (20 bytes)", describeXwdCapture(short, 0))
        val truncated = writeCapture(32, byteOrder = 0, truncate = true)
        assertTrue(describeXwdCapture(truncated, 0).startsWith("XWD tamaño incoherente"))
    }

    @Test fun reportsUnsupportedPixelLayouts() {
        val capture = writeCapture(16, byteOrder = 0)
        assertTrue(describeXwdCapture(capture, 0).startsWith("XWD no compatible"))
    }

    private fun writeCapture(bpp: Int, byteOrder: Int, colors: Int = 0, truncate: Boolean = false): File {
        val width = 7
        val height = 9
        val pixelBytes = bpp / 8
        val stride = (width * pixelBytes + 3) and 3.inv()
        val name = "qa\u0000".toByteArray()
        val header = intArrayOf(
            100 + name.size, 7, 2, 24, width, height, 0, byteOrder, 32, byteOrder, 32, bpp,
            stride, 4, 0xff0000, 0x00ff00, 0x0000ff, 8, 256, colors, width, height, 0, 0, 0,
        )
        val row = ByteArray(stride)
        for (column in 0 until width) {
            repeat(pixelBytes) { byte ->
                val shift = if (byteOrder == 0) byte * 8 else (pixelBytes - byte - 1) * 8
                row[column * pixelBytes + byte] = (0x1234ab shr shift).toByte()
            }
        }
        return temporary.newFile().also { file ->
            DataOutputStream(file.outputStream()).use { output ->
                header.forEach(output::writeInt)
                output.write(name)
                output.write(ByteArray(colors * 12))
                repeat(height) { y ->
                    val count = if (truncate && y == height - 1) stride - 1 else stride
                    output.write(row, 0, count)
                }
            }
        }
    }
}

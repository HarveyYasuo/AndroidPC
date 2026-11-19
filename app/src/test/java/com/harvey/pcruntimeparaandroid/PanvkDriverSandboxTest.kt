package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.PanvkDriverSandbox
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanvkDriverSandboxTest {
    private fun elf(machine: Int = 183, libc: Boolean = true): File {
        val file = File.createTempFile("panvk-elf-", ".so")
        file.deleteOnExit()
        val body = ByteArray(2048)
        body[0] = 0x7f
        body[1] = 'E'.code.toByte()
        body[2] = 'L'.code.toByte()
        body[3] = 'F'.code.toByte()
        body[4] = 2 // 64 bit
        body[5] = 1 // little endian
        body[16] = 3 // ET_DYN
        body[18] = machine.toByte()
        if (libc) "libc.so.6".toByteArray().copyInto(body, 1020)
        file.writeBytes(body)
        return file
    }

    @Test fun recognizesRequiredAarch64GlibcMarkers() {
        val file = elf()
        try {
            assertTrue(PanvkDriverSandbox.isAarch64GlibcElf(file))
        } finally { file.delete() }
    }

    @Test fun rejectsWrongArchitectureAndMissingLibc() {
        val wrong = elf(machine = 62)
        val noLibc = elf(libc = false)
        try {
            assertFalse(PanvkDriverSandbox.isAarch64GlibcElf(wrong))
            assertFalse(PanvkDriverSandbox.isAarch64GlibcElf(noLibc))
        } finally {
            wrong.delete()
            noLibc.delete()
        }
    }
}

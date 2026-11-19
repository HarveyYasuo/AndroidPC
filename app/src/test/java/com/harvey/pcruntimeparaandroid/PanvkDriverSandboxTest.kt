package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.PanvkElf
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PanvkDriverSandboxTest {
    @get:Rule val temp = TemporaryFolder()

    // A sectionless ELF fixture: the loader uses program headers, not section names.
    private fun elf(vararg dependencies: String): ByteBuffer {
        val elf = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
        elf.putInt(0, 0x464c457f)
        elf.put(4, 2).put(5, 1).put(6, 1)
        elf.putShort(16, 3).putShort(18, 183).putInt(20, 1)
        elf.putLong(32, 64).putShort(52, 64).putShort(54, 56).putShort(56, 2)
        // PT_LOAD with a nonzero virtual address and PT_DYNAMIC within it.
        elf.putInt(64, 1).putLong(80, 0x1000).putLong(96, 2048).putLong(104, 2048)
        val dynamicSize = 16L * (dependencies.size + 3)
        elf.putInt(120, 2).putLong(128, 256).putLong(136, 0x1100)
        elf.putLong(152, dynamicSize).putLong(160, dynamicSize)
        elf.position(256)
        var offset = 1
        for (needed in dependencies) {
            elf.putLong(1).putLong(offset.toLong())
            val bytes = needed.toByteArray(Charsets.US_ASCII)
            bytes.copyInto(elf.array(), 1024 + offset)
            offset += bytes.size + 1
        }
        elf.putLong(5).putLong(0x1400)
        elf.putLong(10).putLong(offset.toLong())
        elf.putLong(0).putLong(0)
        return elf
    }

    private fun file(elf: ByteBuffer): File = temp.newFile().apply { writeBytes(elf.array()) }

    @Test fun readsNeededLibrariesThroughProgramHeaders() {
        assertEquals(
            listOf("libc.so.6", "libdrm.so.2", "libxcb.so.1"),
            PanvkElf.neededLibraries(file(elf("libc.so.6", "libdrm.so.2", "libxcb.so.1"))),
        )
    }

    @Test fun rejectsWrongArchitectureAndExecutableWithInterpreter() {
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6").putShort(18, 62))))
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6").putInt(176, 3).putShort(56, 3))))
    }

    @Test fun rejectsFakeGlibcMarkerAndBionicDependencies() {
        val bionic = elf("libc.so")
        "libc.so.6".toByteArray().copyInto(bionic.array(), 1900)
        assertNull(PanvkElf.neededLibraries(file(bionic)))
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6", "libnativewindow.so"))))
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6", "/vendor/lib64/libmali.so"))))
    }

    @Test fun rejectsMalformedDynamicMetadata() {
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6").putLong(128, Long.MAX_VALUE))))
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6").putLong(264, 9999))))
        assertNull(PanvkElf.neededLibraries(file(elf("libc.so.6").putLong(280, 0x7fff))))
    }

    @Test fun rejectsRunpathEvenWithValidGlibcDependencyAndTerminator() {
        val withRunpath = elf("libc.so.6")
            .putLong(152, 80).putLong(160, 80)
            .putLong(304, 29).putLong(312, 1)
        assertNull(PanvkElf.neededLibraries(file(withRunpath)))
    }
}

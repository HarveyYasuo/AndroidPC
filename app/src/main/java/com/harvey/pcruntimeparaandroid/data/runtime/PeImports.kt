package com.harvey.pcruntimeparaandroid.data.runtime

import java.io.File
import java.io.RandomAccessFile

/**
 * Lector mínimo de la tabla de importaciones de un PE (para diagnosticar
 * `c0000135 / STATUS_DLL_NOT_FOUND` sin adivinar qué DLL falta).
 */
object PeImports {

    data class Info(
        val machine: Int,
        val is64Bit: Boolean,
        val dlls: List<String>,
        val imageBase: Long = 0,
        val sizeOfImage: Long = 0,
        val entryPoint: Long = 0,
        val subsystem: Int = 0,
        val sections: Int = 0,
    ) {
        val archLabel: String
            get() = when (machine) {
                0x8664 -> "x86_64"
                0x14c -> "i386"
                0xaa64 -> "arm64"
                else -> "0x%x".format(machine)
            }
    }

    fun analyze(file: File): Info? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 0x40) return null
            val eLfanew = raf.readU32At(0x3C)
            if (u32(raf, eLfanew.toLong()) != 0x00004550L) return null // "PE\0\0"
            val coff = eLfanew.toLong() + 4
            val machine = u16(raf, coff).toInt()
            val sections = u16(raf, coff + 2).toInt()
            val optSize = u16(raf, coff + 16).toInt()
            val opt = coff + 20
            val magic = u16(raf, opt).toInt()
            val is64 = magic == 0x20B
            val entryPoint = u32(raf, opt + 16)
            val imageBase = if (is64) raf.readU64(opt + 24) else u32(raf, opt + 28)
            val sizeOfImage = u32(raf, opt + 56)
            val subsystem = u16(raf, opt + 68).toInt()
            val base = Info(machine, is64, emptyList(), imageBase, sizeOfImage, entryPoint, subsystem, sections)
            // Directorio de importación (índice 1).
            val ddBase = if (is64) opt + 112 else opt + 96
            val importRva = u32(raf, ddBase + 1 * 8).toLong()
            if (importRva == 0L) return base

            // Cabeceras de sección para mapear RVA → offset.
            val secBase = opt + optSize
            data class Sec(val va: Long, val vsize: Long, val raw: Long, val rsize: Long)
            val secs = ArrayList<Sec>(sections)
            for (i in 0 until sections) {
                val s = secBase + i * 40L
                secs += Sec(
                    va = u32(raf, s + 12).toLong(),
                    vsize = u32(raf, s + 8).toLong(),
                    raw = u32(raf, s + 20).toLong(),
                    rsize = u32(raf, s + 16).toLong(),
                )
            }
            fun rvaToOffset(rva: Long): Long {
                secs.firstOrNull { rva >= it.va && rva < it.va + maxOf(it.vsize, it.rsize) }?.let {
                    return it.raw + (rva - it.va)
                }
                return rva // ya es un offset de fichero en cabeceras
            }

            val dlls = ArrayList<String>()
            var desc = rvaToOffset(importRva)
            val limit = minOf(raf.length(), desc + 20L * 4096)
            while (desc + 20 <= limit) {
                val nameRva = u32(raf, desc + 12).toLong()
                val oft = u32(raf, desc).toLong()
                val ft = u32(raf, desc + 16).toLong()
                if (nameRva == 0L && oft == 0L && ft == 0L) break
                if (nameRva != 0L) dlls += raf.readCString(rvaToOffset(nameRva), 256)
                desc += 20
            }
            base.copy(dlls = dlls.filter { it.isNotBlank() })
        }
    }.getOrNull()

    private fun RandomAccessFile.readU64(off: Long): Long {
        var v = 0L
        for (i in 0 until 8) v = v or (u32(this, off + i * 4) shl (32 * i))
        return v
    }

    private fun u16(raf: RandomAccessFile, off: Long): Int {
        raf.seek(off)
        return (raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8))
    }

    private fun u32(raf: RandomAccessFile, off: Long): Long {
        raf.seek(off)
        var v = 0L
        for (i in 0 until 4) v = v or (raf.readUnsignedByte().toLong() shl (8 * i))
        return v
    }

    private fun RandomAccessFile.readU32At(off: Int): Int = u32(this, off.toLong()).toInt()

    private fun RandomAccessFile.readCString(off: Long, max: Int): String {
        seek(off)
        val sb = StringBuilder()
        for (i in 0 until max) {
            val b = read()
            if (b <= 0) break
            sb.append(b.toChar())
        }
        return sb.toString()
    }
}

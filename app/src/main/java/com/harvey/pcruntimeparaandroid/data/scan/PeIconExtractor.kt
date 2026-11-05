package com.harvey.pcruntimeparaandroid.data.scan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.RandomAccessFile

/**
 * Analizador de binarios PE (ejecutables Windows). Extrae:
 *  - la arquitectura (32 vs 64 bits) desde el header COFF.
 *  - el icono más grande incrustado en los recursos (RT_ICON) como Bitmap,
 *    para usarlo como portada del juego.
 */
class PeIconExtractor {

    data class Result(
        val isExecutable: Boolean,
        val is64Bit: Boolean,
        val icon: Bitmap?,
        val message: String? = null,
    )

    private class Section(
        val virtualAddress: Long,
        val virtualSize: Long,
        val rawSize: Long,
        val rawOffset: Long,
    )

    private class ResEntry(val id: Int, val isSubdir: Boolean, val link: Long)

    fun analyze(file: File): Result {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 64) return Result(false, false, null, "Fichero demasiado pequeño")
                val eLfanew = u32(raf, 0x3c)
                if (eLfanew == 0L || eLfanew + 24 > fileLen) return Result(false, false, null, "Sin cabecera PE")
                if (u32(raf, eLfanew) != 0x4550L) return Result(false, false, null, "No es un ejecutable PE")
                val machine = u16(raf, eLfanew + 4)
                val sectionCount = u16(raf, eLfanew + 6)
                val optionalHeaderSize = u16(raf, eLfanew + 20)
                val opt = eLfanew + 24
                val magic = u16(raf, opt)
                if (magic != 0x10bL && magic != 0x20bL) {
                    return Result(true, machine == 0x8664L, null, "Formato PE no reconocido")
                }

                val sections = ArrayList<Section>()
                var sec = opt + optionalHeaderSize
                for (i in 0 until sectionCount) {
                    sections.add(
                        Section(
                            virtualAddress = u32(raf, sec + 12),
                            virtualSize = u32(raf, sec + 8),
                            rawSize = u32(raf, sec + 16),
                            rawOffset = u32(raf, sec + 20),
                        )
                    )
                    sec += 40
                }

                fun rvaToOffset(rva: Long): Long {
                    for (s in sections) {
                        if (rva >= s.virtualAddress && rva < s.virtualAddress + s.virtualSize) {
                            val diff = rva - s.virtualAddress
                            if (diff < s.rawSize) return s.rawOffset + diff
                        }
                    }
                    return -1
                }

                val dirRva = opt + (if (magic == 0x20bL) 112L else 96L)
                val resRva = u32(raf, dirRva + 16)
                var icon: Bitmap? = null

                if (resRva != 0L) {
                    val rootOffset = rvaToOffset(resRva)
                    if (rootOffset >= 0) {
                        val resolver = ResourceResolver(raf, rootOffset, ::rvaToOffset)
                        val group = resolver.findGroupIcon()
                        if (group != null) {
                            val iconId = resolver.pickLargestGroupIcon(group)
                            if (iconId != null) {
                                val imageData = resolver.findIconData(iconId)
                                if (imageData != null) {
                                    icon = decodeIconImage(imageData)
                                }
                            }
                        }
                    }
                }

                Result(true, machine == 0x8664L, icon)
            }
        } catch (e: Exception) {
            Result(false, false, null, e.message)
        }
    }

    private inner class ResourceResolver(
        private val raf: RandomAccessFile,
        private val rootOffset: Long,
        private val rvaToOffset: (Long) -> Long,
    ) {

        private fun readDir(rel: Long): List<ResEntry> {
            try {
                // IMAGE_RESOURCE_DIRECTORY: 12 bytes de cabecera
                // (Characteristics, TimeDateStamp, Major/MinorVersion) y los
                // contadores recién en +12. Antes se leían en +0 y casi todos
                // los .exe devolvían 0 entradas → nunca se extraía el icono.
                raf.seek(rootOffset + rel + 12)
                val namedCount = readU16le()
                val idCount = readU16le()
                val count = namedCount + idCount
                if (count <= 0 || count > 512) return emptyList()
                val entries = ArrayList<ResEntry>(count)
                for (i in 0 until count) {
                    // readInt() de RandomAccessFile es big-endian; el PE es LE.
                    val id = readI32le()
                    val linkRaw = readI32le().toLong() and 0xFFFFFFFFL
                    entries.add(ResEntry(id, (linkRaw and 0x80000000L) != 0L, linkRaw and 0x7FFFFFFFL))
                }
                return entries
            } catch (e: Exception) {
                return emptyList()
            }
        }

        private fun readData(rel: Long): ByteArray? {
            try {
                raf.seek(rootOffset + rel)
                val rva = readI32le().toLong() and 0xFFFFFFFFL
                val size = readI32le().toLong() and 0xFFFFFFFFL
                if (rva == 0L || size <= 0L || size > 8L * 1024L * 1024L) return null
                val off = rvaToOffset(rva)
                if (off < 0L) return null
                val bytes = ByteArray(size.toInt())
                raf.seek(off)
                raf.readFully(bytes)
                return bytes
            } catch (e: Exception) {
                return null
            }
        }

        private fun readU16le(): Int =
            raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8)

        private fun readI32le(): Int =
            raf.readUnsignedByte() or
                (raf.readUnsignedByte() shl 8) or
                (raf.readUnsignedByte() shl 16) or
                (raf.readUnsignedByte() shl 24)

        /**
         * Lee la hoja de datos de un recurso de 3 niveles:
         * nivel 0 = tipo (3 = RT_ICON), nivel 1 = id del icono, nivel 2 = idioma.
         */
        fun findIconData(iconId: Int): ByteArray? {
            val level0 = readDir(0L)
            val typeEntry = level0.firstOrNull { it.id == 3 && it.isSubdir } ?: return null
            val level1 = readDir(typeEntry.link)
            val idEntry = level1.firstOrNull { it.id == iconId && it.isSubdir } ?: return null
            val level2 = readDir(idEntry.link)
            val lang = level2.firstOrNull { !it.isSubdir } ?: return null
            return readData(lang.link)
        }

        /** Recupera el grupo de iconos: nivel 0 = 14 (RT_GROUP_ICON), nivel 1 = grupo, nivel 2 = idioma. */
        fun findGroupIcon(): ByteArray? {
            val level0 = readDir(0L)
            val type14 = level0.firstOrNull { it.id == 14 && it.isSubdir } ?: return null
            val groups = readDir(type14.link)
            val selected = groups.firstOrNull { it.isSubdir } ?: return null
            val languages = readDir(selected.link)
            val data = languages.firstOrNull { !it.isSubdir } ?: return null
            return readData(data.link)
        }

        /** Elige del GRPICONDIR la entrada con mayor área (0 = 256 px). Devuelve el id del recurso del icono. */
        fun pickLargestGroupIcon(groupBytes: ByteArray): Int? {
            if (groupBytes.size < 6) return null
            val count = readU16(groupBytes, 4)
            if (count <= 0 || count > 32) return null
            var bestId: Int? = null
            var bestArea = -1
            for (i in 0 until count) {
                val base = 6 + i * 14
                if (base + 14 > groupBytes.size) break
                val w = groupBytes[base].toInt() and 0xFF
                val h = groupBytes[base + 1].toInt() and 0xFF
                val id = readU16(groupBytes, base + 12)
                val area = (if (w == 0) 256 else w) * (if (h == 0) 256 else h)
                if (area > bestArea) {
                    bestArea = area
                    bestId = id
                }
            }
            return bestId
        }
    }

    // ------------------------------------------------------------------
    //  Decodificacion de la imagen del icono (PNG o BMP)
    // ------------------------------------------------------------------

    private fun decodeIconImage(data: ByteArray): Bitmap? {
        if (data.size >= 8 && data[0] == 0x89.toByte() &&
            data[1] == 0x50.toByte() && data[2] == 0x4E.toByte() && data[3] == 0x47.toByte()
        ) {
            // Algunos iconos (grandes) se almacenan directamente como PNG.
            return BitmapFactory.decodeByteArray(data, 0, data.size)
        }
        return decodeBmpIcon(data)
    }

    private fun decodeBmpIcon(d: ByteArray): Bitmap? {
        if (d.size < 40) return null
        val width = readI32(d, 4)
        var heightField = readI32(d, 8)
        if (width <= 0 || width > 512) return null
        val bpp = readU16(d, 14)
        if (bpp != 32 && bpp != 24 && bpp != 8 && bpp != 4 && bpp != 1) return null

        val topDown = heightField < 0
        val colorHeight = if (topDown) {
            heightField = -heightField
            heightField
        } else {
            // En iconos, la altura incluye la mascara AND (XOR + AND).
            heightField / 2
        }
        if (colorHeight <= 0 || colorHeight > 512) return null

        val rowStride = ((width * bpp + 7) / 8 + 3) / 4 * 4
        val maskStride = (width + 31) / 32 * 4
        val xorSize = rowStride * colorHeight
        val andOffset = 40 + xorSize

        // Paleta para iconos indexados (1, 4 u 8 bits). Hay juegos antiguos que
        // solo traen iconos de 16 colores.
        val paletteCount = if (bpp <= 8) 1 shl bpp else 0
        val palette: IntArray? = if (paletteCount > 0) {
            val pal = IntArray(paletteCount)
            for (i in 0 until paletteCount) {
                val p = 40 + i * 4
                if (p + 3 >= d.size) return null
                val b = d[p].toInt() and 0xFF
                val g = d[p + 1].toInt() and 0xFF
                val r = d[p + 2].toInt() and 0xFF
                pal[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            pal
        } else {
            null
        }

        val pixels = IntArray(width * colorHeight)
        var hasAlpha = false
        for (y in 0 until colorHeight) {
            val srcY = if (topDown) y else colorHeight - 1 - y
            val xorRow = 40 + srcY * rowStride
            for (x in 0 until width) {
                val color = when (bpp) {
                    32 -> {
                        val off = xorRow + x * 4
                        if (off + 3 >= d.size) continue
                        val a = d[off + 3].toInt() and 0xFF
                        if (a != 0) hasAlpha = true
                        (a shl 24) or
                            ((d[off + 2].toInt() and 0xFF) shl 16) or
                            ((d[off + 1].toInt() and 0xFF) shl 8) or
                            (d[off].toInt() and 0xFF)
                    }
                    24 -> {
                        val off = xorRow + x * 3
                        if (off + 2 >= d.size) continue
                        (0xFF shl 24) or
                            ((d[off + 2].toInt() and 0xFF) shl 16) or
                            ((d[off + 1].toInt() and 0xFF) shl 8) or
                            (d[off].toInt() and 0xFF)
                    }
                    8 -> {
                        val off = xorRow + x
                        if (off >= d.size) continue
                        palette?.get(d[off].toInt() and 0xFF) ?: 0xFF000000.toInt()
                    }
                    4 -> {
                        val off = xorRow + x / 2
                        if (off >= d.size) continue
                        val byte = d[off].toInt() and 0xFF
                        val index = if (x % 2 == 0) byte shr 4 else byte and 0x0F
                        palette?.get(index) ?: 0xFF000000.toInt()
                    }
                    else -> {
                        val off = xorRow + x / 8
                        if (off >= d.size) continue
                        val byte = d[off].toInt() and 0xFF
                        val index = (byte shr (7 - (x % 8))) and 1
                        palette?.get(index) ?: 0xFF000000.toInt()
                    }
                }
                val andByteIndex = andOffset + srcY * maskStride + x / 8
                val masked = if (andByteIndex < d.size) {
                    ((d[andByteIndex].toInt() shr (7 - (x % 8))) and 1) == 1
                } else false
                pixels[y * width + x] = if (masked) 0x00000000.toInt() else color
            }
        }

        // Iconos de 32 bits con alpha todo a 0: en la práctica son opacos.
        if (bpp == 32 && !hasAlpha) {
            for (i in pixels.indices) pixels[i] = pixels[i] or 0xFF000000.toInt()
        }

        return Bitmap.createBitmap(pixels, width, colorHeight, Bitmap.Config.ARGB_8888)
    }

    // ------------------------------------------------------------------
    //  Helpers little-endian
    // ------------------------------------------------------------------

    private fun u16(raf: RandomAccessFile, pos: Long): Long {
        raf.seek(pos)
        return (raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8)).toLong()
    }

    private fun u32(raf: RandomAccessFile, pos: Long): Long {
        raf.seek(pos)
        var v = 0L
        for (i in 0 until 4) v = v or (raf.readUnsignedByte().toLong() shl (8 * i))
        return v
    }

    private fun readU16(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

    private fun readI32(data: ByteArray, off: Int): Int =
        (data[off].toInt()) or
            ((data[off + 1].toInt()) shl 8) or
            ((data[off + 2].toInt()) shl 16) or
            ((data[off + 3].toInt()) shl 24)
}
package com.harvey.pcruntimeparaandroid.data.runtime

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads the Linux loader's metadata without mapping or executing the ICD. */
internal object PanvkElf {
    const val MAX_SIZE = 100L * 1024 * 1024
    private val soname = Regex("[A-Za-z0-9_+.-]+")
    private val androidLibraries = setOf(
        "libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so",
        "libnativewindow.so", "libc++_shared.so", "libsync.so",
    )

    private data class Segment(
        val type: Int,
        val offset: Long,
        val address: Long,
        val size: Long,
    ) {
        fun fileOffsetFor(at: Long, bytes: Long): Long? {
            if (at < address || bytes > size) return null
            val delta = at - address
            return if (delta <= size - bytes) offset + delta else null
        }
    }

    fun neededLibraries(file: File): List<String>? = try {
        if (!file.isFile) null else RandomAccessFile(file, "r").use(::inspect)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun inspect(input: RandomAccessFile): List<String>? {
        val length = input.length()
        if (length !in 64L..MAX_SIZE) return null
        val header = input.readAt(0, 64)
        if (header.getInt(0) != 0x464c457f || header[4].toInt() != 2 ||
            header[5].toInt() != 1 || header[6].toInt() != 1 ||
            header.getShort(16).toInt() != 3 || header.getShort(18).toInt() != 183 ||
            header.getInt(20) != 1 || header.getShort(52).toInt() != 64 ||
            header.getShort(54).toInt() != 56
        ) return null

        val programOffset = header.getLong(32)
        val count = header.getShort(56).toInt()
        if (count !in 1..128 || programOffset < 64 ||
            programOffset > length - count * 56L
        ) return null

        val segments = ArrayList<Segment>(count)
        repeat(count) { index ->
            val entry = input.readAt(programOffset + index * 56L, 56)
            val type = entry.getInt(0)
            if (type == 3) return null // PT_INTERP belongs to executables, not an ICD.
            if (type != 1 && type != 2) return@repeat
            val offset = entry.getLong(8)
            val address = entry.getLong(16)
            val size = entry.getLong(32)
            val memorySize = entry.getLong(40)
            if (offset < 0 || address < 0 || size < 0 || memorySize < size ||
                offset > length - size || address > Long.MAX_VALUE - memorySize
            ) return null
            segments += Segment(type, offset, address, size)
        }
        val load = segments.filter { it.type == 1 }
        val dynamic = segments.singleOrNull { it.type == 2 } ?: return null
        if (dynamic.size !in 16L..(64 * 1024L) || dynamic.size % 16 != 0L ||
            load.none { it.fileOffsetFor(dynamic.address, dynamic.size) == dynamic.offset }
        ) return null

        val entries = input.readAt(dynamic.offset, dynamic.size.toInt())
        val needed = ArrayList<Long>()
        var stringAddress: Long? = null
        var stringSize: Long? = null
        var terminated = false
        while (entries.hasRemaining()) {
            val tag = entries.long
            val value = entries.long
            when (tag) {
                0L -> { // DT_NULL
                    terminated = true
                    break
                }
                1L -> { // DT_NEEDED
                    if (needed.size == 128) return null
                    needed += value
                }
                5L -> { // DT_STRTAB
                    if (stringAddress != null) return null
                    stringAddress = value
                }
                10L -> { // DT_STRSZ
                    if (stringSize != null) return null
                    stringSize = value
                }
                // A single-library import cannot resolve private search paths or audit hooks.
                15L, 29L, 0x6ffffefbL, 0x6ffffefcL, 0x7ffffffdL, 0x7fffffffL -> return null
            }
        }
        if (!terminated || needed.isEmpty()) return null
        val address = stringAddress ?: return null
        val size = stringSize?.takeIf { it in 1L..(8 * 1024 * 1024L) } ?: return null
        val stringOffset = load.mapNotNull { it.fileOffsetFor(address, size) }
            .distinct().singleOrNull() ?: return null
        val strings = input.readAt(stringOffset, size.toInt()).array()
        val libraries = needed.map { index ->
            if (index !in 0 until size) return null
            val start = index.toInt()
            val end = (start until minOf(strings.size, start + 256))
                .firstOrNull { strings[it] == 0.toByte() } ?: return null
            String(strings, start, end - start, Charsets.US_ASCII)
                .takeIf(soname::matches) ?: return null
        }
        return libraries.takeIf { "libc.so.6" in it && it.none(androidLibraries::contains) }
    }

    private fun RandomAccessFile.readAt(offset: Long, size: Int): ByteBuffer {
        seek(offset)
        return ByteBuffer.wrap(ByteArray(size).also { readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
    }
}

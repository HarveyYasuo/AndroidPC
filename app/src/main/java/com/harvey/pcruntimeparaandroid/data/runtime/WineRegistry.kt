package com.harvey.pcruntimeparaandroid.data.runtime

/**
 * Ediciones de registro de Wine aplicables sobre un prefijo.
 * Se serializan como líneas de texto para persistirlas en DataStore y se
 * aplican con `regimporter` de Wine (archivo .reg o comandos "reg add").
 */
enum class RegistryType(val token: String, val regKeyword: String) {
    STRING("str", "REG_SZ"),
    DWORD("dword", "REG_DWORD"),
    BINARY("bin", "REG_BINARY"),
    MULTI("multi", "REG_MULTI_SZ"),
}

data class RegistryEdit(
    /** Ruta completa de la clave, p. ej. HKCU\Software\Wine\Direct3D. */
    val keyPath: String,
    val name: String,
    val type: RegistryType = RegistryType.STRING,
    val data: String,
)

/** Codificación "key|name|type|data" para persistencia en DataStore. */
object WineRegistry {

    private const val SEP = "\u0001"

    fun encode(edit: RegistryEdit): String =
        edit.keyPath + SEP + edit.name + SEP + edit.type.token + SEP + edit.data

    fun decode(line: String): RegistryEdit? {
        val parts = line.split(SEP)
        if (parts.size != 4) return null
        val type = RegistryType.entries.firstOrNull { it.token == parts[2] } ?: RegistryType.STRING
        return RegistryEdit(parts[0], parts[1], type, parts[3])
    }

    fun encodeAll(edits: List<RegistryEdit>): List<String> = edits.map { encode(it) }

    fun decodeAll(lines: List<String>): List<RegistryEdit> = lines.mapNotNull { decode(it) }

    /**
     * Comandos shell de Wine que aplican las ediciones en un prefijo.
     * Cada línea es `reg add <clave> /v <nombre> /t <tipo> /d <dato> /f`.
     */
    fun toShellMessages(edits: List<RegistryEdit>, quote: (String) -> String = { "\"${it.replace("\"", "\\\"")}\"" }): List<String> =
        edits.map { edit ->
            buildString {
                append("reg add ").append(quote(edit.keyPath))
                append(" /v ").append(quote(edit.name))
                append(" /t ").append(edit.type.regKeyword)
                append(" /d ").append(quote(edit.data))
                append(" /f")
            }
        }

    /**
     * Genera un archivo .reg (formato REGEDIT4) que aplica todas las ediciones
     * de una vez con `wine reg import <fichero>.reg`.
     */
    fun toRegImportFile(edits: List<RegistryEdit>): String {
        val sb = StringBuilder("REGEDIT4\n\n")
        edits.groupBy { it.keyPath }.forEach { (path, values) ->
            sb.append("[")
            sb.append(if (path.startsWith("HKCU")) "HKEY_CURRENT_USER\\" + path.removePrefix("HKCU\\")
                      else if (path.startsWith("HKLM")) "HKEY_LOCAL_MACHINE\\" + path.removePrefix("HKLM\\")
                      else path.removePrefix("HKEY_"))
            sb.append("]\n")
            values.forEach { edit ->
                when (edit.type) {
                    RegistryType.STRING -> sb.append("\"${edit.name}\"=\"${escape(edit.data)}\"\n")
                    RegistryType.DWORD -> sb.append("\"${edit.name}\"=dword:${dwordHex(edit.data)}\n")
                    RegistryType.BINARY -> sb.append("\"${edit.name}\"=hex:${edit.data.replace(" ", "")}\n")
                    RegistryType.MULTI -> sb.append("\"${edit.name}\"=hex(7):${utf16Hex(edit.data)}\n")
                }
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "")

    private fun dwordHex(data: String): String {
        val v = data.trim().toLongOrNull() ?: 0L
        return java.lang.String.format("%08x", v and 0xFFFFFFFFL)
    }

    private fun utf16Hex(data: String): String = buildString {
        val bytes = data.toByteArray(Charsets.UTF_16LE)
        for (i in bytes.indices) {
            if (i > 0) append(',')
            append(java.lang.String.format("%02x", bytes[i].toInt() and 0xFF))
        }
        append(",00,00")
    }
}
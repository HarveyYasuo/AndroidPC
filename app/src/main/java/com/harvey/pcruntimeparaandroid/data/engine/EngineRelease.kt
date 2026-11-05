package com.harvey.pcruntimeparaandroid.data.engine

/**
 * Versión publicable de un motor. Es el modelo del catálogo (no refleja
 * todavía el estado instalado, que se guarda en Room).
 */
data class EngineRelease(
    val kind: String,
    val version: String,
    val url: String,
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    /** Espejos adicionales; se prueban si [url] falla. Mismo artefacto. */
    val mirrors: List<String> = emptyList(),
    val format: ArchiveFormat = ArchiveFormat.TAR_GZ,
    /** ABI al que está dirigido el artefacto (null = neutral). */
    val abi: String? = null,
    /** SDK mínimo de Android exigido por el artefacto (0 = sin requisito). */
    val minSdk: Int = 0,
) {
    enum class ArchiveFormat(val label: String) {
        TAR_GZ("tar.gz"),
        TAR_ZST("tar.zst"),
        ZIP("zip"),
    }
}
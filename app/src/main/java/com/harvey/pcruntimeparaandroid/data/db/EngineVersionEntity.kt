package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Entity

/**
 * Versión de un motor instalada en el dispositivo. Solo puede haber una
 * versión activa por tipo de motor ([isActive]).
 */
@Entity(tableName = "engine_versions", primaryKeys = ["kind", "version"])
data class EngineVersionEntity(
    val kind: String,
    val version: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val installPath: String,
    val installedAt: Long,
    /** Marca temporal de la última verificación de integridad (-1 si nunca se verificó). */
    val verifiedAt: Long,
    val isActive: Boolean,
)
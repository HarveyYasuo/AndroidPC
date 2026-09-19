package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Informe de compatibilidad de un juego (Fase 11).
 *
 * Permite registrar cómo funciona cada título con el kit: versión probada,
 * estado, FPS observados, problemas encontrados y la solución aplicada.
 */
@Entity(
    tableName = "compatibility_reports",
    indices = [Index(value = ["gameName"])],
)
data class CompatibilityReportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Nombre del juego tal y como aparece en la biblioteca. */
    val gameName: String,
    /** Versión/capacidad probada (p.ej. "Steam", "v1.0", "GOG"). */
    val version: String? = null,
    /** Estado de compatibilidad. */
    val status: String = CompatibilityStatus.UNKNOWN.name,
    /** FPS medios registrados (null si no se conocen). */
    val fps: Int? = null,
    /** Problemas observados (errores, cuelgues, gráficos…). */
    val problems: String? = null,
    /** Solución aplicada para que funcione. */
    val solution: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

enum class CompatibilityStatus(val label: String) {
    WORKS("Funciona"),
    PARTIAL("Parcialmente"),
    BROKEN("No funciona"),
    UNKNOWN("Sin probar"),
}

fun compatibilityStatusOf(name: String?): CompatibilityStatus =
    CompatibilityStatus.entries.firstOrNull { it.name == name } ?: CompatibilityStatus.UNKNOWN
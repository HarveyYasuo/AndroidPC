package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Perfil de ejecución independiente de un juego. Cada juego puede tener varios
 * perfiles y solo uno activo ([activeProfileId] en [GameEntity]).
 *
 * Define cómo se lanzará la partida en fases posteriores: resolución, límite
 * de FPS, RAM virtual reservada para la emulación, versión concreta de cada
 * motor (Wine/Box64/DXVK/VKD3D) y variables de entorno adicionales.
 */
@Entity(
    tableName = "game_profiles",
    foreignKeys = [
        ForeignKey(
            entity = GameEntity::class,
            parentColumns = ["id"],
            childColumns = ["gameId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("gameId")]
)
data class GameProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val gameId: String,
    val name: String,
    val resolutionWidth: Int = 1280,
    val resolutionHeight: Int = 720,
    /** Límite de fotogramas por segundo; 0 = sin límite. */
    val fpsLimit: Int = 60,
    /** RAM virtual reservada para la emulación en GB; 0 = sin límite. */
    val virtualRamGb: Int = 6,
    /** "Auto", "Turnip", "Zink" o "VirGL". */
    val renderer: String = "Auto",
    /** Versión instalada a usar; null = usar la activa del Gestor de Motores. */
    val wineVersion: String? = null,
    val box64Version: String? = null,
    val dxvkVersion: String? = null,
    val vkd3dVersion: String? = null,
    val envVarsJson: String = "[]",
    // ------------------------------------------------------------------
    //  Box64 (caché de traducción, log y configuración por juego)
    // ------------------------------------------------------------------
    /** Guarda la caché de traducción JIT de Box64 dentro del prefijo. */
    val box64Cache: Boolean = true,
    /** Nivel de log de Box64: 0 (silencioso) .. 5 (máximo). */
    val box64LogLevel: Int = 0,
    /** Variables BOX64_ extra en formato JSON (idéntico a [envVarsJson]). */
    val box64EnvJson: String = "[]",
    val createdAt: Long,
)
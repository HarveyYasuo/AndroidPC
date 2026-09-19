package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Perfil de controles (touch, joystick, macros, gestos, gamepad) de un juego.
 * El layout completo se serializa como JSON en [layoutJson] mediante
 * `ControlCodec` (data/controls).
 */
@Entity(
    tableName = "control_profiles",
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
data class ControlProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val gameId: String,
    val name: String,
    val layoutJson: String,
    val createdAt: Long,
    val updatedAt: Long,
)
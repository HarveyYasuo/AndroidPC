package com.harvey.pcruntimeparaandroid.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Estado de multijugador/online de un juego. */
enum class OnlineStatus(val label: String) {
    /** Aún no se ha detectado ni indicado nada. */
    UNKNOWN("Sin comprobar"),
    /** El multijugador online funciona (comprobado por el usuario). */
    WORKS("Funciona"),
    /** Puede funcionar, pero con limitaciones (launchers, servidores propios…). */
    LIMITED("Limitado"),
    /** Anticheat/DRM impide el online bajo Wine (EAC, BattlEye…). */
    BLOCKED("No disponible"),
}

/** Un ejecutable seleccionable dentro de la carpeta de un juego. */
data class GameExecutable(
    val displayName: String,
    val uri: String,
    val isContentUri: Boolean,
    val sizeBytes: Long,
)

/**
 * Juego detectado en el dispositivo y almacenado en la biblioteca del launcher.
 * `id` es un hash estable derivado de la ubicación, de modo que re-escaneos no crean duplicados.
 */
@Entity(
    tableName = "games",
    indices = [Index(value = ["uri"], unique = true), Index(value = ["fileName"]), Index(value = ["isFavorite"])]
)
data class GameEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** Alias/traducción del título definido por el plugin Traductor. */
    val alias: String? = null,
    val fileName: String,
    val folderPath: String,
    val location: String,
    val uri: String,
    val isContentUri: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val iconPath: String?,
    val is64Bit: Boolean,
    val isFavorite: Boolean = false,
    /** Perfil de ejecución seleccionado para lanzar el juego. */
    val activeProfileId: Long? = null,
    /** Perfil de controles (overlay touch/joystick) seleccionado. */
    val activeControlProfileId: Long? = null,
    /** El usuario eligió el .exe principal a mano; los reescaneos lo respetan. */
    val customExecutable: Boolean = false,
    /** Estado de multijugador/online. */
    val onlineStatus: OnlineStatus = OnlineStatus.UNKNOWN,
    /** Nota libre sobre red/online (anticheats, servidores, etc.). */
    val networkNotes: String? = null,
    val addedAt: Long,
) {
    /** Título visible: el alias traducido si existe; si no, el nombre detectado. */
    val displayName: String get() = alias?.takeIf { it.isNotBlank() } ?: name
}
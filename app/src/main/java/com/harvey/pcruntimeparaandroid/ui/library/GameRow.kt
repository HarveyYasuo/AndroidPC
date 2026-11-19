package com.harvey.pcruntimeparaandroid.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.ui.common.GameIcon
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors

/** Fila de juego estilo Telegram: carátula circular + nombre/detalles + acciones. */
@Composable
fun TgGameRow(
    game: GameEntity,
    activeProfileName: String? = null,
    onOpen: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit,
    onLaunch: () -> Unit = {},
    onViewLog: () -> Unit = {},
    onControls: () -> Unit = {},
    onLaunchPanvk: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape),
        ) {
            GameIcon(
                iconPath = game.iconPath,
                name = game.displayName,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = game.displayName,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(if (game.is64Bit) "64 bits" else "32 bits")
                    if (game.folderPath.isNotEmpty()) append("  ·  ${game.folderPath}")
                },
                color = TgColors.Secondary,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (activeProfileName != null) {
                Text(
                    text = "Perfil: $activeProfileName",
                    color = TgColors.Accent,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (game.onlineStatus != com.harvey.pcruntimeparaandroid.data.db.OnlineStatus.UNKNOWN) {
                Text(
                    text = "Online: ${game.onlineStatus.label}",
                    color = when (game.onlineStatus) {
                        com.harvey.pcruntimeparaandroid.data.db.OnlineStatus.WORKS -> TgColors.Accent
                        com.harvey.pcruntimeparaandroid.data.db.OnlineStatus.LIMITED -> Color(0xFFFBBF24)
                        com.harvey.pcruntimeparaandroid.data.db.OnlineStatus.BLOCKED -> Color(0xFFF87171)
                        else -> TgColors.Secondary
                    },
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onToggleFavorite) {
            Icon(
                imageVector = if (game.isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                contentDescription = "Favorito",
                tint = if (game.isFavorite) TgColors.Accent else TgColors.Secondary,
            )
        }
        Box {
            IconButton(onClick = { menuExpanded = true }) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Más opciones", tint = TgColors.Secondary)
            }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                DropdownMenuItem(
                    text = { Text("Iniciar") },
                    leadingIcon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onLaunch()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Ver log") },
                    leadingIcon = { Icon(Icons.Filled.Schedule, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onViewLog()
                    },
                )
                if (onLaunchPanvk != null) {
                    DropdownMenuItem(
                        text = { Text("Probar con PanVK (QA)") },
                        onClick = {
                            menuExpanded = false
                            onLaunchPanvk()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Controles") },
                    leadingIcon = { Icon(Icons.Filled.Gamepad, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onControls()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Perfiles y ejecución") },
                    onClick = {
                        menuExpanded = false
                        onOpen()
                    },
                )
                DropdownMenuItem(
                    text = { Text(if (game.isFavorite) "Quitar de favoritos" else "Marcar favorito") },
                    onClick = {
                        menuExpanded = false
                        onToggleFavorite()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Eliminar de biblioteca") },
                    leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onDelete()
                    },
                )
            }
        }
    }
}

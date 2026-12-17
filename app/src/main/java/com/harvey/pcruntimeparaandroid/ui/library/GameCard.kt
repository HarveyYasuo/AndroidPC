package com.harvey.pcruntimeparaandroid.ui.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.OnlineStatus
import com.harvey.pcruntimeparaandroid.ui.common.GameIcon
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors

/**
 * Tarjeta de juego de la pantalla de inicio, inspirada en la biblioteca de
 * **GamesPC**: portada grande, borde neón cian→azul, esquinas redondeadas y una
 * franja inferior con nombre y datos del juego.
 */
@Composable
fun GameCard(
    game: GameEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val borderBrush = Brush.linearGradient(
        listOf(NeonCyan.copy(alpha = 0.85f), TgColors.Accent.copy(alpha = 0.65f)),
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .background(CardBackground)
            .border(BorderStroke(1.2.dp, borderBrush), shape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.94f)
                .background(
                    Brush.verticalGradient(
                        listOf(CoverTop, CoverBottom),
                    ),
                ),
        ) {
            GameIcon(
                iconPath = game.iconPath,
                name = game.displayName,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp),
                contentScale = ContentScale.Fit,
            )
            if (game.isFavorite) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = "Favorito",
                    tint = NeonCyan,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(16.dp),
                )
            }
            if (game.onlineStatus != OnlineStatus.UNKNOWN) {
                val color = when (game.onlineStatus) {
                    OnlineStatus.WORKS -> OnlineOk
                    OnlineStatus.LIMITED -> OnlineWarn
                    OnlineStatus.BLOCKED -> OnlineBad
                    else -> TgColors.Secondary
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (game.onlineStatus == OnlineStatus.BLOCKED) {
                            Icons.Filled.WifiOff
                        } else {
                            Icons.Filled.Wifi
                        },
                        contentDescription = if (game.onlineStatus == OnlineStatus.BLOCKED) {
                            "Sin conexión online"
                        } else {
                            "Disponible online"
                        },
                        tint = color,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (game.onlineStatus == OnlineStatus.BLOCKED) "Sin online" else "Online",
                        color = color,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Column(
            Modifier.padding(start = 11.dp, top = 8.dp, end = 11.dp, bottom = 10.dp),
        ) {
            Text(
                text = game.displayName,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = buildString {
                        append(if (game.is64Bit) "64 bits" else "32 bits")
                        append("  ·  ")
                        append(formatBytes(game.sizeBytes))
                    },
                    color = TgColors.Secondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "Jugar a ${game.displayName}",
                    tint = NeonCyan.copy(alpha = 0.9f),
                    modifier = Modifier.heightIn(min = 24.dp).size(24.dp),
                )
            }
        }
    }
}

private val CardBackground = Color(0xFF16212C)
private val CoverTop = Color(0xFF223A50)
private val CoverBottom = Color(0xFF0D1620)
private val NeonCyan = Color(0xFF22D3EE)
private val OnlineOk = Color(0xFF4ADE80)
private val OnlineWarn = Color(0xFFFBBF24)
private val OnlineBad = Color(0xFFF87171)

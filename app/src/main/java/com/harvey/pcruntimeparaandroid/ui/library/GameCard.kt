package com.harvey.pcruntimeparaandroid.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.OnlineStatus
import com.harvey.pcruntimeparaandroid.ui.common.GameIcon
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass

/**
 * Tarjeta de juego estilo Liquid Glass: superficie translúcida con reflejo
 * especular, cápsulas flotantes de estado y botón de inicio en vidrio.
 */
@Composable
fun GameCard(
    game: GameEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlass(shape = shape, fillAlpha = 0.50f)
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.96f)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            TgColors.Accent.copy(alpha = 0.14f),
                            Color(0xFF0A1623).copy(alpha = 0.72f),
                        ),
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
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(28.dp)
                        .liquidGlass(shape = CircleShape, selected = true, fillAlpha = 0.25f),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = "Favorito",
                        tint = NeonCyan,
                        modifier = Modifier.size(15.dp),
                    )
                }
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
                        .liquidGlass(shape = RoundedCornerShape(50), fillAlpha = 0.68f)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (game.onlineStatus == OnlineStatus.BLOCKED) {
                            Icons.Rounded.WifiOff
                        } else {
                            Icons.Rounded.Wifi
                        },
                        contentDescription = null,
                        tint = color,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (game.onlineStatus == OnlineStatus.BLOCKED) "Sin online" else "Online",
                        color = color,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Column(
            Modifier.padding(start = 12.dp, top = 9.dp, end = 12.dp, bottom = 11.dp),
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
                    .padding(top = 4.dp),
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
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .liquidGlass(shape = CircleShape, selected = true, fillAlpha = 0.28f),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

private val NeonCyan = Color(0xFF38BDF8)
private val OnlineOk = Color(0xFF4ADE80)
private val OnlineWarn = Color(0xFFFBBF24)
private val OnlineBad = Color(0xFFF87171)

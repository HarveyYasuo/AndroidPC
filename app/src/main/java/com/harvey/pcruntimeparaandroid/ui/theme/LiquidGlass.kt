package com.harvey.pcruntimeparaandroid.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Fondo ambiental profundo con halos de luz suaves para que las superficies
 * translúcidas de Liquid Glass tengan contraste y refracción real.
 */
@Composable
fun LiquidGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF07101B),
                        Color(0xFF0B1624),
                        Color(0xFF09121D),
                    ),
                ),
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF38BDF8).copy(alpha = 0.20f),
                        Color.Transparent,
                    ),
                    center = Offset(size.width * 0.14f, size.height * 0.08f),
                    radius = size.maxDimension * 0.48f,
                ),
                radius = size.maxDimension * 0.48f,
                center = Offset(size.width * 0.14f, size.height * 0.08f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF6366F1).copy(alpha = 0.16f),
                        Color.Transparent,
                    ),
                    center = Offset(size.width * 0.90f, size.height * 0.30f),
                    radius = size.maxDimension * 0.46f,
                ),
                radius = size.maxDimension * 0.46f,
                center = Offset(size.width * 0.90f, size.height * 0.30f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF22D3EE).copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
                    center = Offset(size.width * 0.45f, size.height * 0.92f),
                    radius = size.maxDimension * 0.44f,
                ),
                radius = size.maxDimension * 0.44f,
                center = Offset(size.width * 0.45f, size.height * 0.92f),
            )
        }
        content()
    }
}

/**
 * Superficie estilo Liquid Glass: relleno translúcido en capas + reflejo
 * especular diagonal en el borde superior izquierdo.
 */
fun Modifier.liquidGlass(
    shape: Shape = RoundedCornerShape(22.dp),
    selected: Boolean = false,
    tint: Color = if (selected) TgColors.Accent else Color(0xFF13263B),
    fillAlpha: Float = if (selected) 0.24f else 0.56f,
    borderWidth: Dp = 1.dp,
): Modifier {
    val fillBrush = Brush.linearGradient(
        colors = if (selected) {
            listOf(
                tint.copy(alpha = fillAlpha + 0.10f),
                tint.copy(alpha = fillAlpha),
                Color(0xFF0E2238).copy(alpha = 0.55f),
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.12f),
                tint.copy(alpha = fillAlpha),
                Color(0xFF0B1826).copy(alpha = (fillAlpha + 0.12f).coerceAtMost(0.85f)),
            )
        },
    )
    val rimBrush = Brush.linearGradient(
        colors = if (selected) {
            listOf(
                Color.White.copy(alpha = 0.46f),
                TgColors.Accent.copy(alpha = 0.55f),
                Color.White.copy(alpha = 0.14f),
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.30f),
                TgColors.Accent.copy(alpha = 0.14f),
                Color.White.copy(alpha = 0.06f),
            )
        },
    )
    return this
        .clip(shape)
        .background(brush = fillBrush, shape = shape)
        .border(width = borderWidth, brush = rimBrush, shape = shape)
}

/**
 * Contenedor squircle de vidrio para iconos modernos en filas y menús.
 */
@Composable
fun LiquidGlassIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 21.dp,
    tint: Color = TgColors.Accent,
    selected: Boolean = false,
) {
    Box(
        modifier = modifier
            .size(size)
            .liquidGlass(
                shape = RoundedCornerShape(13.dp),
                selected = selected,
                tint = tint,
                fillAlpha = if (selected) 0.24f else 0.38f,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

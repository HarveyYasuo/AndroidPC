package com.harvey.pcruntimeparaandroid.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Esquema oscuro estilo Telegram (colores muestreados de la referencia). */
private val DarkColorScheme = darkColorScheme(
    primary = TgColors.Accent,
    onPrimary = Color.White,
    secondary = TgColors.Accent,
    background = TgColors.Background,
    onBackground = Color.White,
    surface = TgColors.TopBar,
    onSurface = Color.White,
    surfaceVariant = TgColors.NavBar,
    onSurfaceVariant = TgColors.Secondary,
    surfaceContainerLowest = TgColors.Background,
    surfaceContainerLow = TgColors.NavBar,
    surfaceContainer = TgColors.NavBar,
    surfaceContainerHigh = TgColors.RowPressed,
    surfaceContainerHighest = TgColors.RowPressed,
    surfaceTint = TgColors.Accent,
    primaryContainer = TgColors.Accent,
    onPrimaryContainer = Color.White,
    secondaryContainer = TgColors.RowPressed,
    onSecondaryContainer = TgColors.Accent,
    tertiaryContainer = TgColors.RowPressed,
    onTertiaryContainer = TgColors.Accent,
    error = Color(0xFFFF6B63),
    errorContainer = Color(0xFF5C2B29),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = TgColors.Divider,
)

/** Esquema claro con la misma identidad azul de Telegram. */
private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0B72C4),
    onPrimary = Color.White,
    secondary = Color(0xFF0B72C4),
    onSecondary = Color.White,
    tertiary = Color(0xFF0B72C4),
    onTertiary = Color.White,
    background = Color(0xFFF5F7FA),
    onBackground = Color(0xFF131F2D),
    surface = Color.White,
    onSurface = Color(0xFF131F2D),
    surfaceVariant = Color(0xFFE7EEF5),
    onSurfaceVariant = Color(0xFF5B6B7C),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF0F4F8),
    surfaceContainer = Color(0xFFF5F7FA),
    surfaceContainerHigh = Color(0xFFE7EEF5),
    surfaceContainerHighest = Color(0xFFDCE5EE),
    surfaceTint = Color(0xFF2EADFF),
    primaryContainer = Color(0xFFD6ECFF),
    onPrimaryContainer = Color(0xFF063A63),
    secondaryContainer = Color(0xFFD6ECFF),
    onSecondaryContainer = Color(0xFF063A63),
    tertiaryContainer = Color(0xFFE3F0FA),
    onTertiaryContainer = Color(0xFF0B72C4),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFFC5D0DB),
    outlineVariant = Color(0xFFDCE5EE),
)

@Composable
fun PCRuntimeParaAndroidTheme(
    darkTheme: Boolean = true,
    // El diseño es oscuro estilo Telegram: no dejamos que el color dinámico lo pise.
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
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

private val LightColorScheme = lightColorScheme(
    primary = Purple40,
    secondary = PurpleGrey40,
    tertiary = Pink40

    /* Other default colors to override
    background = Color(0xFFFFFBFE),
    surface = Color(0xFFFFFBFE),
    onPrimary = Color.White,
    onSecondary = Color.White,
    onTertiary = Color.White,
    onBackground = Color(0xFF1C1B1F),
    onSurface = Color(0xFF1C1B1F),
    */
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
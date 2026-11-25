package com.harvey.pcruntimeparaandroid.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.TextButton
import com.harvey.pcruntimeparaandroid.ui.theme.LiquidGlassBackdrop
import com.harvey.pcruntimeparaandroid.ui.theme.LiquidGlassIconBadge
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import java.util.Locale

/** Busca la Activity que contiene este Context (para UMP, permisos, etc.). */
fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current != null) {
        if (current is Activity) return current
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}

/** Formatea bytes a una unidad legible (B, KB, MB, GB). */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var index = 0
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return String.format(Locale.getDefault(), "%.1f %s", value, units[index])
}

/**
 * Icono/portada de un juego. Muestra el PNG extraído del .exe (vía Coil) y,
 * si no existe, un placeholder con la inicial del nombre.
 */
@Composable
fun GameIcon(
    iconPath: String?,
    name: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val path = iconPath
    if (path != null && File(path).exists()) {
        val context = LocalContext.current
        val request = remember(path) {
            ImageRequest.Builder(context)
                .data(File(path))
                // Decodifica a 512 px como máximo: menos RAM por portada.
                .size(512)
                .crossfade(false)
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = name,
            modifier = modifier,
            contentScale = contentScale,
        )
    } else {
        Box(
            modifier = modifier
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = name.take(1).uppercase(),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Estado vacío con icono, título, descripción y una acción opcional. */
@Composable
fun EmptyState(    title: String,
    subtitle: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.SportsEsports,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (actionText != null && onAction != null) {
            Button(
                onClick = onAction,
                modifier = Modifier.padding(top = 16.dp),
            ) { Text(actionText) }
        }
    }
}
/**
 * Tarjeta que guia al usuario cuando falta el runtime. Explica donde esta el
 * boton de la barra superior (icono de arquitectura) y ofrece el mismo atajo.
 */@Composable
fun RuntimeMissingBanner(onDownload: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .liquidGlass(shape = RoundedCornerShape(18.dp), selected = true, fillAlpha = 0.18f)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiquidGlassIconBadge(icon = Icons.Rounded.Memory, selected = true)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = "Falta el runtime para jugar",
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Pulsa el icono de chip arriba (o toca Descargar): se bajan Wine, rootfs y drivers.",
                style = MaterialTheme.typography.bodySmall,
                color = TgColors.Secondary,
            )
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onDownload) {
            Text("Descargar", color = TgColors.Accent, fontWeight = FontWeight.SemiBold)
        }
    }
}
/**
 * Fondo opaco de marca que se pinta DEBAJO del anuncio app-open. El AdActivity
 * de AdMob es translucido: sin esto se veia la biblioteca detras del anuncio
 * (efecto de "app superpuesta al anuncio").
 */
@Composable
fun BrandSplash(modifier: Modifier = Modifier) {
    LiquidGlassBackdrop(modifier = modifier) {
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "AndroidPC",
                style = MaterialTheme.typography.headlineMedium,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Cargando...",
                style = MaterialTheme.typography.bodyMedium,
                color = TgColors.Secondary,
            )
        }
    }
}
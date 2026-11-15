package com.harvey.pcruntimeparaandroid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.R
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import androidx.compose.foundation.Image

/** Abre una URL externa (repositorio, Play, etc.) de forma tolerante a fallos. */
fun openExternal(context: android.content.Context, url: String) {
    runCatching {
        context.startActivity(
            android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse(url),
            ),
        )
    }
}

/** Pestañas de la navegación inferior. */
enum class TgTab(val label: String, val icon: ImageVector) {
    JUEGOS("Juegos", Icons.Filled.SportsEsports),
    BIBLIOTECA("Biblioteca", Icons.AutoMirrored.Filled.List),
    AJUSTES("Ajustes", Icons.Filled.Settings),
    PERFIL("Perfil", Icons.Filled.Person),
}

/** Avatar circular con el logo de la app sobre fondo azul (estilo Telegram). */
@Composable
fun TgAvatar(size: Int = 40) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(TgColors.Avatar),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.app_logo),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().clip(CircleShape),
        )
    }
}

/**
 * Barra superior estilo Telegram: avatar + título + buscador y acciones.
 * Si [searchActive] muestra un campo de texto en lugar del título.
 */
@Composable
fun TgTopBar(
    title: String,
    searchActive: Boolean,
    query: String,
    ready: Boolean,
    onQueryChange: (String) -> Unit,
    onSearchToggle: () -> Unit,
    /** Configuración automática completa del runtime (RootFS/Wine/motores). */
    onConfigure: () -> Unit,
    /** Opens the existing AndroidPC file manager. */
    onManageFiles: () -> Unit,
    manageSelected: Boolean,
    menuItems: List<Pair<String, () -> Unit>>,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(TgColors.TopBar)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TgAvatar()
        Spacer(Modifier.width(12.dp))
        if (searchActive) {
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 18.sp),
                cursorBrush = SolidColor(TgColors.Accent),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (query.isEmpty()) {
                        Text("Buscar juegos…", color = TgColors.Secondary, fontSize = 18.sp)
                    }
                    inner()
                },
            )
        } else {
            Text(
                text = title,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        IconButton(onClick = onSearchToggle, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Filled.Search, contentDescription = "Buscar", tint = Color.White)
        }
        // Icono de arquitectura: configura TODO de un toque. Verde = listo.
        IconButton(onClick = onConfigure, modifier = Modifier.size(44.dp)) {
            Icon(
                Icons.Filled.Memory,
                contentDescription = if (ready) "Listo para jugar" else "Configurar runtime",
                tint = if (ready) Color(0xFF22C55E) else TgColors.Secondary,
            )
        }
        // File management moved to the toolbar. The Games-tab shortcut now opens Steam Lite.
        IconButton(
            onClick = onManageFiles,
            modifier = Modifier.size(44.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.FolderOpen,
                contentDescription = "Gestionar archivos y almacenamiento",
                modifier = Modifier.size(24.dp),
                tint = if (manageSelected) TgColors.Accent else Color.White,
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Menú", tint = Color.White)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                menuItems.forEach { (label, action) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            menuOpen = false
                            action()
                        },
                    )
                }
            }
        }
    }
}

/** Cabecera de subpantalla estilo Telegram: botón atrás + título + acciones. */
@Composable
fun TgSubTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(TgColors.TopBar)
            .padding(start = if (onBack != null) 4.dp else 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Atrás",
                    tint = Color.White,
                )
            }
        }
        Text(
            text = title,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp,
            modifier = Modifier.weight(1f),
        )
        actions()
    }
}

/** Barra de navegación inferior con esquinas redondeadas y subrayado del activo. */
@Composable
fun TgBottomNav(
    current: TgTab,
    onSelect: (TgTab) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(TgColors.NavBar, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
            .navigationBarsPadding()
            .padding(top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TgTab.entries.forEach { t ->
            val selected = t == current
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .clickable { onSelect(t) }
                    .padding(vertical = 2.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (t == TgTab.PERFIL) {
                        TgAvatar(size = 26)
                    } else {
                        Icon(
                            imageVector = t.icon,
                            contentDescription = t.label,
                            tint = if (selected) TgColors.Accent else Color.White,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = t.label,
                    color = if (selected) TgColors.Accent else Color.White,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
                Spacer(Modifier.height(3.dp))
                // Subrayado del elemento activo (estilo Telegram).
                Box(
                    modifier = Modifier
                        .height(3.dp)
                        .width(26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) TgColors.Accent else Color.Transparent),
                )
            }
        }
    }
}

/** Fila de lista estilo Telegram: icono + título/subtítulo + acción. */
@Composable
fun TgRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = TgColors.Accent, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            if (subtitle != null) {
                Text(subtitle, color = TgColors.Secondary, fontSize = 14.sp)
            }
        }
        trailing?.invoke()
    }
}

/**
 * Estado vacío estilo Telegram: círculo con el logo, destellos y textos.
 */
@Composable
fun TgEmptyState(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(220.dp), contentAlignment = Alignment.Center) {
            // Destellos alrededor (8 rayas cortas, como en la referencia).
            Canvas(Modifier.fillMaxSize()) {
                val c = center
                val rCircle = size.minDimension * 0.29f
                val rIn = rCircle + size.minDimension * 0.06f
                val rOut = rCircle + size.minDimension * 0.13f
                val stroke = size.minDimension * 0.012f
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    val dx = kotlin.math.cos(a).toFloat()
                    val dy = kotlin.math.sin(a).toFloat()
                    drawLine(
                        color = TgColors.Accent,
                        start = Offset(c.x + dx * rIn, c.y + dy * rIn),
                        end = Offset(c.x + dx * rOut, c.y + dy * rOut),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(128.dp)
                    .clip(CircleShape)
                    .background(TgColors.EmptyCircle),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(78.dp).clip(CircleShape),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = title,
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = subtitle,
            color = TgColors.Secondary,
            fontSize = 17.sp,
            textAlign = TextAlign.Center,
        )
    }
}

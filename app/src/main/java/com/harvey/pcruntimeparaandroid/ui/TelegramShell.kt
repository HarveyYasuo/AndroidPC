package com.harvey.pcruntimeparaandroid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.R
import com.harvey.pcruntimeparaandroid.ui.theme.LiquidGlassIconBadge
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass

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

/** Pestañas de la navegación inferior con iconografía redondeada moderna. */
enum class TgTab(val label: String, val icon: ImageVector) {
    JUEGOS("Juegos", Icons.Rounded.SportsEsports),
    BIBLIOTECA("Biblioteca", Icons.Rounded.GridView),
    AJUSTES("Ajustes", Icons.Rounded.Tune),
    PERFIL("Perfil", Icons.Rounded.Person),
}

/** Avatar circular con el logo de la app y borde especular de vidrio. */
@Composable
fun TgAvatar(size: Int = 40) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(TgColors.Avatar)
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.55f),
                        TgColors.Accent.copy(alpha = 0.35f),
                        Color.White.copy(alpha = 0.12f),
                    ),
                ),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.app_logo),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape),
        )
    }
}

/**
 * Barra superior flotante Liquid Glass: avatar + título/buscador y botones en
 * cápsulas translúcidas.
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
    onOpenChat: () -> Unit = {},
    chatSelected: Boolean = false,
    menuItems: List<Pair<String, () -> Unit>>,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlass(shape = RoundedCornerShape(24.dp), fillAlpha = 0.62f)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TgAvatar(size = 36)
            Spacer(Modifier.width(10.dp))
            if (searchActive) {
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 17.sp),
                    cursorBrush = SolidColor(TgColors.Accent),
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (query.isEmpty()) {
                            Text("Buscar juegos…", color = TgColors.Secondary, fontSize = 17.sp)
                        }
                        inner()
                    },
                )
            } else {
                Text(
                    text = title,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 19.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            GlassActionIcon(
                icon = Icons.Rounded.Search,
                contentDescription = "Buscar",
                selected = searchActive,
                onClick = onSearchToggle,
            )
            Spacer(Modifier.width(4.dp))
            GlassActionIcon(
                icon = Icons.Rounded.FolderOpen,
                contentDescription = "Gestionar archivos y almacenamiento",
                selected = manageSelected,
                onClick = onManageFiles,
            )
            Spacer(Modifier.width(4.dp))
            GlassActionIcon(
                icon = Icons.Rounded.Memory,
                contentDescription = if (ready) "Listo para jugar" else "Configurar runtime",
                selected = ready,
                tint = if (ready) Color(0xFF4ADE80) else TgColors.Secondary,
                selectedTint = Color(0xFF22C55E),
                onClick = onConfigure,
            )
            Spacer(Modifier.width(4.dp))
            GlassActionIcon(
                icon = Icons.AutoMirrored.Rounded.Chat,
                contentDescription = "Chat general",
                selected = chatSelected,
                onClick = onOpenChat,
            )
            Spacer(Modifier.width(2.dp))
            Box {
                GlassActionIcon(
                    icon = Icons.Rounded.MoreVert,
                    contentDescription = "Menú",
                    selected = menuOpen,
                    onClick = { menuOpen = true },
                )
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
}

@Composable
private fun GlassActionIcon(
    icon: ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
    tint: Color = if (selected) TgColors.Accent else Color.White.copy(alpha = 0.9f),
    selectedTint: Color = TgColors.Accent,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .then(
                if (selected) {
                    Modifier.liquidGlass(
                        shape = CircleShape,
                        selected = true,
                        tint = selectedTint,
                        fillAlpha = 0.24f,
                    )
                } else {
                    Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.05f))
                },
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Cabecera flotante Liquid Glass para subpantallas. */
@Composable
fun TgSubTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlass(shape = RoundedCornerShape(22.dp), fillAlpha = 0.60f)
                .padding(start = if (onBack != null) 6.dp else 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Atrás",
                        tint = Color.White,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = title,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 19.sp,
                modifier = Modifier.weight(1f),
            )
            actions()
        }
    }
}

/** Dock flotante Liquid Glass con cápsula iluminada para la pestaña activa. */
@Composable
fun TgBottomNav(
    current: TgTab,
    onSelect: (TgTab) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlass(shape = RoundedCornerShape(28.dp), fillAlpha = 0.66f)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TgTab.entries.forEach { t ->
                val selected = t == current
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (selected) {
                                Modifier.liquidGlass(
                                    shape = RoundedCornerShape(22.dp),
                                    selected = true,
                                    fillAlpha = 0.24f,
                                )
                            } else {
                                Modifier.clip(RoundedCornerShape(22.dp))
                            },
                        )
                        .clickable { onSelect(t) }
                        .padding(vertical = 7.dp, horizontal = 4.dp),
                ) {
                    if (t == TgTab.PERFIL) {
                        TgAvatar(size = 24)
                    } else {
                        Icon(
                            imageVector = t.icon,
                            contentDescription = t.label,
                            tint = if (selected) TgColors.Accent else Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(23.dp),
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = t.label,
                        color = if (selected) TgColors.Accent else TgColors.Secondary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

/** Fila en cápsula de vidrio con icono en badge squircle moderno. */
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
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .liquidGlass(shape = RoundedCornerShape(18.dp), fillAlpha = 0.44f)
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiquidGlassIconBadge(icon = icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(subtitle, color = TgColors.Secondary, fontSize = 13.sp)
            }
        }
        trailing?.invoke()
    }
}

/**
 * Estado vacío Liquid Glass: orbe translúcido con destellos luminosos y texto.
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
        Box(Modifier.size(210.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val c = center
                val rCircle = size.minDimension * 0.29f
                val rIn = rCircle + size.minDimension * 0.06f
                val rOut = rCircle + size.minDimension * 0.13f
                val stroke = size.minDimension * 0.012f
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(TgColors.Accent.copy(alpha = 0.22f), Color.Transparent),
                        center = c,
                        radius = size.minDimension * 0.46f,
                    ),
                    radius = size.minDimension * 0.46f,
                    center = c,
                )
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    val dx = kotlin.math.cos(a).toFloat()
                    val dy = kotlin.math.sin(a).toFloat()
                    drawLine(
                        color = TgColors.Accent.copy(alpha = 0.75f),
                        start = Offset(c.x + dx * rIn, c.y + dy * rIn),
                        end = Offset(c.x + dx * rOut, c.y + dy * rOut),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(124.dp)
                    .liquidGlass(shape = CircleShape, selected = true, fillAlpha = 0.22f),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape),
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = title,
            color = Color.White,
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = subtitle,
            color = TgColors.Secondary,
            fontSize = 16.sp,
            textAlign = TextAlign.Center,
        )
    }
}

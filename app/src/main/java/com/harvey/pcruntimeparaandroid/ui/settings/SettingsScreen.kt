package com.harvey.pcruntimeparaandroid.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PrivacyTip
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.harvey.pcruntimeparaandroid.ui.TgSubTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.ads.AdsManager
import com.harvey.pcruntimeparaandroid.data.repo.BandsAspect
import com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle
import com.harvey.pcruntimeparaandroid.data.repo.MAX_CAMERA_SENSITIVITY
import com.harvey.pcruntimeparaandroid.data.repo.MIN_CAMERA_SENSITIVITY
import com.harvey.pcruntimeparaandroid.data.repo.ThemeMode
import com.harvey.pcruntimeparaandroid.ui.AndroidPcLegalLinks
import com.harvey.pcruntimeparaandroid.ui.openExternal
import com.harvey.pcruntimeparaandroid.ui.common.findHostActivity
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: (() -> Unit)? = null,
    viewModel: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory),
) {
    val settings by viewModel.settings.collectAsState()
    val state by viewModel.state.collectAsState()
    var showClearLogsDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = { TgSubTopBar("Ajustes", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Palette, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = "Apariencia",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        Text("Tema", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(ThemeModeLabel(ThemeMode.SYSTEM, "Sistema"), ThemeModeLabel(ThemeMode.LIGHT, "Claro"), ThemeModeLabel(ThemeMode.DARK, "Oscuro")).forEach { item ->
                                FilterChip(
                                    selected = settings.themeMode == item.mode,
                                    onClick = { viewModel.setThemeMode(item.mode) },
                                    label = { Text(item.label) },
                                )
                            }
                        }
                        SwitchRow(
                            title = "Favoritos primero",
                            subtitle = "Ordena la biblioteca mostrando primero los favoritos",
                            checked = settings.favoritesFirst,
                            onCheckedChange = viewModel::setFavoritesFirst,
                        )
                        Text("Estilo de controles en juego", style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ControlsStyle.entries.forEach { style ->
                                FilterChip(
                                    selected = settings.controlsStyle == style,
                                    onClick = { viewModel.setControlsStyle(style) },
                                    label = { Text(style.shortLabel) },
                                )
                            }
                        }
                        Text(
                            text = "El modo define la presentación; las asignaciones y perfiles guardados se conservan.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (settings.controlsStyle.isFramed) {
                            Text(
                                "Modo horizontal con juego centrado y controles táctiles en el marco negro. " +
                                    "Consola, Arcade y Cine ofrecen tres tamaños; cambia de modo sin perder tus perfiles. " +
                                    "Para actualizar la resolución del juego, reinicia la partida.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (settings.controlsStyle == ControlsStyle.BANDS) {
                            Text("Área de juego (estilo Bandas)", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                BandsAspect.entries.forEach { aspect ->
                                    FilterChip(
                                        selected = settings.bandsAspect == aspect,
                                        onClick = { viewModel.setBandsAspect(aspect) },
                                        label = { Text(aspect.label) },
                                    )
                                }
                            }
                            Text(
                                "4:3 deja bandas anchas para los controles (y menos píxeles que renderizar); " +
                                    "16:9 es más cómodo para juegos panorámicos. Se aplica al iniciar la partida.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        SwitchRow(
                            title = "Vibración al pulsar",
                            subtitle = "Vibra al tocar los botones de los controles en pantalla",
                            checked = settings.vibrationEnabled,
                            onCheckedChange = viewModel::setVibration,
                        )
                        Text("Sensibilidad de cámara", style = MaterialTheme.typography.bodyMedium)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Slider(
                                value = settings.cameraSensitivity,
                                onValueChange = viewModel::setCameraSensitivity,
                                valueRange = MIN_CAMERA_SENSITIVITY..MAX_CAMERA_SENSITIVITY,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = String.format("%.2f", settings.cameraSensitivity),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            text = "Afecta al táctil y al joystick derecho (cámara).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = "Caché",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        Text(
                            text = "Las caches regenerables se limpian solas cuando hace falta espacio.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.categories.forEach { category ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(category.label, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = formatBytes(category.sizeBytes) +
                                            (if (category.fileCount > 0) " · ${category.fileCount} archivos" else ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (category.sizeBytes > 0) {
                                    TextButton(onClick = { viewModel.clearCategory(category.key) }) {
                                        Text("Limpiar")
                                    }
                                }
                            }
                        }
                        Button(onClick = viewModel::clearAllCaches, enabled = state.categories.any { it.sizeBytes > 0 }) {
                            Icon(Icons.Filled.Delete, contentDescription = null)
                            Text("Limpiar todas las caches")
                        }
                    }
                }
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = "Rendimiento",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        SwitchRow(
                            title = "Precargar lanzamientos",
                            subtitle = "Copia los ejecutables favoritos al arrancar para lanzarlos al instante",
                            checked = settings.preloadOnStart,
                            onCheckedChange = viewModel::setPreloadOnStart,
                        )
                        SwitchRow(
                            title = "Escaneo automático",
                            subtitle = "Detecta juegos nuevos al abrir la app",
                            checked = settings.autoScanOnStart,
                            onCheckedChange = viewModel::setAutoScan,
                        )
                        SwitchRow(
                            title = "Renderer GLES (experimental)",
                            subtitle = "Sube el frame a una textura GPU en vez de pintarlo por software. " +
                                "Medido en este dispositivo: mismo coste total, por eso está desactivado. " +
                                "Actívalo solo para comparar.",
                            checked = settings.glesRenderer,
                            onCheckedChange = viewModel::setGlesRenderer,
                        )
                    }
                }
            }

            item {
                val context = LocalContext.current
                val activity = remember(context) { context.findHostActivity() }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.PrivacyTip, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = "Privacidad y anuncios",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        Text(
                            text = "AndroidPC incluye Google Mobile Ads y UMP. " +
                                "Consulta su tratamiento de datos en la política de privacidad " +
                                "y revisa tus opciones de anuncios cuando estén disponibles.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            openExternal(context, AndroidPcLegalLinks.PRIVACY)
                        }) { Text("Política de privacidad de AndroidPC") }
                        TextButton(onClick = {
                            openExternal(context, AndroidPcLegalLinks.TERMS)
                        }) { Text("Condiciones de uso de AndroidPC") }
                        TextButton(onClick = {
                            openExternal(context, AndroidPcLegalLinks.DATA_DELETION)
                        }) { Text("Gestión y eliminación de datos") }
                        Text(
                            text = "La telemetría de compatibilidad está suspendida: " +
                                "no se recopilan ni envían informes a servidores de AndroidPC.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { showClearLogsDialog = true }) {
                            Text("Borrar registros de diagnóstico del dispositivo")
                        }
                        state.diagnosticClearResult?.let { result ->
                            Text(
                                text = result,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            onClick = {
                                val act = activity ?: return@Button
                                if (AdsManager.canShowPrivacyOptions(act)) {
                                    AdsManager.showPrivacyOptions(act) { error ->
                                        if (error != null) {
                                            android.widget.Toast.makeText(
                                                context,
                                                "No se pudo abrir privacidad: $error",
                                                android.widget.Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                } else {
                                    android.widget.Toast.makeText(
                                        context,
                                        "No hay opciones de privacidad disponibles ahora",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        ) {
                            Text("Opciones de privacidad de anuncios")
                        }
                    }
                }
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = "Acerca de",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        Text("PC Runtime para Android", style = MaterialTheme.typography.titleSmall)
                        Text("Versión ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "Launcher mediante Wine, Box64, DXVK, VKD3D-Proton y Mesa (Turnip/Zink).",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    if (showClearLogsDialog) {
        AlertDialog(
            onDismissRequest = { showClearLogsDialog = false },
            title = { Text("Borrar registros locales") },
            text = {
                Text(
                    "Se eliminarán únicamente los registros de diagnóstico de Wine/Box64. " +
                        "Tus juegos, partidas, perfiles y la sesión de Steam no se borrarán. " +
                        "Si hay un juego en ejecución, podrá generar nuevos registros.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearLogsDialog = false
                    viewModel.clearDiagnosticLogs()
                }) { Text("Borrar registros") }
            },
            dismissButton = {
                TextButton(onClick = { showClearLogsDialog = false }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private data class ThemeModeLabel(val mode: ThemeMode, val label: String)
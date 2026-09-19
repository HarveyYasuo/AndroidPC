package com.harvey.pcruntimeparaandroid.ui.home

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.runtime.WineStatus
import com.harvey.pcruntimeparaandroid.ui.common.EmptyState
import com.harvey.pcruntimeparaandroid.ui.common.GameIcon

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateToLibrary: () -> Unit,
    onNavigateToCompat: () -> Unit = {},
    onNavigateToPlugins: () -> Unit = {},
    onNavigateToUpdates: () -> Unit = {},
    viewModel: HomeViewModel = viewModel(factory = HomeViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            viewModel.addRootAndScan(uri.toString())
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("AndroidPC") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Cabecera + acciones
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Bienvenido",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Ejecuta tus juegos de Windows con Wine, Box64, DXVK y Mesa.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilledTonalButton(
                            onClick = viewModel::scan,
                            enabled = !state.isScanning,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (state.isScanning) "Escaneando…" else "Escanear juegos")
                        }
                        OutlinedButton(
                            onClick = { folderPicker.launch(null) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Añadir carpeta")
                        }
                    }
                    if (state.isScanning) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    state.lastScanMessage?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            // Estadísticas
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Juegos", state.gameCount.toString(), Modifier.weight(1f))
                StatCard("Favoritos", state.favorites.size.toString(), Modifier.weight(1f))
                StatCard("Perfiles", state.profileCount.toString(), Modifier.weight(1f))
            }

            // Base de compatibilidad
            OutlinedButton(
                onClick = onNavigateToCompat,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Bookmark, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Base de compatibilidad (informes de juegos)")
            }
            // Plugins
            OutlinedButton(
                onClick = onNavigateToPlugins,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Plugins (FPS, Overlay, Traductor, Grabador, Mods, IA)")
            }
            // Actualizaciones
            OutlinedButton(
                onClick = onNavigateToUpdates,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Actualizaciones (motores y plugins)")
            }

            // Estado del kit de ejecución (PRoot + motores)
            RuntimeStatusCard(
                status = state.wineStatus,
                busy = state.runtimeBusy,
                message = state.runtimeMessage,
                log = state.runtimeLog,
                onRefresh = viewModel::refreshRuntime,
                onCreatePrefix = viewModel::createTestPrefix,
            )

            if (state.recent.isNotEmpty()) {
                SectionTitle("Recientes")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(state.recent, key = { it.id }) { game ->
                        GameCardSmall(game = game, onClick = onNavigateToLibrary)
                    }
                }
            }

            if (state.favorites.isNotEmpty()) {
                SectionTitle("Favoritos")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(state.favorites, key = { it.id }) { game ->
                        GameCardSmall(game = game, onClick = onNavigateToLibrary)
                    }
                }
            }

            if (state.gameCount == 0 && !state.isScanning) {
                Box(Modifier.fillMaxWidth().height(320.dp)) {
                    EmptyState(
                        title = "Aún no hay juegos",
                        subtitle = "Añade una carpeta con tus .exe o escanea para detectarlos automáticamente.",
                        actionText = "Añadir carpeta",
                        onAction = { folderPicker.launch(null) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RuntimeStatusCard(
    status: WineStatus?,
    busy: Boolean,
    message: String?,
    log: List<String>,
    onRefresh: () -> Unit,
    onCreatePrefix: () -> Unit,
) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Estado de ejecución",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedButton(onClick = onRefresh, enabled = !busy) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Comprobar")
                }
            }

            status?.let { s ->
                RuntimeLine("PRoot", if (s.prootReady) "✓ listo" else "✗ falta (assets)")
                RuntimeLine("RootFS", if (s.rootfsReady) "✓ listo" else "✗ faltan archivos del sistema")
                RuntimeLine("Box64", s.box64Version ?: "✗ no instalado")
                RuntimeLine("Wine", s.wineVersion ?: "✗ no instalado")
                RuntimeLine("Mesa/Turnip", if (s.mesaReady) "✓ detectado" else "en rootfs")

                s.box64Path?.let { RuntimePath("Box64", it) }
                s.wine64Path?.let { RuntimePath("Wine", it) }
                s.winebootPath?.let { RuntimePath("Wineboot", it) }
                s.rootfsPath?.let { RuntimePath("RootFS", it) }

                if (s.kitDiag.isNotEmpty()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Diagnóstico del kit",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        s.kitDiag.forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                if (s.isLaunchable) {
                    FilledTonalButton(
                        onClick = onCreatePrefix,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (busy) "Creando prefijo…" else "Crear prefijo de prueba (demo)")
                    }
                } else {
                    Text(
                        text = "Instala Wine y Box64 desde la pestaña Motores.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } ?: Text(
                text = "Comprobando…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            message?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (log.isNotEmpty()) {
                Text(
                    text = log.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 8,
                )
            }
        }
    }
}

@Composable
private fun RuntimeLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun RuntimePath(label: String, path: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = path,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 3,
        )
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    ElevatedCard(modifier) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun GameCardSmall(game: GameEntity, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.width(150.dp)) {
        Column {
            GameIcon(
                iconPath = game.iconPath,
                name = game.displayName,
                modifier = Modifier.fillMaxWidth().height(96.dp),
            )
            Column(Modifier.padding(10.dp)) {
                Text(
                    text = game.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                )
                Text(
                    text = if (game.is64Bit) "64 bits" else "32 bits",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
package com.harvey.pcruntimeparaandroid.ui.files

import androidx.activity.compose.rememberLauncherForActivityResult
import com.harvey.pcruntimeparaandroid.ui.TgSubTopBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    onBack: (() -> Unit)? = null,
    viewModel: FileManagerViewModel = viewModel(factory = FileManagerViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    var pendingDeleteGame by remember { mutableStateOf<GameEntity?>(null) }
    var pendingExport by remember { mutableStateOf<String?>(null) }
    var deleteFiles by remember { mutableStateOf(false) }

    val installPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.install(it, null) }
    }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { viewModel.import(it) }
    }
    val movePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { viewModel.moveToInternal(it) }
    }
    val accessPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            viewModel.addAccess(it)
        }
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { target ->
            pendingExport?.let { name ->
                viewModel.exportFolder(name, target)
            }
            pendingExport = null
        }
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TgSubTopBar("Archivos", onBack = onBack, actions = {
                IconButton(onClick = { viewModel.refresh() }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Actualizar")
                }
            })
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            state.status?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Ocupado interno", formatBytes(state.usedBytes), Modifier.weight(1f))
                StatCard("Espacio libre", formatBytes(state.freeBytes), Modifier.weight(1f))
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Acciones", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { installPicker.launch(arrayOf("application/octet-stream", "application/zip", "*/*")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Instalar .exe/.zip")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { importPicker.launch(null) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Importar carpeta")
                        }
                        OutlinedButton(onClick = { movePicker.launch(null) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.FileCopy, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Mover a interno")
                        }
                    }
                    OutlinedButton(onClick = { accessPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.CloudUpload, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Añadir acceso a carpeta externa")
                    }
                }
            }

            if (state.roots.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Accesos guardados", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        state.roots.forEach { root ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(root, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                IconButton(onClick = { viewModel.removeAccess(root) }) {
                                    Icon(Icons.Filled.Delete, contentDescription = "Quitar acceso")
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            Text("Almacenamiento interno", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (state.entries.isEmpty()) {
                Text("No hay juegos internos. Usa \"Instalar\" o \"Importar\".", style = MaterialTheme.typography.bodyMedium)
            } else {
                state.entries.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entry.name, fontWeight = FontWeight.Medium)
                            Text(
                                if (entry.isDir) "Carpeta · ${formatBytes(entry.sizeBytes)}" else formatBytes(entry.sizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        IconButton(onClick = {
                            pendingExport = entry.name
                            exportPicker.launch(null)
                        }) {
                            Icon(Icons.Filled.CloudUpload, contentDescription = "Exportar ZIP")
                        }
                        IconButton(onClick = { viewModel.deleteFolder(entry.name) }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Eliminar carpeta")
                        }
                    }
                }
            }

            HorizontalDivider()

            Text("Biblioteca", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (state.games.isEmpty()) {
                Text("La biblioteca está vacía.", style = MaterialTheme.typography.bodyMedium)
            } else {
                state.games.forEach { game ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(game.name, fontWeight = FontWeight.Medium)
                            Text(
                                formatBytes(game.sizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            if (game.isContentUri) "Externo" else "Interno",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        if (!game.isContentUri) {
                            IconButton(onClick = {
                                pendingExport = game.folderPath
                                exportPicker.launch(null)
                            }) {
                                Icon(Icons.Filled.CloudUpload, contentDescription = "Exportar ZIP")
                            }
                        }
                        IconButton(onClick = { pendingDeleteGame = game }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Desinstalar")
                        }
                    }
                }
            }
        }
    }

    pendingDeleteGame?.let { game ->        AlertDialog(
            onDismissRequest = { pendingDeleteGame = null },
            title = { Text("Desinstalar ${game.name}") },
            text = {
                Column {
                    Text("Se eliminará el juego de la biblioteca.")
                    if (!game.isContentUri) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(
                                checked = deleteFiles,
                                onCheckedChange = { deleteFiles = it },
                            )
                            Text("Eliminar archivos (solo interno)")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.uninstall(game, deleteFiles)
                    pendingDeleteGame = null
                    deleteFiles = false
                }) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteGame = null }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun StatCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}
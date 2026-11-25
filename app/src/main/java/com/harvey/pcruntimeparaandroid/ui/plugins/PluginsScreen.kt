package com.harvey.pcruntimeparaandroid.ui.plugins

import android.content.Context
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import com.harvey.pcruntimeparaandroid.data.plugins.PluginCatalog
import com.harvey.pcruntimeparaandroid.data.plugins.PluginCategory
import com.harvey.pcruntimeparaandroid.data.plugins.PluginFieldType
import com.harvey.pcruntimeparaandroid.data.plugins.PluginRuntime
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginsScreen(
    onBack: (() -> Unit)? = null,
    viewModel: PluginsViewModel = viewModel(factory = PluginsViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    var expandedId by remember { mutableStateOf<String?>(null) }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = { TgSubTopBar("Plugins", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "Capacidades ampliables del launcher: FPS, Overlay, Traductor, Grabador, Mods e IA.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.statusMessage?.let { message ->
                item {
                    Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            items(state.plugins, key = { it.manifest.id }) { plugin ->
                PluginRow(
                    runtime = plugin,
                    expanded = expandedId == plugin.manifest.id,
                    onToggleExpand = { expandedId = if (expandedId == plugin.manifest.id) null else plugin.manifest.id },
                    onToggle = { enabled -> viewModel.toggle(plugin, enabled) },
                ) {
                    when (plugin.category) {
                        PluginCategory.FPS -> FpsPanel(plugin, viewModel)
                        PluginCategory.TRANSLATOR -> TranslatorPanel(plugin, state, viewModel)
                        PluginCategory.RECORDER -> RecorderPanel(state, viewModel)
                        PluginCategory.MODS -> ModsPanel(state, viewModel)
                        PluginCategory.AI -> AiPanel(plugin, state, viewModel)
                    }
                }
            }
            item { Spacer(Modifier.size(24.dp)) }
        }
    }
}

@Composable
private fun PluginRow(
    runtime: PluginRuntime,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onToggle: (Boolean) -> Unit,
    panel: @Composable () -> Unit,
) {    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(runtime.name, style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    Text(
                        text = "${runtime.category.label} · versión ${runtime.manifest.version}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(runtime.manifest.summary, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = runtime.enabled, onCheckedChange = onToggle)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onToggleExpand) {
                    Text(if (expanded) "Ocultar" else if (runtime.manifest.fields.isNotEmpty()) "Configurar" else "Acciones")
                }
            }
            if (expanded) {
                HorizontalDivider()
                panel()
            }
        }
    }
}

// ---------------------------------------------------------------------------
//  Paneles
// ---------------------------------------------------------------------------

@Composable
private fun FpsPanel(plugin: PluginRuntime, viewModel: PluginsViewModel) {
    val limit = plugin.manifest.fields.firstOrNull { it.id == "fpsLimit" }
    var value by remember(plugin.manifest.id) {
        mutableStateOf(plugin.value(limit!!))
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (plugin.enabled) {
            Text("HUD DXVK de FPS activo en los lanzamientos.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        limit?.let { field ->
            OutlinedTextField(
                value = value,
                onValueChange = { value = it.filter { c -> c.isDigit() } },
                label = { Text(field.label) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Button(onClick = { viewModel.saveConfig(plugin, mapOf("fpsLimit" to value)) }) {
            Text("Guardar")
        }
    }
}

@Composable
private fun TranslatorPanel(plugin: PluginRuntime, state: PluginsUiState, viewModel: PluginsViewModel) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var alias by remember { mutableStateOf("") }
    val games = state.games
    val selected = games.firstOrNull { it.id == selectedId }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var menuOpen by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { menuOpen = true }, modifier = Modifier.fillMaxWidth()) {
            Text(selected?.displayName ?: "Selecciona un juego…")
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.padding(start = 8.dp))
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                games.sortedBy { it.displayName }.forEach { game ->
                    DropdownMenuItem(
                        text = { Text(game.displayName) },
                        onClick = {
                            selectedId = game.id
                            alias = game.alias.orEmpty()
                            menuOpen = false
                        },
                    )
                }
            }
        }
        if (selected != null) {
            Text(
                text = "Nombre original: ${selected.name}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = alias,
                onValueChange = { alias = it },
                label = { Text("Título traducido (alias)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { viewModel.setGameAlias(selected.id, alias) }, modifier = Modifier.weight(1f)) {
                    Text("Guardar")
                }
                OutlinedButton(onClick = {
                    alias = ""
                    viewModel.setGameAlias(selected.id, null)
                }) {
                    Text("Borrar")
                }
            }
        } else {
            Text("Selecciona primero un juego de la biblioteca.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RecorderPanel(state: PluginsUiState, viewModel: PluginsViewModel) {    val context = LocalContext.current
    val projectionManager = remember(context) { context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            projectionManager.getMediaProjection(result.resultCode, result.data!!)?.let { projection ->
                val metrics = context.resources.displayMetrics
                viewModel.recorderController.start(
                    projection = projection,
                    width = metrics.widthPixels,
                    height = metrics.heightPixels,
                    density = metrics.densityDpi,
                    maxMinutes = 5,
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.activeRecording) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("● Grabando…", color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { viewModel.recorderController.stop() }) { Text("Detener") }
            }
        } else {
            OutlinedButton(
                onClick = { launcher.launch(projectionManager.createScreenCaptureIntent()) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Videocam, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Comenzar grabación (MP4)")
            }
        }
        state.recordingFile?.let { file ->
            Text(
                text = "Última grabación: $file",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModsPanel(state: PluginsUiState, viewModel: PluginsViewModel) {
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { viewModel.importMod(it) }
    }
    var menuForMod by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { importPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("Importar mod desde carpeta")
        }
        if (state.mods.isEmpty()) {
            Text("Aún no hay mods importados.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text("Mods: ${state.mods.size}", style = MaterialTheme.typography.labelMedium)
            state.mods.forEach { mod ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(mod.name, style = MaterialTheme.typography.bodyMedium)
                        Text(formatBytes(mod.sizeBytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        TextButton(onClick = { menuForMod = mod.name }) {
                            Text("Aplicar…")
                        }
                        DropdownMenu(expanded = menuForMod == mod.name, onDismissRequest = { menuForMod = null }) {
                            if (state.gameFolders.isEmpty()) {
                                DropdownMenuItem(text = { Text("Sin juegos internos") }, onClick = { menuForMod = null })
                            } else {
                                state.gameFolders.forEach { folder ->
                                    DropdownMenuItem(text = { Text(folder) }, onClick = {
                                        viewModel.applyMod(mod.name, folder)
                                        menuForMod = null
                                    })
                                }
                            }
                        }
                    }
                    IconButton(onClick = { viewModel.deleteMod(mod.name) }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Quitar mod")
                    }
                }
            }
            if (state.gameFolders.isNotEmpty()) {
                TextButton(onClick = { viewModel.restoreMods(state.gameFolders.first()) }) {
                    Icon(Icons.Filled.Restore, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Restaurar original del primer juego")
                }
            }
        }
    }
}

@Composable
private fun AiPanel(plugin: PluginRuntime, state: PluginsUiState, viewModel: PluginsViewModel) {
    val endpointField = plugin.manifest.fields.firstOrNull { it.id == "endpoint" } ?: return
    val keyField = plugin.manifest.fields.firstOrNull { it.id == "apiKey" } ?: return
    val modelField = plugin.manifest.fields.firstOrNull { it.id == "model" } ?: return
    var endpoint by remember { mutableStateOf(plugin.value(endpointField)) }
    var key by remember { mutableStateOf(plugin.value(keyField)) }
    var model by remember { mutableStateOf(plugin.value(modelField)) }
    var gameName by remember { mutableStateOf(state.games.firstOrNull()?.displayName ?: "") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text(endpointField.label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text(keyField.label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text(modelField.label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            value = gameName,
            onValueChange = { gameName = it },
            label = { Text("Juego") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                viewModel.saveConfig(plugin, mapOf("endpoint" to endpoint, "apiKey" to key, "model" to model))
                viewModel.aiSuggest(endpoint, key, model, gameName)
            }, modifier = Modifier.weight(1f), enabled = !state.aiBusy) {
                if (state.aiBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text("Sugerir configuración")
                }
            }
        }
        state.aiResult?.let { result ->
            HorizontalDivider()
            Text("Sugerencia IA:", style = MaterialTheme.typography.labelMedium)
            Text(result, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { viewModel.saveAiReport(gameName, result) }) {
                Text("Guardar como informe de compatibilidad")
            }
        }
    }
}
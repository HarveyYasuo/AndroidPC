package com.harvey.pcruntimeparaandroid.ui.updates

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.WineBar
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
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.harvey.pcruntimeparaandroid.ui.TgSubTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.update.EngineUpdate
import com.harvey.pcruntimeparaandroid.data.update.PluginUpdate
import com.harvey.pcruntimeparaandroid.data.update.UpdateStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatesScreen(
    onBack: (() -> Unit)? = null,
    viewModel: UpdatesViewModel = viewModel(factory = UpdatesViewModel.Factory),
) {
    val report by viewModel.report.collectAsState()
    val checking by viewModel.checking.collectAsState()
    val engineBusy by viewModel.engineBusy.collectAsState()
    val pluginsBusy by viewModel.pluginsBusy.collectAsState()
    val busyAll by viewModel.busyAll.collectAsState()
    val message by viewModel.message.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    message?.let { text ->
        LaunchedEffect(text) {
            snackbar.showSnackbar(text, actionLabel = "OK", duration = SnackbarDuration.Short)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TgSubTopBar("Actualizaciones", onBack = onBack, actions = {
                IconButton(onClick = viewModel::refresh, enabled = !checking) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Comprobar actualizaciones")
                }
            })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Actualizador", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Comprueba el manifiesto remoto y actualiza Wine, Box64, DXVK, VKD3D-Proton, Mesa y los plugins, sin reinstalar la aplicación.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (checking) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        } else {
                            val re = report
                            val pending = re?.pendingCount ?: 0
                            val sourceLabel = when {
                                re == null -> "No comprobado"
                                re.usingRemote -> "Catálogo remoto"
                                else -> "Catálogo local"
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "$sourceLabel · $pending actualización(es)" +
                                        if (re != null) " · ${fmtTime(re.checkedAt)}" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = viewModel::updateAll,
                                    enabled = (re?.pendingCount ?: 0) > 0 && !busyAll && !pluginsBusy,
                                ) {
                                    Text("Actualizar todo")
                                }
                            }
                            if (busyAll || engineBusy != null || pluginsBusy) {
                                val busyUi = engineBusy
                                if (busyUi != null) {
                                    Text(
                                        text = "${busyUi.kind.displayName} · ${busyUi.stage}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (busyUi.fraction != null) {
                                        LinearProgressIndicator(progress = { busyUi.fraction }, modifier = Modifier.fillMaxWidth())
                                    } else {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                }
            }

            val re = report
            if (re == null) {
                item {
                    Text(
                        "Comprueba las actualizaciones con el botón superior.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                item {
                    Text("Motores", style = MaterialTheme.typography.titleMedium)
                }
                items(re.engines, key = { it.kind.id }) { engine ->
                    EngineUpdateRow(
                        engine = engine,
                        busy = engineBusy?.kind == engine.kind,
                        onUpdate = { viewModel.updateEngine(engine.kind) },
                    )
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Plugins", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = viewModel::updatePlugins, enabled = !pluginsBusy && !busyAll) {
                            Text(if (pluginsBusy) "Actualizando…" else "Actualizar plugins")
                        }
                    }
                }
                items(re.plugins, key = { it.manifest.id }) { plugin ->
                    PluginUpdateRow(plugin = plugin)
                }
            }
        }
    }
}

@Composable
private fun EngineUpdateRow(engine: EngineUpdate, busy: Boolean, onUpdate: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = engineIcon(engine.kind),
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(engine.kind.displayName, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = engine.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusBadge(status = engine.status)
            }
            if (engine.hasUpdate) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (engine.currentVersion != null) {
                            "v${engine.currentVersion}  →  v${engine.targetVersion}"
                        } else {
                            "Instalar v${engine.targetVersion}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Button(onClick = onUpdate, enabled = !busy) {
                        Text(if (busy) "Actualizando…" else "Actualizar")
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginUpdateRow(plugin: PluginUpdate) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Extension,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(plugin.manifest.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "${plugin.manifest.category.label} · ${plugin.manifest.summary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Versión: ${plugin.currentVersion}" +
                        if (plugin.hasUpdate) " → ${plugin.targetVersion}" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            StatusBadge(status = plugin.status)
        }
    }
}

@Composable
private fun StatusBadge(status: UpdateStatus) {
    val (container, content, label) = when (status) {
        UpdateStatus.OK -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            "Al día",
        )
        UpdateStatus.PENDING -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Actualizable",
        )
    }
    Surface(color = container, shape = MaterialTheme.shapes.small) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private fun engineIcon(kind: EngineKind): ImageVector = when (kind) {
    EngineKind.WINE -> Icons.Filled.WineBar
    EngineKind.BOX64 -> Icons.Filled.Memory
    EngineKind.DXVK -> Icons.Filled.Layers
    EngineKind.VKD3D -> Icons.Filled.Bolt
    EngineKind.MESA -> Icons.Filled.ViewInAr
    EngineKind.TURNIP -> Icons.Filled.Palette
}

private fun fmtTime(ts: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))
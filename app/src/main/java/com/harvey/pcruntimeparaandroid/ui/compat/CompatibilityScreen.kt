package com.harvey.pcruntimeparaandroid.ui.compat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityReportEntity
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityStatus
import com.harvey.pcruntimeparaandroid.data.db.compatibilityStatusOf
import com.harvey.pcruntimeparaandroid.ui.common.EmptyState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompatibilityScreen(
    onBack: (() -> Unit)? = null,
    viewModel: CompatibilityViewModel = viewModel(factory = CompatibilityViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = { TgSubTopBar("Compatibilidad", onBack = onBack) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = viewModel::openNewEditor,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Nuevo informe") },
            )
        },
    ) { innerPadding ->
        if (state.reports.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                EmptyState(
                    title = "Base de compatibilidad vacía",
                    subtitle = "Registra cómo funciona cada juego: versión, FPS, problemas y la solución que aplicaste.",
                    actionText = "Crear primer informe",
                    onAction = viewModel::openNewEditor,
                )
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "${state.reportCount} ${if (state.reportCount == 1) "informe" else "informes"}" +
                        " · " + breakdown(state.reports),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(state.reports, key = { it.id }) { report ->
                ReportCard(
                    report = report,
                    onEdit = { viewModel.openEditor(report) },
                    onDelete = { viewModel.delete(report) },
                )
            }
        }
    }

    if (state.showEditor) {
        ReportEditor(
            report = state.editing,
            libraryNames = state.libraryNames,
            onDismiss = viewModel::closeEditor,
            onSave = viewModel::save,
        )
    }
}

private fun breakdown(reports: List<CompatibilityReportEntity>): String {
    if (reports.isEmpty()) return ""
    val works = reports.count { compatibilityStatusOf(it.status) == CompatibilityStatus.WORKS }
    val broken = reports.count { compatibilityStatusOf(it.status) == CompatibilityStatus.BROKEN }
    return buildString {
        append("$works funcionan")
        if (broken > 0) append(", $broken con problemas")
    }
}

@Composable
private fun ReportCard(
    report: CompatibilityReportEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val status = compatibilityStatusOf(report.status)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(report.gameName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (!report.version.isNullOrBlank()) {
                        Text("Versión: ${report.version}", style = MaterialTheme.typography.bodySmall)
                    }
                }
                AssistChip(onClick = {}, label = { Text(status.label) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (report.fps != null) "${report.fps} FPS" else "FPS —",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.width(16.dp))
                Text("Última actualización", style = MaterialTheme.typography.labelSmall)
                IconButton(onClick = onEdit, modifier = Modifier.padding(start = 4.dp)) {
                    Icon(Icons.Filled.Edit, contentDescription = "Editar")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = "Eliminar")
                }
            }
            if (!report.problems.isNullOrBlank()) {
                Text(
                    text = "Problemas: ${report.problems}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!report.solution.isNullOrBlank()) {
                Text(
                    text = "Solución: ${report.solution}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ReportEditor(
    report: CompatibilityReportEntity?,
    libraryNames: List<String>,
    onDismiss: () -> Unit,
    onSave: (String?, String?, CompatibilityStatus, String?, String?, String?) -> Boolean,
) {
    var gameName by remember(report?.id) { mutableStateOf(report?.gameName ?: "") }
    var version by remember(report?.id) { mutableStateOf(report?.version ?: "") }
    var status by remember(report?.id) { mutableStateOf(compatibilityStatusOf(report?.status)) }
    var fps by remember(report?.id) { mutableStateOf(report?.fps?.toString() ?: "") }
    var problems by remember(report?.id) { mutableStateOf(report?.problems ?: "") }
    var solution by remember(report?.id) { mutableStateOf(report?.solution ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (report == null) "Nuevo informe" else "Editar informe") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = gameName,
                    onValueChange = { gameName = it },
                    label = { Text("Juego") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (gameName.isBlank() && libraryNames.isNotEmpty()) {
                    Text(
                        text = "Sugerencias: " + libraryNames.take(4).joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = version,
                    onValueChange = { version = it },
                    label = { Text("Versión") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Estado", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompatibilityStatus.entries.forEach { option ->
                        FilterChip(
                            selected = status == option,
                            onClick = { status = option },
                            label = { Text(option.label) },
                        )
                    }
                }
                OutlinedTextField(
                    value = fps,
                    onValueChange = { fps = it.filter { c -> c.isDigit() } },
                    label = { Text("FPS (opcional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = problems,
                    onValueChange = { problems = it },
                    label = { Text("Problemas") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = solution,
                    onValueChange = { solution = it },
                    label = { Text("Solución") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val valid = onSave(gameName, version, status, fps, problems, solution)
                if (valid) onDismiss()
            }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}
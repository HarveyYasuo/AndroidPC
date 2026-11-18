package com.harvey.pcruntimeparaandroid.ui.steam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteGamePreview
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteQuickInstall
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteQuickSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Guided flow, not a separate application or Steam entitlement bypass.
 * A user confirms the suggested depots before any data transfer begins.
 */
@Composable
internal fun SteamLiteQuickInstallSection(
    game: SteamLiteGamePreview?,
    language: String,
    onLanguageChange: (String) -> Unit,
    connected: Boolean,
    otherNativeJobRunning: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onRegisterSteamGame: suspend (Long, String) -> String,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(game?.appId) { mutableStateOf(false) }
    var status by remember(game?.appId) { mutableStateOf<String?>(null) }
    var error by remember(game?.appId) { mutableStateOf<String?>(null) }
    var proposal by remember(game?.appId) { mutableStateOf<SteamLiteQuickSelection?>(null) }
    var job by remember(game?.appId) { mutableStateOf<Job?>(null) }
    val currentJob by rememberUpdatedState(job)

    DisposableEffect(game?.appId) {
        onDispose {
            val wasRunning = currentJob?.isActive == true
            currentJob?.cancel()
            if (wasRunning) SteamLiteQuickInstall.stop()
            onBusyChange(false)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        ) {
            Text(
                "Descarga automática",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "Consulta los componentes de Windows, comprueba la licencia " +
                    "y prepara la descarga. Podrás revisar la selección antes de transferir.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy && !otherNativeJobRunning,
                    onClick = { proposal = null; onLanguageChange("es") },
                ) { Text(if (language == "es") "Español ✓" else "Español") }
                OutlinedButton(
                    enabled = !busy && !otherNativeJobRunning,
                    onClick = { proposal = null; onLanguageChange("en") },
                ) { Text(if (language == "en") "Inglés ✓" else "Inglés") }
            }
            Button(
                enabled = game != null && connected && !busy && !otherNativeJobRunning,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val selected = game ?: return@Button
                    busy = true
                    proposal = null
                    error = null
                    status = "Preparando…"
                    onBusyChange(true)
                    job = scope.launch {
                        try {
                            proposal = SteamLiteQuickInstall.prepare(
                                context, selected.appId, language,
                            ) { status = it }
                            status = "Selección preparada; confirma los componentes."
                        } catch (cancelled: CancellationException) {
                            status = "Preparación cancelada."
                            throw cancelled
                        } catch (cause: Exception) {
                            error = cause.message ?: "No se pudo preparar la descarga."
                            status = null
                        } finally {
                            busy = false
                            onBusyChange(false)
                        }
                    }
                },
            ) { Text("Descargar automáticamente") }

            proposal?.let { selected ->
                Text(
                    "Componentes detectados para Windows x64 (${selected.depots.size}). " +
                        "Comprueba que correspondan al juego seleccionado:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                selected.depots.forEach { depot ->
                    val approx = depot.installedSizeBytes?.let {
                        " · ~${it / (1024L * 1024L)} MiB"
                    } ?: " · tamaño desconocido"
                    Text(
                        "• ${depot.name?.takeIf { it.isNotBlank() } ?: "Depot ${depot.depotId}"} " +
                            "(${depot.depotId})$approx",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    "La propuesta se basa en metadatos y puede omitir componentes necesarios. " +
                        "Los tamaños son orientativos; se requiere conexión, espacio libre y " +
                        "autorización de Steam. No garantiza compatibilidad con Wine.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    enabled = !busy && !otherNativeJobRunning,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val selectedGame = game ?: return@Button
                        if (selectedGame.appId != selected.appId) return@Button
                        busy = true
                        error = null
                        status = "Iniciando descarga verificada…"
                        onBusyChange(true)
                        job = scope.launch {
                            try {
                                val result = SteamLiteQuickInstall.execute(
                                    context, selected,
                                ) { status = it }
                                if (result.executableCount > 0) {
                                    status = "Registrando juego en la biblioteca…"
                                    status = onRegisterSteamGame(
                                        selectedGame.appId, selectedGame.name,
                                    )
                                } else {
                                    status = "Archivos verificados e instalados, pero " +
                                        "no se encontró un ejecutable Windows compatible. " +
                                        "Revisa los componentes manualmente."
                                }
                                proposal = null
                            } catch (cancelled: CancellationException) {
                                status = "Descarga detenida. Los archivos verificados se conservan."
                                throw cancelled
                            } catch (cause: Exception) {
                                error = cause.message ?: "La instalación automática no terminó."
                                status = "Puedes reintentar o revisar los componentes manualmente."
                            } finally {
                                busy = false
                                onBusyChange(false)
                            }
                        }
                    },
                ) { Text("Confirmar descarga e instalación") }
            }

            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            status?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (busy) {
                OutlinedButton(
                    onClick = {
                        job?.cancel()
                        SteamLiteQuickInstall.stop()
                        status = "Operación detenida; se conservan los archivos verificados."
                        onBusyChange(false)
                        busy = false
                    },
                ) { Text("Detener operación automática") }
            }
            if (game == null) {
                Text("Elige un juego para comenzar.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

package com.harvey.pcruntimeparaandroid.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.ui.common.RuntimeMissingBanner
import com.harvey.pcruntimeparaandroid.ui.TgEmptyState
import com.harvey.pcruntimeparaandroid.ui.display.GameSessionScreen
import com.harvey.pcruntimeparaandroid.ui.files.FileManagerViewModel
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onSessionActive: (Boolean) -> Unit = {},
    /** ¿Está instalado el runtime (rootfs + Wine + drivers)? */
    runtimeReady: Boolean = true,
    /** Descarga automática del runtime (mismo botón que el icono superior). */
    onConfigureRuntime: () -> Unit = {},
    viewModel: LibraryViewModel = viewModel(factory = LibraryViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val copyLogScope = rememberCoroutineScope()
    var selectedGame by remember { mutableStateOf<GameEntity?>(null) }
    var pendingDelete by remember { mutableStateOf<GameEntity?>(null) }
    var pendingPanvk by remember { mutableStateOf<GameEntity?>(null) }

    // Con una partida en marcha (aunque esté minimizada), "atrás" no cierra la
    // app: vuelve a la sesión en lugar de matar el juego.
    androidx.activity.compose.BackHandler(
        enabled = state.runBusy && state.softwareFallbackPrompt == null,
    ) {
        viewModel.restoreSession()
    }

    Scaffold(
        containerColor = Color.Transparent,
        floatingActionButton = {
            if (state.runBusy && state.sessionHidden) {
                androidx.compose.material3.ExtendedFloatingActionButton(
                    onClick = viewModel::restoreSession,
                    containerColor = TgColors.Accent,
                    contentColor = Color(0xFF041320),
                    icon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                    text = { Text("Ver juego") },
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Aviso grande: sin runtime no hay nada que jugar. El botón hace lo
            // mismo que el icono de arquitectura de la barra superior.
            if (!runtimeReady) {
                RuntimeMissingBanner(onDownload = onConfigureRuntime)
            }
            if (state.games.isEmpty() && !state.isScanning) {
                TgEmptyState(
                    title = "No hay juegos todavía",
                    subtitle = "Usa la pestaña Juegos para importar una carpeta con tus .exe.",
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                if (state.isScanning) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                }

                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(state.filtered, key = { it.id }) { game ->
                        TgGameRow(
                            game = game,
                            activeProfileName = state.activeProfiles[game.id],
                            onOpen = { selectedGame = game },
                            onToggleFavorite = { viewModel.toggleFavorite(game.id) },
                            onDelete = { pendingDelete = game },
                            onLaunch = {
                                // Sin runtime, el juego fallaría: se guía al
                                // usuario a la descarga en vez de dar un error.
                                if (runtimeReady) viewModel.launchGame(game)
                                else onConfigureRuntime()
                            },
                            onViewLog = { viewModel.openLog(game) },
                            onControls = { viewModel.openControls(game) },
                            onLaunchPanvk = if (runtimeReady && !state.runBusy && game.is64Bit &&
                                (game.displayName.equals("DOOM 64", ignoreCase = true) ||
                                    (game.location == "Steam Lite" &&
                                        game.id == "steam-lite-${RuntimeResolver.PANVK_AVAKIN_APP_ID}")) &&
                                BuildConfig.BUILD_TYPE == "qa"
                            ) ({ pendingPanvk = game }) else null,
                        )
                    }
                }
            }
        }
    }

    selectedGame?.let { game ->
        ProfileDialog(
            game = game,
            onDismiss = { selectedGame = null },
            viewModel = viewModel,
        )
    }

    pendingPanvk?.let { game ->
        AlertDialog(
            onDismissRequest = { pendingPanvk = null },
            title = { Text("Probar ${game.displayName} con PanVK") },
            text = {
                Text("La prueba usa un prefijo QA independiente. El controlador experimental " +
                    "puede bloquear o reiniciar el dispositivo. Guarda tu trabajo antes de seguir.")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingPanvk = null
                    viewModel.launchGame(game, testPanvk = true)
                }) { Text("Acepto: iniciar ${game.displayName}") }
            },
            dismissButton = { TextButton(onClick = { pendingPanvk = null }) { Text("Cancelar") } },
        )
    }

    state.softwareFallbackPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { viewModel.answerSoftwareFallback(false) },
            title = { Text("GPU no verificada") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "No se pudo confirmar que Wine pueda usar el renderizado por hardware " +
                            "en este dispositivo. ¿Quieres intentar iniciar ${prompt.gameName} " +
                            "con renderizado por CPU? Puede funcionar muy lento o no ser compatible " +
                            "con este juego.",
                    )
                    Text(
                        prompt.hardwareReason.take(320),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.answerSoftwareFallback(true) }) {
                    Text("Iniciar con CPU")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.answerSoftwareFallback(false) }) {
                    Text("Cancelar")
                }
            },
        )
    }

    pendingDelete?.let { game ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Eliminar de la biblioteca") },
            text = { Text("¿Quitar \"${game.name}\" de la biblioteca? Los archivos del juego no se borran del dispositivo.") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    viewModel.deleteGame(game.id)
                    pendingDelete = null
                }) { Text("Eliminar") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDelete = null }) { Text("Cancelar") }
            },
        )
    }

    val runningSession = when {
        !state.runBusy -> null
        state.runTarget != null -> state.runTarget!!.name
        else -> state.runLabel
    }
    // Avisa a la app para que oculte las barras superior/inferior durante el juego.
    androidx.compose.runtime.LaunchedEffect(runningSession != null && !state.sessionHidden) {
        onSessionActive(runningSession != null && !state.sessionHidden)
    }
    if (runningSession != null) {
        GameSessionScreen(
            gameName = runningSession,
            config = state.displayConfig,
            framebuffer = state.framebufferPath?.let { java.io.File(it) },
            log = state.runLog,
            message = state.runMessage,
            controlLayout = state.controlLayout,
            glesRenderer = state.glesRenderer,
            controlsStyle = state.controlsStyle,
            haptics = state.vibration,
            bandsAspect = state.bandsAspect,
            onChangeControlsStyle = viewModel::setControlsStyle,
            onChangeBandsAspect = viewModel::setBandsAspect,
            onChangeHaptics = viewModel::setVibration,
            cameraSensitivity = state.cameraSensitivity,
            onMinimize = viewModel::minimizeSession,
            onClose = viewModel::closeRun,
            // Minimizada sigue compuesta (sin UI) para no cerrar la conexión X.
            hidden = state.sessionHidden,
        )
    } else if (!state.runBusy) {
        state.runTarget?.let { game ->
        RunDialog(
            game = game,
            busy = state.runBusy,
            log = state.runLog,
            message = state.runMessage,
            onClose = viewModel::closeRun,
            onCopyLog = {
                copyLogScope.launch {
                    try {
                        val lines = viewModel.runErrorLog()
                        if (lines.isEmpty()) {
                            android.widget.Toast.makeText(
                                context,
                                "No hay registros relevantes aún",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            return@launch
                        }
                        val text = withContext(Dispatchers.Default) { lines.joinToString("\n") }
                        val clip = android.content.ClipData.newPlainText("run_log", text)
                        (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(clip)
                        android.widget.Toast.makeText(
                            context,
                            "Log copiado (${lines.size} líneas)",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.widget.Toast.makeText(
                            context,
                            "Error al copiar: ${error.message}",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        )
        }
    }

    state.controlsGame?.let { game ->
        com.harvey.pcruntimeparaandroid.ui.controls.ControlEditorScreen(
            game = game,
            viewModel = viewModel,
            onClose = viewModel::closeControls,
        )
    }
}

@Composable
private fun RunDialog(
    game: com.harvey.pcruntimeparaandroid.data.db.GameEntity,
    busy: Boolean,
    log: List<String>,
    message: String?,
    onClose: () -> Unit,
    onCopyLog: () -> Unit = {},
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (busy) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (busy) "Iniciando…" else game.name)
                }
                androidx.compose.material3.IconButton(onClick = onCopyLog) {
                    Icon(Icons.Filled.FileCopy, contentDescription = "Copiar log")
                }
            }
        },
        text = {
            Column {
                message?.let {
                    Text(
                        text = it,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                if (log.isEmpty()) {
                    Text(
                        text = if (busy) "Preparando el entorno Wine/Box64…" else "No hay registros todavía.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        Text(
                            text = log.joinToString("\n"),
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                        )
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = onClose,
                enabled = !busy || log.isNotEmpty(),
            ) { Text("Cerrar") }
        },
    )
}

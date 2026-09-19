package com.harvey.pcruntimeparaandroid.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.AppContainer
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.repo.LauncherSettings
import com.harvey.pcruntimeparaandroid.data.repo.ThemeMode
import kotlinx.coroutines.delay
import com.harvey.pcruntimeparaandroid.ui.compat.CompatibilityScreen
import com.harvey.pcruntimeparaandroid.ui.controls.ControlEditorScreen
import com.harvey.pcruntimeparaandroid.ui.engines.EnginesScreen
import com.harvey.pcruntimeparaandroid.ui.files.FileManagerViewModel
import com.harvey.pcruntimeparaandroid.ui.library.LibraryScreen
import com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel
import com.harvey.pcruntimeparaandroid.ui.plugins.PluginsScreen
import com.harvey.pcruntimeparaandroid.ui.settings.SettingsScreen
import com.harvey.pcruntimeparaandroid.ui.theme.PCRuntimeParaAndroidTheme
import com.harvey.pcruntimeparaandroid.ui.updates.UpdatesScreen

/** Pestañas principales de la interfaz de consola (siempre en horizontal). */
private enum class ConsoleTab(val label: String, val icon: ImageVector) {
    JUEGOS("Juegos", Icons.Filled.SportsEsports),
    BIBLIOTECA("Biblioteca", Icons.AutoMirrored.Filled.List),
    CONTROLES("Controles", Icons.Filled.Tune),
}

@Composable
fun AppRoot(container: AppContainer) {
    val settings by container.settingsRepository.settings.collectAsState(
        initial = LauncherSettings(emptySet(), ThemeMode.SYSTEM, dynamicColor = true, favoritesFirst = false, autoScanOnStart = true, preloadOnStart = true, telemetryEnabled = false),
    )
    val darkTheme = when (settings.themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    PCRuntimeParaAndroidTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
        LauncherApp(container)
    }
}

@Composable
fun LauncherApp(container: AppContainer) {
    var tab by remember { mutableStateOf(ConsoleTab.JUEGOS) }
    var settingsOpen by remember { mutableStateOf(false) }
    // Gestor de archivos (importar/mover/exportar/eliminar carpetas internas).
    var filesOpen by remember { mutableStateOf(false) }
    // True mientras hay una partida en primer plano: oculta las barras de la app.
    var gameActive by remember { mutableStateOf(false) }

    // ViewModel de biblioteca (compartido para poder lanzar el Wine de prueba).
    val libraryViewModel: com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel =
        viewModel(factory = com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel.Factory)

    // Instalación automática del runtime (RootFS → PRoot → Wine/Box64 → apt →
    // motores). Se lanza desde el botón de arquitectura de la barra superior.
    val enginesViewModel: com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel =
        viewModel(factory = com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel.Factory)
    val runtimeAuto by enginesViewModel.runtimeAuto.collectAsState()

    // Estado del runtime: verde cuando están todos los componentes instalados.
    val resolver = container.runtimeResolver
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            ready = runCatching { resolver.isReadyToPlay() }.getOrDefault(false)
            delay(3000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // Evita que la cámara/notch tape la barra (pestañas) en móviles con
            // cutout casi en pantalla.
            .windowInsetsPadding(WindowInsets.displayCutout),
    ) {
        if (!gameActive) {
            ConsoleTopBar(
                current = tab,
                settingsOpen = settingsOpen,
                ready = ready,
                onSelect = {
                    tab = it
                    settingsOpen = false
                },
                onToggleSettings = { settingsOpen = !settingsOpen },
                onConfigure = { enginesViewModel.configureRuntimeAutomatically() },
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                filesOpen -> Box(Modifier.fillMaxSize()) {
                    com.harvey.pcruntimeparaandroid.ui.files.FileManagerScreen()
                    IconButton(
                        onClick = { filesOpen = false },
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
                    }
                }
                settingsOpen -> SettingsHost(
                    onExit = { settingsOpen = false },
                    onWineTest = {
                        settingsOpen = false
                        // La sesión (canvas) vive en la pestaña Biblioteca.
                        tab = ConsoleTab.BIBLIOTECA
                        libraryViewModel.launchWineTest()
                    },
                )
                tab == ConsoleTab.JUEGOS -> JuegosTab(
                    ready = ready,
                    onManageFiles = { filesOpen = true },
                )
                tab == ConsoleTab.BIBLIOTECA -> LibraryScreen(
                    viewModel = libraryViewModel,
                    onSessionActive = { gameActive = it },
                )
                else -> ControlsTab()
            }
        }
        if (!gameActive) {
            ConsoleStatusBar()
        }
    }

    // Progreso paso a paso de la instalación automática.
    runtimeAuto?.let { auto ->
        RuntimeSetupDialog(
            auto = auto,
            onCancel = enginesViewModel::cancelRuntimeAuto,
            onDismiss = enginesViewModel::dismissRuntimeAuto,
        )
    }
}

/** Diálogo de progreso de la instalación automática (RootFS/Wine/motores). */
@Composable
private fun RuntimeSetupDialog(
    auto: com.harvey.pcruntimeparaandroid.ui.engines.RuntimeAutoUi,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val fraction = if (auto.total > 0) auto.done.toFloat() / auto.total else 0f
    AlertDialog(
        onDismissRequest = {},
        title = { Text(if (auto.isDone) "Instalación terminada" else "Instalando…") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(auto.current ?: "Preparando…")
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Paso ${auto.done} de ${auto.total} · ${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (auto.log.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        auto.log.takeLast(6).joinToString("\n"),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (auto.isDone) {
                TextButton(onClick = onDismiss) { Text("Cerrar") }
            } else {
                TextButton(onClick = onCancel) { Text("Cancelar") }
            }
        },
    )
}

@Composable
private fun ConsoleTopBar(
    current: ConsoleTab,
    settingsOpen: Boolean,
    ready: Boolean,
    onSelect: (ConsoleTab) -> Unit,
    onToggleSettings: () -> Unit,
    onConfigure: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 12.dp),
        ) {
            // En vertical (pantalla estrecha) se compacta: sin texto de logo, sin
            // etiquetas de pestaña y sin texto de estado, para que nada se apiñe.
            val compact = maxWidth < 520.dp

            // Logo
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    // Logo real de la app (antes el placeholder ">_").
                    Image(
                        painter = painterResource(id = com.harvey.pcruntimeparaandroid.R.drawable.app_logo),
                        contentDescription = "AndroidPC",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (!compact) {
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("AndroidPC", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "juegos de PC",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Pestañas centradas (icono + texto; icono solo si es estrecho).
            Row(
                modifier = Modifier.align(Alignment.Center),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 4.dp),
            ) {
                ConsoleTab.entries.forEach { t ->
                    val selected = !settingsOpen && t == current
                    if (compact) {
                        IconButton(onClick = { onSelect(t) }) {
                            Icon(
                                imageVector = t.icon,
                                contentDescription = t.label,
                                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        TextButton(onClick = { onSelect(t) }) {
                            Icon(
                                imageVector = t.icon,
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = t.label,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }

            // Estado del runtime (icono de arquitectura): verde = listo para jugar.
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { onConfigure() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = if (ready) "Listo para jugar" else "Toca para instalar todo",
                        tint = if (ready) Color(0xFF22C55E) else Color(0xFF6B7280),
                        modifier = Modifier.size(18.dp),
                    )
                    if (!compact) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (ready) "Listo" else "Configurar",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = if (ready) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = onToggleSettings) {
                    Icon(Icons.Filled.Settings, contentDescription = "Configuración")
                }
            }
        }
    }
}

/** Barra inferior estilo consola. */
@Composable
private fun ConsoleStatusBar() {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, tonalElevation = 2.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "[ AndroidPC ] > _",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.weight(1f))
            Text(
                "v${BuildConfig.VERSION_NAME}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Host de la zona de configuración, abierta con el engranaje. */
@Composable
private fun SettingsHost(onExit: () -> Unit, onWineTest: () -> Unit) {
    var section by remember { mutableStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        when (section) {
            0 -> SettingsMenu(onOpen = { section = it }, onWineTest = onWineTest)
            2 -> EnginesScreen()
            3 -> UpdatesScreen()
            4 -> PluginsScreen()
            5 -> CompatibilityScreen()
            6 -> SettingsScreen()
            7 -> com.harvey.pcruntimeparaandroid.ui.files.FileManagerScreen()
        }
        IconButton(
            onClick = { if (section == 0) onExit() else section = 0 },
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
        }
    }
}

@Composable
private fun SettingsMenu(onOpen: (Int) -> Unit, onWineTest: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Configuración", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
        MenuRow("Archivos y almacenamiento", "Importar, mover, exportar y eliminar carpetas internas") { onOpen(7) }
        MenuRow("Motores (DXVK / VKD3D)", "Descargar y gestionar motores gráficos") { onOpen(2) }
        MenuRow("Actualizaciones", "Manifiesto remoto y plugins") { onOpen(3) }
        MenuRow("Plugins", "FPS, traductor, grabador, mods e IA") { onOpen(4) }
        MenuRow("Descubre juegos para PC", "Abre en Google Play la app de biblioteca de juegos") {
            openGamesPc(context)
        }
        MenuRow("Base de compatibilidad", "Informes por juego") { onOpen(5) }
        MenuRow("Ajustes", "Tema, cachés y acerca de") { onOpen(6) }
        MenuRow("Probar Wine (escritorio)", "Arranca Wine sin juego para probar ratón/controles") { onWineTest() }
    }
}

/** App hermana: biblioteca de juegos para PC en Google Play. */
private const val GAMESPC_URL = "https://play.google.com/store/apps/details?id=com.harvey.gamespc"

private fun openGamesPc(context: android.content.Context) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GAMESPC_URL))) }
}

@Composable
private fun MenuRow(title: String, subtitle: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Pestaña Juegos: solo importar una carpeta de juego. */
@Composable
private fun JuegosTab(ready: Boolean, onManageFiles: () -> Unit) {
    val context = LocalContext.current
    val filesViewModel: FileManagerViewModel = viewModel(factory = FileManagerViewModel.Factory)
    val fmState by filesViewModel.state.collectAsState()
    var showWarning by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { filesViewModel.import(it) }
    }

    Box(Modifier.fillMaxSize()) {
        ImportFolderCard(ready = ready, onClick = { showWarning = true })
        if (!fmState.busy) {
            fmState.status?.let {
                Text(
                    it,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Sin esto no había forma de borrar una carpeta importada (p. ej. sin .exe).
            OutlinedButton(onClick = onManageFiles) {
                Icon(Icons.Filled.FolderOpen, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Gestionar carpetas internas")
            }
            // Publicidad cruzada: nuestra app hermana de biblioteca de juegos.
            TextButton(onClick = { openGamesPc(context) }) {
                Text("Buscar juegos para PC en Google Play")
            }
        }
    }

    // Progreso de importación: "Importando carpeta..." + porcentaje.
    if (fmState.busy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(fmState.status ?: "Importando carpeta...") },
            text = {
                Column {
                    val p = fmState.progress
                    if (p != null) {
                        LinearProgressIndicator(
                            progress = { p },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("${(p * 100).toInt()}%")
                    } else {
                        // Fase de análisis: barra indeterminada + contador vivo para
                        // que se vea que hay actividad aunque aún no haya total.
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (fmState.scanned > 0) {
                            Spacer(Modifier.height(8.dp))
                            Text("Analizando carpeta… ${fmState.scanned} archivos")
                        }
                    }
                }
            },
            confirmButton = {},
        )
    }

    if (showWarning) {
        AlertDialog(
            onDismissRequest = { showWarning = false },
            title = { Text("Importar carpeta de juego") },
            text = {
                Text(
                    "Se copiará la carpeta completa al almacén interno de la app.\n\n" +
                        "IMPORTANTE: al terminar, BORRA la carpeta original para liberar " +
                        "espacio; la app usará su copia interna.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showWarning = false
                    picker.launch(null)
                }) { Text("Elegir carpeta") }
            },
            dismissButton = {
                TextButton(onClick = { showWarning = false }) { Text("Cancelar") }
            },
        )
    }
}

/** Tarjeta punteada de importación (estilo consola). */
@Composable
private fun ImportFolderCard(ready: Boolean, onClick: () -> Unit) {
    // Verde cuando el runtime está completo; acento normal mientras falte algo.
    val accent = if (ready) Color(0xFF22C55E) else MaterialTheme.colorScheme.primary
    val borderAlpha = 0.7f
    val glowAlpha = if (ready) 0.10f else 0f
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.62f)
                .clip(RoundedCornerShape(18.dp))
                .clickable(onClick = onClick)
                .drawBehind {
                    val cr = CornerRadius(18.dp.toPx())
                    if (glowAlpha > 0f) {
                        drawRoundRect(color = accent.copy(alpha = glowAlpha), cornerRadius = cr)
                    }
                    // Borde sólido (antes punteado): más limpio.
                    drawRoundRect(
                        color = accent.copy(alpha = borderAlpha),
                        style = Stroke(width = 2.dp.toPx()),
                        cornerRadius = cr,
                    )
                }
                .padding(40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.FolderOpen,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.height(18.dp))
            Text(
                "Importar carpeta de juego",
                style = MaterialTheme.typography.titleLarge,
                fontFamily = FontFamily.Monospace,
                color = accent,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Selecciona una carpeta que contenga un juego de Windows (ejecutable .exe y archivos asociados).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Pestaña de controles: elige un juego para editar sus perfiles. */
@Composable
private fun ControlsTab(viewModel: LibraryViewModel = viewModel(factory = LibraryViewModel.Factory)) {
    val state by viewModel.state.collectAsState()

    state.controlsGame?.let { game ->
        ControlEditorScreen(
            game = game,
            viewModel = viewModel,
            onClose = viewModel::closeControls,
        )
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Text("Controles", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
        Text(
            "Elige un juego para configurar el mando táctil, macros y gamepad.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        if (state.games.isEmpty()) {
            Text("No hay juegos. Importa una carpeta en la pestaña Juegos.")
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.games, key = { it.id }) { game ->
                    OutlinedButton(
                        onClick = { viewModel.openControls(game) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(game.displayName, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

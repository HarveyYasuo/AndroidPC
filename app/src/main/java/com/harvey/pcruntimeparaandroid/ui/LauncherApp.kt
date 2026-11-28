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
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shop
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Tune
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
import com.harvey.pcruntimeparaandroid.ui.chat.ChatScreen
import com.harvey.pcruntimeparaandroid.ui.common.RuntimeMissingBanner
import com.harvey.pcruntimeparaandroid.ui.compat.CompatibilityScreen
import com.harvey.pcruntimeparaandroid.ui.controls.ControlEditorScreen
import com.harvey.pcruntimeparaandroid.ui.engines.EnginesScreen
import com.harvey.pcruntimeparaandroid.ui.files.FileManagerViewModel
import com.harvey.pcruntimeparaandroid.ui.library.LibraryScreen
import com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel
import com.harvey.pcruntimeparaandroid.data.steam.SteamClientManager
import com.harvey.pcruntimeparaandroid.ui.steam.SteamScreen
import com.harvey.pcruntimeparaandroid.ui.plugins.PluginsScreen
import com.harvey.pcruntimeparaandroid.ui.settings.SettingsScreen
import com.harvey.pcruntimeparaandroid.ui.theme.LiquidGlassBackdrop
import com.harvey.pcruntimeparaandroid.ui.theme.PCRuntimeParaAndroidTheme
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass
import com.harvey.pcruntimeparaandroid.ui.updates.UpdatesScreen

// Pestañas: `TgTab` (en TelegramShell.kt) — Juegos, Biblioteca, Ajustes, Perfil.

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
    // Paleta Telegram fija: el color dinámico de Android la pisaría.
    PCRuntimeParaAndroidTheme(darkTheme = darkTheme, dynamicColor = false) {
        LauncherApp(container)
    }
}

@Composable
fun LauncherApp(container: AppContainer) {
    var tab by remember { mutableStateOf(TgTab.JUEGOS) }
    // Gestor de archivos (importar/mover/exportar/eliminar carpetas internas).
    var filesOpen by remember { mutableStateOf(false) }
    // Editor de controles (movido al menú de la barra superior).
    var controlsOpen by remember { mutableStateOf(false) }
    var steamOpen by remember { mutableStateOf(false) }
    var chatOpen by remember { mutableStateOf(false) }
    // Buscador de la barra superior (filtra la biblioteca).
    var searchActive by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // True mientras hay una partida en primer plano: oculta las barras de la app.
    var gameActive by remember { mutableStateOf(false) }
    // Evita que el anuncio de arranque tape una partida recién lanzada.
    LaunchedEffect(gameActive) {
        com.harvey.pcruntimeparaandroid.data.ads.AdsManager.setGameActive(gameActive)
    }
    val context = LocalContext.current
    val steamClientManager = remember(context, container) {
        SteamClientManager(context.applicationContext, container.runtimeResolver)
    }

    // ViewModel de biblioteca (compartido para poder lanzar el Wine de prueba).
    val libraryViewModel: com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel =
        viewModel(factory = com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel.Factory)
    val libraryState by libraryViewModel.state.collectAsState()

    // Instalación automática del runtime (RootFS → PRoot → Wine/Box64 → apt →
    // motores). Se lanza desde el botón de arquitectura de la barra superior.
    val enginesViewModel: com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel =
        viewModel(factory = com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel.Factory)
    val runtimeAuto by enginesViewModel.runtimeAuto.collectAsState()

    // "Atrás" navega dentro de la app (y no la minimiza/sale):
    //   1) cierra subpantallas (Archivos/Controles), 2) cierra la búsqueda,
    //   3) vuelve a la pestaña Juegos. En sesión de juego manda su propio
    //   BackHandler (minimizar), por eso aquí se desactiva con `gameActive`.
    androidx.activity.compose.BackHandler(
        enabled = !gameActive &&
            (filesOpen || controlsOpen || steamOpen || chatOpen || searchActive || tab != TgTab.JUEGOS),
    ) {
        when {
            chatOpen -> chatOpen = false
            filesOpen -> filesOpen = false
            controlsOpen -> controlsOpen = false
            steamOpen -> steamOpen = false
            searchActive -> {
                searchActive = false
                query = ""
                libraryViewModel.setQuery("")
            }
            tab != TgTab.JUEGOS -> tab = TgTab.JUEGOS
        }
    }

    // Estado del runtime: verde cuando están todos los componentes instalados.
    val resolver = container.runtimeResolver
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            ready = runCatching { resolver.isReadyToPlay() }.getOrDefault(false)
            delay(3000)
        }
    }

    LiquidGlassBackdrop {
        Column(
            Modifier
                .fillMaxSize()
                // Protege controles del cutout, barras visibles (incluida la de
                // título en multiventana) y teclado. Consume los insets para que
                // los Scaffold y la navegación inferior no dupliquen el espacio.
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
        if (!gameActive) {
            TgTopBar(
                title = "AndroidPC",
                searchActive = searchActive,
                query = query,
                ready = ready,
                onQueryChange = {
                    query = it
                    libraryViewModel.setQuery(it)
                },
                onSearchToggle = {
                    chatOpen = false
                    searchActive = !searchActive
                    if (searchActive) {
                        tab = TgTab.BIBLIOTECA
                    } else {
                        query = ""
                        libraryViewModel.setQuery("")
                    }
                },
                onConfigure = { enginesViewModel.configureRuntimeAutomatically() },
                onManageFiles = {
                    chatOpen = false
                    controlsOpen = false
                    steamOpen = false
                    filesOpen = true
                },
                manageSelected = filesOpen,
                onOpenChat = {
                    filesOpen = false
                    controlsOpen = false
                    steamOpen = false
                    chatOpen = !chatOpen
                },
                chatSelected = chatOpen,
                menuItems = listOf(
                    "Controles" to {
                        chatOpen = false
                        filesOpen = false
                        steamOpen = false
                        tab = TgTab.BIBLIOTECA
                        controlsOpen = true
                    },
                    "Repositorio en GitHub" to {
                        openExternal(context, "https://github.com/HarveyYasuo/AndroidPC")
                    },
                ),
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                chatOpen -> ChatScreen(onBack = { chatOpen = false })
                steamOpen -> SteamScreen(
                    manager = steamClientManager,
                    runtimeReady = ready,
                    onPrepareRuntime = enginesViewModel::configureRuntimeAutomatically,
                    onRepairHttps = { onLog -> container.wineManager.repairSteamHttps(onLog) },
                    onLaunch = { exe, title, args ->
                        steamOpen = false
                        tab = TgTab.BIBLIOTECA
                        libraryViewModel.launchExternalWindowsExecutable(exe, title, args)
                    },
                    onRegisterSteamGame = { appId, title ->
                        libraryViewModel.registerSteamVerifiedGame(appId, title)
                    },
                    onBack = { steamOpen = false },
                )
                filesOpen -> Box(Modifier.fillMaxSize()) {
                    com.harvey.pcruntimeparaandroid.ui.files.FileManagerScreen()
                    IconButton(
                        onClick = { filesOpen = false },
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Atrás")
                    }
                }
                controlsOpen -> Box(Modifier.fillMaxSize()) {
                    ControlsTab()
                    IconButton(
                        onClick = { controlsOpen = false },
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Atrás")
                    }
                }
                tab == TgTab.JUEGOS -> JuegosTab(
                    games = libraryState.games,
                    isScanning = libraryState.isScanning,
                    runtimeReady = ready,
                    onConfigureRuntime = { enginesViewModel.configureRuntimeAutomatically() },
                    onOpenSteamLite = { steamOpen = true },
                    onLaunch = { game ->
                        if (!ready) {
                            // Sin runtime el juego no puede arrancar: se lanza la
                            // descarga guiada en vez de fallar.
                            enginesViewModel.configureRuntimeAutomatically()
                        } else {
                            // La sesión de juego se compone dentro de la Biblioteca.
                            tab = TgTab.BIBLIOTECA
                            libraryViewModel.launchGame(game)
                        }
                    },
                )
                tab == TgTab.BIBLIOTECA -> LibraryScreen(
                    viewModel = libraryViewModel,
                    onSessionActive = { gameActive = it },
                    runtimeReady = ready,
                    onConfigureRuntime = { enginesViewModel.configureRuntimeAutomatically() },
                )
                tab == TgTab.AJUSTES -> SettingsHost(
                    onExit = { tab = TgTab.JUEGOS },
                    onWineTest = {
                        tab = TgTab.BIBLIOTECA
                        libraryViewModel.launchWineTest()
                    },
                )
                else -> ProfileScreen()
            }

        }
        if (!gameActive && !filesOpen && !controlsOpen && !steamOpen && !chatOpen) {
            TgBottomNav(
                current = tab,
                onSelect = { tab = it },
            )
        }
        }
    }

    // Progreso paso a paso de la instalación automática.
    runtimeAuto?.let { auto ->
        RuntimeSetupDialog(
            auto = auto,
            onCancel = enginesViewModel::cancelRuntimeAuto,
            onDismiss = enginesViewModel::dismissRuntimeAuto,
            onRetry = enginesViewModel::configureRuntimeAutomatically,
        )
    }
}



/** Diálogo de progreso de la instalación automática (RootFS/Wine/motores). */
@Composable
private fun RuntimeSetupDialog(
    auto: com.harvey.pcruntimeparaandroid.ui.engines.RuntimeAutoUi,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
) {
    // La barra suma el avance de la pieza en curso: antes se quedaba a 0% durante
    // descargas largas (wine-android son ~450 MB).
    val fraction = if (auto.total > 0) {
        ((auto.done + (auto.fraction ?: 0f)) / auto.total).coerceIn(0f, 1f)
    } else 0f
    val unsupported = auto.unsupported
    val failed = auto.failed
    val written = auto.writtenBytes
    val pieceTotal = auto.totalBytes
    val pieceFraction = auto.fraction
    AlertDialog(
        onDismissRequest = {},
        title = {
            Text(
                when {
                    unsupported -> "Dispositivo no compatible"
                    failed -> "Instalación detenida"
                    auto.kitReady -> "Kit listo: ya puedes jugar"
                    auto.isDone -> "Instalación terminada"
                    else -> "Instalando…"
                }
            )
        },
        text = {
            // Sin topes de altura, el diálogo crecía con cada línea del log (el apt
            // escribe líneas larguísimas). Ahora el tamaño es estable: estado a 2
            // líneas y el log en un área propia con scroll y límite.
            Column(Modifier.fillMaxWidth()) {
                Text(
                    auto.current ?: "Preparando…",
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    when {
                        unsupported -> "Se requiere un chip arm64 real (móvil o tablet)."
                        failed -> "${auto.done} de ${auto.total} pasos completados · puedes reintentar"
                        auto.isDone -> "Todo listo."
                        pieceFraction != null && written != null && pieceTotal != null ->
                            "${auto.done} de ${auto.total} pasos · " +
                                "${com.harvey.pcruntimeparaandroid.ui.common.formatBytes(written)} / " +
                                "${com.harvey.pcruntimeparaandroid.ui.common.formatBytes(pieceTotal)} " +
                                "(${(pieceFraction * 100).toInt()}%)"
                        else -> "Paso ${auto.done} de ${auto.total}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed || unsupported) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (auto.log.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 120.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            auto.log.takeLast(8).joinToString("\n"),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 40,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (failed) {
                    TextButton(onClick = onRetry) { Text("Reintentar") }
                }
                TextButton(
                    onClick = if (auto.isDone || failed || unsupported) onDismiss else onCancel,
                ) {
                    Text(
                        when {
                            auto.isDone || failed || unsupported -> "Cerrar"
                            auto.kitReady -> "Instalar luego"
                            else -> "Cancelar"
                        }
                    )
                }
            }
        },
    )
}

@Composable
private fun SettingsHost(onExit: () -> Unit, onWineTest: () -> Unit) {
    var section by remember { mutableStateOf(0) }
    // Dentro de una sección, "Atrás" vuelve al menú de configuración (no a Juegos).
    androidx.activity.compose.BackHandler(enabled = section != 0) { section = 0 }
    Box(Modifier.fillMaxSize()) {
        when (section) {
            0 -> SettingsMenu(onOpen = { section = it }, onWineTest = onWineTest)
            2 -> EnginesScreen(onBack = { section = 0 })
            3 -> UpdatesScreen(onBack = { section = 0 })
            4 -> PluginsScreen(onBack = { section = 0 })
            5 -> CompatibilityScreen(onBack = { section = 0 })
            6 -> SettingsScreen(onBack = { section = 0 })
            7 -> com.harvey.pcruntimeparaandroid.ui.files.FileManagerScreen(onBack = { section = 0 })
            8 -> com.harvey.pcruntimeparaandroid.ui.graphics.AdaptiveGraphicsScreen(onBack = { section = 0 })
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
            .padding(vertical = 8.dp),
    ) {
        MenuRow(Icons.Rounded.FolderOpen, "Archivos y almacenamiento", "Importar, mover, exportar y eliminar carpetas internas") { onOpen(7) }
        MenuRow(Icons.Rounded.Memory, "Motores (DXVK / VKD3D)", "Descargar y gestionar motores gráficos") { onOpen(2) }
        MenuRow(
            Icons.Rounded.Tune,
            "Motor gráfico adaptativo",
            "Capacidades Vulkan, rutas y calibración de la GPU",
        ) { onOpen(8) }
        MenuRow(Icons.Rounded.Refresh, "Actualizaciones", "Manifiesto remoto y plugins") { onOpen(3) }
        MenuRow(Icons.Rounded.Extension, "Plugins", "FPS, traductor, grabador, mods e IA") { onOpen(4) }
        MenuRow(Icons.Rounded.Shop, "Descubre juegos para PC", "Abre en Google Play la app de biblioteca de juegos") {
            openGamesPc(context)
        }
        MenuRow(Icons.Rounded.Insights, "Base de compatibilidad", "Informes por juego") { onOpen(5) }
        MenuRow(Icons.Rounded.Settings, "Ajustes", "Tema, cachés y acerca de") { onOpen(6) }
        MenuRow(Icons.Rounded.PlayArrow, "Probar Wine (escritorio)", "Arranca Wine sin juego para probar ratón/controles") { onWineTest() }
    }
}

/** App hermana: biblioteca de juegos para PC en Google Play. */
private const val GAMESPC_URL = "https://play.google.com/store/apps/details?id=com.harvey.gamespc"

private fun openGamesPc(context: android.content.Context) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GAMESPC_URL))) }
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    TgRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        trailing = {
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = TgColors.Secondary,
            )
        },
    )
}

/** Pestaña Juegos: accesos de importación + tarjetas de los juegos detectados. */
@Composable
private fun JuegosTab(
    games: List<com.harvey.pcruntimeparaandroid.data.db.GameEntity>,
    isScanning: Boolean,
    runtimeReady: Boolean,
    onConfigureRuntime: () -> Unit,
    onOpenSteamLite: () -> Unit,
    onLaunch: (com.harvey.pcruntimeparaandroid.data.db.GameEntity) -> Unit,
) {
    val filesViewModel: FileManagerViewModel = viewModel(factory = FileManagerViewModel.Factory)
    val fmState by filesViewModel.state.collectAsState()
    var showWarning by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { filesViewModel.import(it) }
    }

    Column(Modifier.fillMaxSize()) {
        // Aviso para descargar el runtime: mismo atajo que el icono superior.
        if (!runtimeReady) {
            RuntimeMissingBanner(onDownload = onConfigureRuntime)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .liquidGlass(shape = RoundedCornerShape(16.dp), selected = true, fillAlpha = 0.28f)
                    .clickable { showWarning = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = Color.White, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text("Importar", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .liquidGlass(shape = RoundedCornerShape(16.dp), fillAlpha = 0.50f)
                    .clickable(onClick = onOpenSteamLite)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.CloudDownload, contentDescription = null, tint = TgColors.Accent, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text("Steam Lite", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
        if (isScanning) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (games.isEmpty()) {
            TgEmptyState(
                title = if (isScanning) "Buscando juegos…" else "No hay juegos",
                subtitle = "Importa una carpeta con el .exe de tu juego y aparecerá aquí.",
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(2),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(
                    items = games,
                    key = { it.id },
                ) { game ->
                    com.harvey.pcruntimeparaandroid.ui.library.GameCard(
                        game = game,
                        onClick = { onLaunch(game) },
                    )
                }
            }
        }
        if (!fmState.busy) {
            fmState.status?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = TgColors.Secondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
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

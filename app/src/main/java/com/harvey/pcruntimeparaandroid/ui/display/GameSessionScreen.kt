package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.SportsEsports
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.ControlZone
import com.harvey.pcruntimeparaandroid.data.controls.DefaultBandsLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultFramedLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultNeonLayout
import com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle
import com.harvey.pcruntimeparaandroid.data.display.DisplayConfig
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import java.io.File

/**
 * Pantalla completa de la sesión de juego. Muestra el framebuffer del servidor
 * X embebido y, si se pide, el registro en vivo. Al minimizar la sesión el
 * juego sigue corriendo y se ofrece un acceso flotante para volver.
 */
@Composable
fun GameSessionScreen(
    gameName: String,
    config: DisplayConfig?,
    framebuffer: File?,
    log: List<String>,
    message: String?,
    controlLayout: ControlLayout? = null,
    glesRenderer: Boolean = false,
    controlsStyle: com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle =
        com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar los controles en pantalla. */
    haptics: Boolean = true,
    /** Proporción del área de juego con el estilo «Bandas». */
    bandsAspect: com.harvey.pcruntimeparaandroid.data.repo.BandsAspect =
        com.harvey.pcruntimeparaandroid.data.repo.BandsAspect.RATIO_4_3,
    /** Cambiar controles sin salir de la partida. */
    onChangeControlsStyle: (com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle) -> Unit = {},
    onChangeBandsAspect: (com.harvey.pcruntimeparaandroid.data.repo.BandsAspect) -> Unit = {},
    onChangeHaptics: (Boolean) -> Unit = {},
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    /** Sesión minimizada: el juego y la conexión X siguen vivos, sin UI. */
    hidden: Boolean = false,
) {
    var showLog by remember { mutableStateOf(false) }
    // Controles en pantalla (se pueden ocultar) y su panel de ajuste rápido.
    var controlsVisible by remember { mutableStateOf(true) }
    var showControlsConfig by remember { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    LaunchedEffect(hidden) {
        if (hidden) showKeyboard = false
    }

    // La sesión de juego gira a horizontal automáticamente. Al minimizar o salir
    // se vuelve a la orientación del sensor (la biblioteca queda en vertical).
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity, hidden) {
        activity?.requestedOrientation =
            if (hidden) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // "Atrás" no debe cerrar la app (mataría el juego): minimiza la sesión.
    if (!hidden) BackHandler(enabled = !showKeyboard && !showControlsConfig) { onMinimize() }

    // Inyector X compartido por la superficie de vídeo y los controles. Es de la
    // SESIÓN: se mantiene conectado aunque la sesión se minimice porque hace de
    // cliente vivo del servidor X (sin clientes, Xvfb se resetea y tumba las
    // conexiones de Wine -> el juego muere con `BadWindow`).
    val input = remember(config, framebuffer) {
        if (config != null && framebuffer != null) {
            X11Input(x11SocketFor(config, framebuffer), config.width, config.height)
        } else {
            null
        }
    }
    LaunchedEffect(input) {
        val i = input ?: return@LaunchedEffect
        while (isActive) {
            withContext(Dispatchers.IO) {
                if (!i.ready) runCatching { i.connect() }
                // Mantiene el foco en la ventana de Wine (aparece tras arrancar).
                runCatching { i.focusGameWindow() }
            }
            delay(2000)
        }
    }
    DisposableEffect(input) { onDispose { input?.close() } }

    // La biblioteca queda compuesta debajo de la sesión: al entrar en partida
    // se sueltan las portadas en RAM (Coil) para dejar memoria al runtime
    // (Wine+box64+DOOM pueden necesitar >500 MB en un móvil de 4 GB).
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(Unit) {
        runCatching { coil.Coil.imageLoader(appContext).memoryCache?.clear() }
        runCatching { System.gc() }
    }

    // Minimizada: sin vídeo ni controles, pero con la sesión y el inyector vivos.
    if (hidden) return

    // Barra superior de la sesión: se auto-oculta a los 3 s y reaparece al
    // tocar la franja superior (para jugar a pantalla completa).
    var barVisible by remember { mutableStateOf(true) }
    var revealKey by remember { mutableStateOf(0) }
    LaunchedEffect(revealKey) {
        barVisible = true
        delay(3000)
        barVisible = false
    }

    // Fondo transparente: el vídeo lo aporta el SurfaceView (detrás). Los
    // paneles (log/arranque) sí pintan su propio negro.
    Box(
        modifier = Modifier
            .fillMaxSize()
            // La sesión se compone ENCIMA de la biblioteca: si un toque cae en una
            // zona sin control (p. ej. una banda vacía), se colaba a las filas de
            // debajo y aparecían diálogos invisibles. Aquí se consumen todos los
            // toques que no haya tomado ya un control.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        when {
            config != null && framebuffer != null && input != null && !showLog ->
                GameDisplay(
                    config = config,
                    framebuffer = framebuffer,
                    input = input,
                    gles = glesRenderer,
                    cameraSensitivity = cameraSensitivity,
                    framedHeightFraction = controlsStyle.framedHeightFraction,
                )
            showLog -> LogPanel(log = log, message = message)
            else -> StartingIndicator(message)
        }

        // Franja para revelar la barra superior cuando está oculta. Va DEBAJO de los
        // controles y más estrecha (55 % central) para no robar el toque de Esc/Enter,
        // que viven en las esquinas superiores de las bandas.
        if (!barVisible && !showLog) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.55f)
                    .height(40.dp)
                    .align(Alignment.TopCenter)
                    .clickable { revealKey++ },
            )
        }

        // Los modos enmarcados preservan el viewport y sitúan controles solo
        // en el marco negro. Cambiar desde otro estilo no reutiliza posiciones
        // SCREEN que podrían quedar encima del juego.
        if (!showLog && controlsVisible && input != null && controlLayout != null) {
            val zoned = controlLayout.controls.any { it.zone != ControlZone.SCREEN }
            val presentedLayout = when {
                controlsStyle.isFramed -> if (zoned) controlLayout else DefaultFramedLayout
                controlsStyle == ControlsStyle.BANDS -> if (zoned) controlLayout else DefaultBandsLayout
                zoned && controlsStyle == ControlsStyle.NEON -> DefaultNeonLayout
                zoned -> DefaultControlLayout
                else -> controlLayout
            }
            when (controlsStyle) {
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.CLASSIC ->
                    VirtualControlsOverlay(
                        layout = presentedLayout,
                        input = input,
                        cameraSensitivity = cameraSensitivity,
                    )
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.CARBON ->
                    CarbonControlsOverlay(
                        layout = presentedLayout,
                        input = input,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                    )
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.NEON ->
                    NeonControlsOverlay(
                        layout = presentedLayout,
                        input = input,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                    )
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS ->
                    BandsControlsOverlay(
                        layout = presentedLayout,
                        input = input,
                        config = config,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                    )
                ControlsStyle.CONSOLE, ControlsStyle.ARCADE, ControlsStyle.CINEMA ->
                    BandsControlsOverlay(
                        layout = presentedLayout,
                        input = input,
                        config = config,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                        framedHeightFraction = controlsStyle.framedHeightFraction,
                    )
            }
        }

        if (barVisible || showLog) Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = gameName,
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { controlsVisible = !controlsVisible }) {
                Icon(
                    imageVector = Icons.Filled.SportsEsports,
                    contentDescription = if (controlsVisible) "Ocultar controles" else "Mostrar controles",
                    tint = if (controlsVisible) Color(0xFF22C55E) else Color.White,
                )
            }
            IconButton(
                onClick = { showKeyboard = true },
                enabled = input?.ready == true,
            ) {
                Icon(
                    imageVector = Icons.Filled.Keyboard,
                    contentDescription = "Abrir teclado de Android para Wine",
                    tint = Color.White,
                )
            }
            IconButton(onClick = { showLog = !showLog }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = if (showLog) "Ver juego" else "Ver registro",
                    tint = Color.White,
                )
            }
            IconButton(onClick = { showControlsConfig = true }) {
                Icon(
                    imageVector = Icons.Filled.Tune,
                    contentDescription = "Controles y área de juego",
                    tint = Color.White,
                )
            }
            IconButton(onClick = onMinimize) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Minimizar",
                    tint = Color.White,
                )
            }
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Cerrar",
                    tint = Color.White,
                )
            }
        }

        if (showKeyboard && input != null) {
            GameKeyboardDialog(
                input = input,
                onDismiss = { showKeyboard = false },
            )
        }

        // Ajuste rápido de controles **sin salir de la partida**: el estilo cambia
        // al momento; la proporción del área de juego se aplica al reiniciar.
        if (showControlsConfig) {
            AlertDialog(
                onDismissRequest = { showControlsConfig = false },
                title = { Text("Controles y área de juego") },
                text = {
                    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                        Text("Estilo de controles", style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                        ) {
                            com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.entries.forEach { option ->
                                FilterChip(
                                    selected = controlsStyle == option,
                                    onClick = { onChangeControlsStyle(option) },
                                    label = { Text(option.shortLabel) },
                                )
                            }
                        }
                        if (controlsStyle.isFramed) {
                            Text(
                                "Pantalla central 16:9 y controles fuera del juego. " +
                                    "La proporción de X11 se actualiza al reiniciar la partida; " +
                                    "el tamaño visual cambia al instante.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (controlsStyle == com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS) {
                            Text("Área de juego", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                                com.harvey.pcruntimeparaandroid.data.repo.BandsAspect.entries.forEach { option ->
                                    FilterChip(
                                        selected = bandsAspect == option,
                                        onClick = { onChangeBandsAspect(option) },
                                        label = { Text(option.label) },
                                    )
                                }
                            }
                            Text(
                                "La proporción se aplica al reiniciar la partida (el estilo, al momento).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Vibración al pulsar",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(checked = haptics, onCheckedChange = onChangeHaptics)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showControlsConfig = false }) { Text("Listo") }
                },
            )
        }
    }
}

@Composable
private fun LogPanel(log: List<String>, message: String?) {
    val scroll = rememberScrollState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var copied by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(top = 56.dp, start = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        message?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF80CBC4))
            Spacer(Modifier.size(8.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Registro (${log.size} líneas)",
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF78909C),
                modifier = Modifier.weight(1f),
            )
            // Copiar en un toque: seleccionar texto en pantalla táctil es incómodo
            // (y el aislamiento de toques de la sesión lo complica aún más).
            TextButton(onClick = {
                runCatching {
                    val clip = android.content.ClipData.newPlainText("run_log", log.joinToString("\n"))
                    (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(clip)
                    copied = true
                    android.widget.Toast.makeText(
                        context,
                        "Log copiado (${log.size} líneas)",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }) { Text(if (copied) "Copiado ✓" else "Copiar log") }
        }
        SelectionContainer {
            Text(
                text = if (log.isEmpty()) "Sin registros todavía." else log.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFFB0BEC5),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(scroll),
            )
        }
    }
}

@Composable
private fun StartingIndicator(message: String?) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(color = Color.White)
        Spacer(Modifier.size(12.dp))
        Text(
            text = message ?: "Iniciando el servidor gráfico…",
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
        )
        Spacer(Modifier.size(4.dp))
        Text(
            text = "Preparando PRoot, RootFS y Wine",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF9E9E9E),
        )
    }
}

/** Sube por los `ContextWrapper` hasta encontrar la Activity contenedora. */
private fun Context.findActivity(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}


package com.harvey.pcruntimeparaandroid.ui.display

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.SportsEsports
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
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
        com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.CARBON,
    cameraSensitivity: Float = com.harvey.pcruntimeparaandroid.data.repo.DEFAULT_CAMERA_SENSITIVITY,
    /** Vibración al pulsar los controles en pantalla. */
    haptics: Boolean = true,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
) {
    var showLog by remember { mutableStateOf(false) }
    // Controles en pantalla (se pueden ocultar).
    var controlsVisible by remember { mutableStateOf(true) }

    // La sesión de juego gira a horizontal automáticamente. Al salir se vuelve a
    // la orientación del sensor (sin bloqueo para el resto de la app).
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // "Atrás" no debe cerrar la app (mataría el juego): minimiza la sesión.
    BackHandler { onMinimize() }

    // Inyector X compartido por la superficie de vídeo y los controles.
    val input = remember(config, framebuffer) {
        if (config != null && framebuffer != null) {
            X11Input(x11SocketFor(config, framebuffer))
        } else {
            null
        }
    }
    LaunchedEffect(input) { runCatching { input?.connect() } }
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
    Box(modifier = Modifier.fillMaxSize()) {
        when {
            config != null && framebuffer != null && input != null && !showLog ->
                GameDisplay(
                    config = config,
                    framebuffer = framebuffer,
                    input = input,
                    gles = glesRenderer,
                    cameraSensitivity = cameraSensitivity,
                )
            showLog -> LogPanel(log = log, message = message)
            else -> StartingIndicator(message)
        }

        // Controles virtuales sobre el juego. El estilo es solo visual.
        if (!showLog && controlsVisible && input != null && controlLayout != null) {
            when (controlsStyle) {
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.CLASSIC ->
                    VirtualControlsOverlay(
                        layout = controlLayout,
                        input = input,
                        cameraSensitivity = cameraSensitivity,
                    )
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.CARBON ->
                    CarbonControlsOverlay(
                        layout = controlLayout,
                        input = input,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                    )
                com.harvey.pcruntimeparaandroid.data.repo.ControlsStyle.BANDS ->
                    BandsControlsOverlay(
                        input = input,
                        framebufferAspect = config?.let { it.width.toFloat() / it.height.toFloat() } ?: 1f,
                        cameraSensitivity = cameraSensitivity,
                        haptics = haptics,
                    )
            }
        }

        if (!barVisible && !showLog) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .align(Alignment.TopCenter)
                    .clickable { revealKey++ },
            )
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
            IconButton(onClick = { showLog = !showLog }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = if (showLog) "Ver juego" else "Ver registro",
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
    }
}

@Composable
private fun LogPanel(log: List<String>, message: String?) {
    val scroll = rememberScrollState()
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


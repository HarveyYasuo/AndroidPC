package com.harvey.pcruntimeparaandroid.ui.steam

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteAuthState
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDownloadPlan
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepotSnapshot
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteGamePreview
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native CM QR login. Challenge URLs are secret and never logged. */
@Composable
internal fun SteamLiteAuthenticationCard() {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var auth by remember { mutableStateOf(SteamLiteAuthState()) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var selectedGame by remember { mutableStateOf<SteamLiteGamePreview?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var downloadPlan by remember { mutableStateOf<SteamLiteDownloadPlan?>(null) }
    var depotSnapshot by remember { mutableStateOf(SteamLiteDepotSnapshot()) }

    LaunchedEffect(auth.phase) {
        if (auth.phase != "ready") {
            selectedGame = null
            downloadPlan = null
            depotSnapshot = SteamLiteDepotSnapshot()
        }
    }

    // Native worker is cancelled when leaving this screen.
    DisposableEffect(Unit) {
        onDispose { SteamLiteEngine.cancelQrSession() }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            val result = withContext(Dispatchers.IO) {
                Pair(SteamLiteEngine.authSnapshot(), SteamLiteEngine.depotSnapshot())
            }
            auth = result.first
            depotSnapshot = result.second
            delay(900)
        }
    }

    val active = auth.phase in setOf(
        "connecting", "waiting_for_scan", "waiting_for_guard",
        "library_loading", "ready", "library_unavailable", "disconnected",
    )
    val qrImage = remember(auth.qrUrl) {
        auth.qrUrl?.let { url -> runCatching { renderAuthQr(url) }.getOrNull() }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Steam Lite Authentication — Fase 1", style = MaterialTheme.typography.titleMedium)
            Text(
                "Inicio de sesión experimental mediante Steam CM. No pide contraseñas, " +
                    "no inicia Wine/Box64 y no almacena tokens ni el QR en disco.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Es un cliente no oficial; antes de distribuirlo públicamente " +
                    "debemos revisar los términos de Valve. Tu estado podría aparecer en línea.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!active) {
                Button(onClick = {
                    actionError = null
                    scope.launch {
                        val started = withContext(Dispatchers.IO) {
                            SteamLiteEngine.startQrSession()
                        }
                        if (!started) {
                            actionError = "No se pudo iniciar QR. Si acabas de cancelar, reinténtalo."
                        }
                    }
                }) { Text("Iniciar sesión con QR de Steam Guard") }
            } else {
                OutlinedButton(onClick = {
                    SteamLiteEngine.cancelQrSession()
                    auth = SteamLiteAuthState()
                    actionError = null
                }) { Text("Cerrar sesión de prueba / cancelar") }
            }

            if (auth.phase != "idle") {
                Text(
                    when (auth.phase) {
                        "connecting" -> "Conectando con Steam..."
                        "waiting_for_scan" -> "Escanea el QR con Steam Mobile y aprueba la sesión."
                        "waiting_for_guard" -> "Confirma el acceso mediante Steam Guard."
                        "library_loading" -> "Autenticado. Solicitando biblioteca..."
                        "ready" -> "Sesión activa. Biblioteca recibida."
                        "library_unavailable" -> "Sesión activa; la biblioteca no respondió."
                        "disconnected" -> "Conexión Steam cerrada."
                        "error" -> "Error de autenticación."
                        else -> "Estado: ${auth.phase}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            if (qrImage != null && auth.phase == "waiting_for_scan") {
                Image(
                    bitmap = qrImage.asImageBitmap(),
                    contentDescription = "Código QR temporal de Steam Guard",
                    modifier = Modifier
                        .size(252.dp)
                        .background(Color.White)
                        .padding(6.dp),
                )
                Text(
                    "Escanea con Steam Mobile desde otro dispositivo. " +
                        "No compartas capturas del código QR.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (auth.phase == "waiting_for_scan") {
                Text("No se pudo generar el QR. Cancela y prueba de nuevo.")
            }

            auth.accountName?.let { Text("Cuenta: $it") }
            auth.ownedCount?.let { Text("Juegos reportados: $it") }
            if (auth.games.isNotEmpty()) {
                Text("Vista previa de biblioteca", style = MaterialTheme.typography.titleSmall)
                auth.games.take(15).forEach { game ->
                    Text(
                        "${game.name} (AppID ${game.appId})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (auth.games.size > 15) {
                    Text("Se muestran 15 juegos; paginación pendiente.", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (auth.phase == "ready" && auth.games.isNotEmpty()) {
                Text("Steam Lite Downloads — preparación (fase 2A)",
                    style = MaterialTheme.typography.titleMedium)
                Text(
                    "Selecciona un juego de tu biblioteca para comprobar " +
                        "el espacio libre y preparar el descubrimiento de depots. " +
                        "Todavía NO descarga archivos.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Box {
                    OutlinedButton(onClick = { menuExpanded = true }) {
                        Text(selectedGame?.name ?: "Elegir un juego")
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        auth.games.forEach { game ->
                            DropdownMenuItem(
                                text = { Text(game.name) },
                                onClick = {
                                    selectedGame = game
                                    downloadPlan = null
                                    SteamLiteEngine.cancelDepotDiscovery()
                                    depotSnapshot = SteamLiteDepotSnapshot()
                                    menuExpanded = false
                                },
                            )
                        }
                    }
                }
                Button(
                    enabled = selectedGame != null,
                    onClick = {
                        val appId = selectedGame?.appId ?: return@Button
                        scope.launch {
                            downloadPlan = withContext(Dispatchers.IO) {
                                SteamLiteEngine.downloadPreflight(
                                    appId = appId,
                                    availableBytes = context.filesDir.usableSpace,
                                )
                            }
                        }
                    },
                ) { Text("Comprobar antes de descargar") }
                downloadPlan?.let { plan ->
                    Text(
                        if (plan.status == "depot_discovery_pending") {
                            "Precomprobación correcta para AppID ${plan.appId}. " +
                                "Buffer de lectura previsto: ${plan.streamBufferKiB} KiB. " +
                                "Reserva mínima exigida: ${plan.reserveStorageMiB} MiB. " +
                                "Falta verificar los depots y su tamaño real; " +
                                "no se descargó ningún archivo."
                        } else {
                            "Descarga no preparada: ${plan.errorCode ?: "UNKNOWN"}."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (downloadPlan?.status == "depot_discovery_pending" &&
                    downloadPlan?.appId == selectedGame?.appId
                ) {
                    OutlinedButton(onClick = {
                        val appId = selectedGame?.appId ?: return@OutlinedButton
                        scope.launch {
                            val started = withContext(Dispatchers.IO) {
                                SteamLiteEngine.startDepotDiscovery(appId)
                            }
                            if (!started) {
                                actionError = "No se pudo iniciar la consulta. " +
                                    "Comprueba que la sesión siga abierta."
                            } else {
                                actionError = null
                            }
                        }
                    }) { Text("Consultar depots Windows (Steam PICS)") }
                }
                if (depotSnapshot.phase != "idle" &&
                    depotSnapshot.appId == selectedGame?.appId
                ) {
                    Text(
                        when (depotSnapshot.phase) {
                            "connecting" -> "Conectando a Steam para consultar metadatos..."
                            "querying_pics" -> "Consultando depots de la rama pública..."
                            "ready" -> "Depots candidatos encontrados: ${depotSnapshot.depots.size}"
                            "error" -> "La consulta falló: ${depotSnapshot.errorCode ?: "UNKNOWN"}"
                            else -> "Estado: ${depotSnapshot.phase}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (depotSnapshot.phase == "ready") {
                        Text(
                            "Son metadatos reales de Steam, no prueba de acceso " +
                                "ni de compatibilidad del juego. No se descarga nada.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        depotSnapshot.depots.take(12).forEach { depot ->
                            val size = depot.installedSizeBytes?.let {
                                "${it / 1024 / 1024} MiB"
                            } ?: "desconocido"
                            Text(
                                "Depot ${depot.depotId}: ${depot.name ?: "Sin nombre"} " +
                                    "(instalación: $size; OS: ${depot.osList.joinToString().ifBlank { "general" }})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (depotSnapshot.truncated || depotSnapshot.depots.size > 12) {
                            Text(
                                "Vista limitada. Falta verificar el acceso a cada depot.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            auth.errorCode?.let { code ->
                Text(
                    "Diagnóstico: $code (sin credenciales en registros).",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(
                "Tokens solo en memoria durante la sesión. " +
                    "Descargas y reanudación de sesión aún no implementadas.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun renderAuthQr(url: String): Bitmap {
    require(url.startsWith("https://") && url.length <= 2048)
    val size = 336
    val hints = mapOf(EncodeHintType.MARGIN to 3)
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size, hints)
    val pixels = IntArray(size * size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            pixels[y * size + x] =
                if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
        }
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

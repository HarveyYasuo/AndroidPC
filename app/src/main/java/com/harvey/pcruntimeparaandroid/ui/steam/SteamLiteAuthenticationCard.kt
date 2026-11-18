package com.harvey.pcruntimeparaandroid.ui.steam

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteAuthState
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDownloadPlan
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepotSnapshot
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteCdnPilotState
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteGamePreview
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteEngine
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteInstallationState
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepotSuggestion
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteInstallationCatalog
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLitePePreflight
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDeviceReadiness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native CM QR login. Challenge URLs are secret and never logged. */
@Composable
internal fun SteamLiteAuthenticationCard(
    onRegisterSteamGame: suspend (Long, String) -> String,
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var auth by remember { mutableStateOf(SteamLiteAuthState()) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var initializingVault by remember { mutableStateOf(true) }
    var storedSessionAvailable by remember { mutableStateOf(false) }
    var selectedGame by remember { mutableStateOf<SteamLiteGamePreview?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var downloadPlan by remember { mutableStateOf<SteamLiteDownloadPlan?>(null) }
    var depotSnapshot by remember { mutableStateOf(SteamLiteDepotSnapshot()) }
    var cdnPilot by remember { mutableStateOf(SteamLiteCdnPilotState()) }
    var installation by remember { mutableStateOf(SteamLiteInstallationState()) }
    var selectedDepots by remember { mutableStateOf(setOf<Long>()) }
    var plannedDepots by remember { mutableStateOf(setOf<Long>()) }
    var proposedDepots by remember { mutableStateOf(SteamLiteDepotSuggestion()) }
    var preferredDepotLanguage by remember { mutableStateOf("es") }
    var installationCatalog by remember { mutableStateOf(SteamLiteInstallationCatalog()) }
    var pePreflight by remember { mutableStateOf(SteamLitePePreflight()) }
    var pePreflightAppId by remember { mutableStateOf(0L) }
    var peChecking by remember { mutableStateOf(false) }
    var deviceReadiness by remember { mutableStateOf<SteamLiteDeviceReadiness?>(null) }
    var libraryRegistering by remember { mutableStateOf(false) }
    var libraryRegisterResult by remember { mutableStateOf<String?>(null) }
    var selectedSizeBand by remember { mutableStateOf(0) }
    var sizeBandMenuExpanded by remember { mutableStateOf(false) }
    // Diagnostic / CDN pilot controls are opt-in; do not remove them.
    var showAdvancedTools by remember { mutableStateOf(false) }
    var showManualInstall by remember { mutableStateOf(false) }
    var quickBusy by remember { mutableStateOf(false) }
    val sizeBandLabels = listOf(
        "Cualquier tamaño (hasta 8 MiB)",
        "64–256 KiB",
        "256 KiB–1 MiB",
        "1–8 MiB",
    )

    LaunchedEffect(auth.phase) {
        // A primary CM disconnect must not wipe a running or finished CDN
        // pilot from Compose. The independent worker may still be authorized.
        if (auth.phase !in setOf("ready", "disconnected")) {
            selectedGame = null
            downloadPlan = null
            depotSnapshot = SteamLiteDepotSnapshot()
            cdnPilot = SteamLiteCdnPilotState()
            installation = SteamLiteInstallationState()
            selectedDepots = emptySet()
            plannedDepots = emptySet()
            proposedDepots = SteamLiteDepotSuggestion()
            pePreflight = SteamLitePePreflight()
            pePreflightAppId = 0L
            libraryRegisterResult = null
        }
    }

    // Switching to Steam Mobile or WhatsApp must not cancel the pending QR
    // challenge. The worker continues for at most its native timeout and
    // seals the token directly from its background thread after approval.
    LaunchedEffect(Unit) {
        val initial = withContext(Dispatchers.IO) {
            val configured = SteamLiteEngine.configureVault(context)
            val saved = SteamLiteEngine.hasSavedSession(context)
            val phase = SteamLiteEngine.authSnapshot().phase
            val cdnPhase = SteamLiteEngine.cdnPilotSnapshot().phase
            val cdnRunning = cdnPhase in setOf(
                "connecting", "checking_license", "fetching_manifest",
                "checking_existing", "downloading",
            )
            val picsPhase = SteamLiteEngine.depotSnapshot().phase
            val picsInUse = picsPhase in setOf("connecting", "querying_pics", "ready")
            val resumable = phase in setOf("idle", "disconnected", "error")
            // Do not create another primary CM generation while PICS/CDN
            // operates under a previously-approved Steam session lease.
            val resumed = if (configured && saved && resumable && !cdnRunning && !picsInUse) {
                SteamLiteEngine.resumeSavedSession(context)
            } else false
            Triple(configured, saved, resumed)
        }
        storedSessionAvailable = initial.second
        if (initial.third) {
            auth = withContext(Dispatchers.IO) { SteamLiteEngine.authSnapshot() }
        }
        initializingVault = false
        if (!initial.first) {
            actionError = "No se pudo preparar Android Keystore. " +
                "El QR puede funcionar, pero la sesión no quedará guardada."
        } else if (initial.second && !initial.third &&
            SteamLiteEngine.authSnapshot().phase in setOf("idle", "disconnected", "error") &&
            SteamLiteEngine.cdnPilotSnapshot().phase !in setOf(
                "connecting", "checking_license", "fetching_manifest",
                "checking_existing", "downloading",
            ) &&
            SteamLiteEngine.depotSnapshot().phase !in setOf(
                "connecting", "querying_pics", "ready",
            )
        ) {
            actionError = "No se pudo recuperar la sesión cifrada. " +
                "Puedes iniciar Steam Guard nuevamente o borrar la sesión anterior."
        }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            val result = withContext(Dispatchers.IO) {
                Pair(
                    Triple(
                        SteamLiteEngine.authSnapshot(),
                        SteamLiteEngine.depotSnapshot(),
                        SteamLiteEngine.cdnPilotSnapshot(),
                    ),
                    SteamLiteEngine.installationSnapshot(),
                )
            }
            auth = result.first.first
            depotSnapshot = result.first.second
            cdnPilot = result.first.third
            installation = result.second
            delay(900)
        }
    }

    LaunchedEffect(installation.phase, selectedGame?.appId) {
        installationCatalog = withContext(Dispatchers.IO) {
            SteamLiteEngine.installationCatalog(context)
        }
    }

    val active = auth.phase in setOf(
        "connecting", "restoring_session", "waiting_for_scan", "waiting_for_guard",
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Filled.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Cuenta de Steam",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                val connected = auth.phase == "ready"
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (connected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        when {
                            connected -> "Conectado"
                            auth.phase == "disconnected" -> "Desconectado"
                            initializingVault || auth.phase in setOf(
                                "connecting", "restoring_session", "waiting_for_scan",
                                "waiting_for_guard", "library_loading"
                            ) -> "Conectando"
                            else -> "Sin sesión"
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (connected) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "La sesión se guarda cifrada con Android Keystore para reutilizarla " +
                    "entre sesiones. No guardamos la contraseña ni el QR. " +
                    "Steam puede exigir Steam Guard de nuevo si revoca el token.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Esta conexión es no oficial y no está afiliada con Valve. " +
                    "Revisa los términos oficiales mostrados arriba antes de iniciar sesión. " +
                    "Tu estado podría aparecer en línea mientras la sesión esté conectada.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (initializingVault) {
                Text("Comprobando sesión cifrada...")
            } else if (!active) {
                Button(onClick = {
                    actionError = null
                    scope.launch {
                        val started = withContext(Dispatchers.IO) {
                            SteamLiteEngine.configureVault(context) &&
                                SteamLiteEngine.startQrSession()
                        }
                        if (!started) {
                            actionError = "No se pudo iniciar QR. Reinténtalo."
                        }
                    }
                }) { Text("Iniciar sesión con QR de Steam Guard") }
                if (storedSessionAvailable) {
                    OutlinedButton(onClick = {
                        actionError = null
                        scope.launch {
                            val resumed = withContext(Dispatchers.IO) {
                                SteamLiteEngine.resumeSavedSession(context)
                            }
                            if (!resumed) {
                                actionError = "No se pudo reanudar. " +
                                    "Es posible que el token ya no sea válido."
                            }
                        }
                    }) { Text("Reintentar sesión guardada") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            val cleared = withContext(Dispatchers.IO) {
                                SteamLiteEngine.logoutAndForget(context)
                            }
                            storedSessionAvailable = false
                            auth = SteamLiteAuthState()
                            actionError = if (cleared) null
                                else "No se pudo borrar la credencial del dispositivo."
                        }
                    }) { Text("Borrar credencial guardada") }
                }
            } else {
                if (auth.phase == "disconnected" && storedSessionAvailable &&
                    cdnPilot.phase !in setOf(
                        "connecting", "checking_license", "fetching_manifest", "downloading",
                    ) &&
                    depotSnapshot.phase !in setOf("connecting", "querying_pics")
                ) {
                    OutlinedButton(onClick = {
                        actionError = null
                        scope.launch {
                            val resumed = withContext(Dispatchers.IO) {
                                SteamLiteEngine.resumeSavedSession(context)
                            }
                            if (!resumed) {
                                actionError = "No se pudo reconectar con la credencial guardada."
                            }
                        }
                    }) {
                        Text(
                            if (depotSnapshot.phase == "ready")
                                "Reconectar CM sin QR (reinicia consulta)"
                            else "Reconectar sin QR"
                        )
                    }
                }
                if (auth.phase == "ready" || auth.phase == "library_unavailable" ||
                    auth.phase == "disconnected"
                ) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            val cleared = withContext(Dispatchers.IO) {
                                SteamLiteEngine.logoutAndForget(context)
                            }
                            auth = SteamLiteAuthState()
                            storedSessionAvailable = false
                            actionError = if (cleared) null
                                else "No se pudo borrar el token cifrado. Comprueba el almacén."
                        }
                    }) { Text("Cerrar sesión y borrar credencial") }
                } else {
                    OutlinedButton(onClick = {
                        SteamLiteEngine.cancelQrSession()
                        auth = SteamLiteAuthState()
                        actionError = null
                    }) { Text("Cancelar intento") }
                }
            }

            if (auth.phase != "idle") {
                Text(
                    when (auth.phase) {
                        "connecting" -> "Conectando con Steam..."
                        "restoring_session" -> "Reanudando sesión cifrada sin QR..."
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
            if (auth.phase == "ready") {
                Text(
                    if (auth.sessionSaved) {
                        "Sesión cifrada guardada. En próximas pruebas no necesitarás QR " +
                            "mientras Steam mantenga válido el token."
                    } else {
                        "No se pudo guardar la sesión. Revisa Android Keystore " +
                            "antes de cerrar la aplicación."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            auth.ownedCount?.let { Text("Juegos reportados: $it") }
            if (auth.games.isNotEmpty()) {
                Text(
                    "Biblioteca consultada: ${auth.games.size} juegos visibles. " +
                        "Selecciona uno más abajo para ver sus depots e instalaciones.",
                    style = MaterialTheme.typography.bodySmall,
                )
                auth.ownedCount?.let { owned ->
                    if (owned > auth.games.size) {
                        Text(
                            "Esta vista presenta resultados parciales; la paginación está pendiente.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if ((auth.phase == "ready" || auth.phase == "disconnected") &&
                auth.games.isNotEmpty() &&
                (auth.phase == "ready" || depotSnapshot.appId != 0L ||
                    cdnPilot.appId != 0L)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Filled.CloudDownload,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text("Juegos y descargas", style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    "Elige un juego, revisa el contenido recomendado y descarga sus archivos. " +
                        "Después podrás verificarlo y añadirlo a la biblioteca.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Box {
                    OutlinedButton(
                        enabled = auth.phase == "ready" && !quickBusy,
                        onClick = { menuExpanded = true },
                    ) {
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
                                    if (quickBusy) return@DropdownMenuItem
                                    selectedGame = game
                                    selectedSizeBand = 0
                                    sizeBandMenuExpanded = false
                                    downloadPlan = null
                                    SteamLiteEngine.cancelDepotDiscovery()
                                    SteamLiteEngine.cancelCdnPilot()
                                    depotSnapshot = SteamLiteDepotSnapshot()
                                    cdnPilot = SteamLiteCdnPilotState()
                                    SteamLiteEngine.installationCancel()
                                    installation = SteamLiteInstallationState()
                                    selectedDepots = emptySet()
                                    plannedDepots = emptySet()
                                    proposedDepots = SteamLiteDepotSuggestion()
                                    pePreflight = SteamLitePePreflight()
                                    pePreflightAppId = 0L
                                    libraryRegisterResult = null
                                    menuExpanded = false
                                },
                            )
                        }
                    }
                }
                SteamLiteQuickInstallSection(
                    game = selectedGame,
                    language = preferredDepotLanguage,
                    onLanguageChange = { preferredDepotLanguage = it },
                    connected = auth.phase == "ready",
                    otherNativeJobRunning =
                        cdnPilot.phase in setOf(
                            "connecting", "checking_license", "fetching_manifest",
                            "checking_existing", "downloading",
                        ) || installation.phase in setOf("planning", "checking", "copying") ||
                        depotSnapshot.phase in setOf("connecting", "querying_pics"),
                    onBusyChange = { quickBusy = it },
                    onRegisterSteamGame = onRegisterSteamGame,
                )
                OutlinedButton(
                    enabled = !quickBusy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showManualInstall = !showManualInstall },
                ) {
                    Text(
                        if (showManualInstall) "Ocultar herramientas manuales"
                        else "Instalación manual y herramientas avanzadas"
                    )
                }
                if (showManualInstall && !quickBusy) {
                Button(
                    enabled = auth.phase == "ready" && selectedGame != null,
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
                ) { Text("1 · Comprobar requisitos iniciales") }
                downloadPlan?.let { plan ->
                    Text(
                        if (plan.status == "depot_discovery_pending") {
                            "Revisión inicial correcta. Consulta los componentes para conocer " +
                                "su tamaño y comprobar el acceso. No se ha descargado nada."
                        } else {
                            if (showAdvancedTools) {
                                "Descarga no preparada: ${plan.errorCode ?: "UNKNOWN"}."
                            } else {
                                "No se pudo completar la comprobación inicial. " +
                                    "Comprueba el espacio libre y vuelve a intentarlo."
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (auth.phase == "ready" &&
                    downloadPlan?.status == "depot_discovery_pending" &&
                    downloadPlan?.appId == selectedGame?.appId
                ) {
                    OutlinedButton(onClick = {
                        val appId = selectedGame?.appId ?: return@OutlinedButton
                        scope.launch {
                            val started = withContext(Dispatchers.IO) {
                                SteamLiteEngine.startDepotDiscovery(context, appId)
                            }
                            if (!started) {
                                actionError = "No se pudo iniciar la consulta. " +
                                    "Comprueba que la sesión siga abierta."
                            } else {
                                actionError = null
                            }
                        }
                    }) { Text("2 · Consultar contenido del juego") }
                }
                if (depotSnapshot.phase != "idle" &&
                    depotSnapshot.appId == selectedGame?.appId
                ) {
                    Text(
                        when (depotSnapshot.phase) {
                            "connecting" -> "Conectando a Steam para consultar metadatos..."
                            "querying_pics" -> "Consultando depots de la rama pública..."
                            "ready" -> "Componentes encontrados: ${depotSnapshot.depots.size}"
                            "error" -> "La consulta falló: ${depotSnapshot.errorCode ?: "UNKNOWN"}"
                            else -> "Estado: ${depotSnapshot.phase}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (depotSnapshot.phase == "ready") {
                        Text(
                            "3 · Selecciona el contenido para Windows. " +
                                "La sugerencia es orientativa; revísala antes de continuar.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        androidx.compose.foundation.layout.Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    preferredDepotLanguage = "es"
                                    proposedDepots = SteamLiteDepotSuggestion()
                                },
                            ) { Text(if (preferredDepotLanguage == "es") "Español ✓" else "Español") }
                            OutlinedButton(
                                onClick = {
                                    preferredDepotLanguage = "en"
                                    proposedDepots = SteamLiteDepotSuggestion()
                                },
                            ) { Text(if (preferredDepotLanguage == "en") "Inglés ✓" else "Inglés") }
                        }
                        OutlinedButton(
                            enabled = !depotSnapshot.truncated &&
                                installation.phase !in setOf("planning", "checking", "copying"),
                            onClick = {
                                val appId = selectedGame?.appId ?: return@OutlinedButton
                                actionError = null
                                scope.launch {
                                    proposedDepots = withContext(Dispatchers.IO) {
                                        SteamLiteEngine.depotRecommendation(
                                            appId, preferredDepotLanguage,
                                        )
                                    }
                                }
                            },
                        ) { Text("Sugerir componentes Windows (64 bits)") }
                        if (proposedDepots.status != "idle") {
                            Text(
                                when (proposedDepots.status) {
                                    "proposed" -> if (showAdvancedTools) {
                                        "Steam sugiere ${proposedDepots.candidateDepotIds.size} componentes: " +
                                            "${proposedDepots.candidateDepotIds.joinToString()}. " +
                                            "Otros: ${proposedDepots.excludedDepotIds.joinToString().ifEmpty { "ninguno" }}."
                                    } else {
                                        "Se sugieren ${proposedDepots.candidateDepotIds.size} componentes. " +
                                            "Revisa la selección antes de descargar."
                                    }
                                    "truncated" -> "Consulta PICS truncada. No se propone una selección incompleta."
                                    "too_many_candidates" -> "Más de 12 candidatos; selecciona manualmente."
                                    "no_candidates" -> "Ningún candidato cumple el filtro Windows x64/idioma."
                                    else -> "Propuesta no disponible: ${proposedDepots.status}."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (proposedDepots.status == "proposed" &&
                                proposedDepots.appId == selectedGame?.appId &&
                                proposedDepots.candidateDepotIds.isNotEmpty() &&
                                proposedDepots.candidateDepotIds.all { id ->
                                    depotSnapshot.depots.any { depot -> depot.depotId == id }
                                }
                            ) {
                                Button(
                                    enabled = installation.phase !in setOf(
                                        "planning", "checking", "copying"
                                    ),
                                    onClick = {
                                        // The suggestion does not download or copy any file.
                                        // Applying it only marks checkboxes for manual review.
                                        selectedDepots = proposedDepots.candidateDepotIds.toSet()
                                        plannedDepots = emptySet()
                                    },
                                ) { Text("Seleccionar componentes sugeridos") }
                            }
                        }
                        depotSnapshot.depots.take(12).forEach { depot ->
                            val size = depot.installedSizeBytes?.let {
                                "${it / 1024 / 1024} MiB"
                            } ?: "desconocido"
                            androidx.compose.foundation.layout.Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = depot.depotId in selectedDepots,
                                    onCheckedChange = { checked ->
                                        selectedDepots = if (checked)
                                            selectedDepots + depot.depotId
                                        else selectedDepots - depot.depotId
                                    },
                                    enabled = installation.phase !in setOf(
                                        "planning", "checking", "copying"
                                    ),
                                )
                                Text(
                                    if (showAdvancedTools) {
                                        "Depot ${depot.depotId}: ${depot.name ?: "Contenido general"} " +
                                            "($size; SO: ${depot.osList.joinToString().ifBlank { "general" }}; " +
                                            "arquitectura: ${depot.architecture ?: "general"}; " +
                                            "idioma: ${depot.language ?: "general"})"
                                    } else {
                                        "${depot.name?.takeIf { it.isNotBlank() } ?: "Contenido ${depot.depotId}"}" +
                                            " · $size"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        val installing = installation.phase in setOf(
                            "planning", "checking", "copying"
                        )
                        val transferring = cdnPilot.phase in setOf(
                            "connecting", "checking_license", "fetching_manifest",
                            "checking_existing", "downloading",
                        ) || installing
                        if (selectedDepots.isEmpty()) {
                            Text(
                                "Selecciona al menos un componente para continuar.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (!transferring && auth.phase in setOf("ready", "disconnected")) {
                            depotSnapshot.depots.take(12)
                                .filter { it.depotId in selectedDepots }
                                .forEach { depot ->
                                    val component = depot.name?.takeIf { it.isNotBlank() }
                                        ?: "Componente ${depot.depotId}"
                                    OutlinedButton(
                                        onClick = {
                                            val appId = selectedGame?.appId ?: return@OutlinedButton
                                            actionError = null
                                            scope.launch {
                                                val accepted = withContext(Dispatchers.IO) {
                                                    SteamLiteEngine.depotManagerBegin(
                                                        context, appId, depot.depotId, execute = false
                                                    )
                                                }
                                                if (!accepted) {
                                                    actionError = "No se pudo preparar el plan del depot. " +
                                                        "Comprueba la sesión, PICS y el espacio libre."
                                                }
                                            }
                                        },
                                    ) {
                                        Text("Preparar descarga: $component")
                                    }
                                    if (cdnPilot.mode == "depot_plan" &&
                                        cdnPilot.phase == "planned" &&
                                        cdnPilot.appId == selectedGame?.appId &&
                                        cdnPilot.depotId == depot.depotId &&
                                        cdnPilot.depotTotalFiles > 0 &&
                                        cdnPilot.depotExistingFiles < cdnPilot.depotTotalFiles
                                    ) {
                                        Button(onClick = {
                                            val appId = selectedGame?.appId ?: return@Button
                                            actionError = null
                                            scope.launch {
                                                val accepted = withContext(Dispatchers.IO) {
                                                    SteamLiteEngine.depotManagerBegin(
                                                        context, appId, depot.depotId, execute = true
                                                    )
                                                }
                                                if (!accepted) {
                                                    actionError = "La autorización o el plan ha cambiado. " +
                                                        "Vuelve a preparar el plan."
                                                }
                                            }
                                        }) {
                                            Text(
                                                "Descargar archivos pendientes de $component"
                                            )
                                        }
                                    }
                                }
                        }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showAdvancedTools = !showAdvancedTools },
                        ) {
                            Text(
                                if (showAdvancedTools) "Ocultar herramientas avanzadas"
                                else "Herramientas avanzadas y diagnóstico"
                            )
                        }
                        if (showAdvancedTools && BuildConfig.DEBUG) {
                        Text(
                            "Prueba real de Steam CDN: un archivo de hasta 8 MiB, " +
                                "o lote explícito de hasta 5 archivos y 16 MiB. " +
                                "Una transferencia simultánea, con SHA-1 y tamaño verificados. " +
                                "Se guarda solo en el almacenamiento privado de AndroidPC. " +
                                "Si el CM principal se desconectó, Rust verificará " +
                                "la autorización con la conexión independiente. No instala el juego.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Selecciona un rango. Los límites superiores de 256 KiB y 1 MiB " +
                                "son exclusivos; 8 MiB está incluido. Si no hay archivos " +
                                "elegibles, no se descargará ninguno.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Box {
                            OutlinedButton(
                                enabled = !transferring,
                                onClick = { sizeBandMenuExpanded = true },
                            ) {
                                Text("Tamaño: ${sizeBandLabels[selectedSizeBand]}")
                            }
                            DropdownMenu(
                                expanded = sizeBandMenuExpanded,
                                onDismissRequest = { sizeBandMenuExpanded = false },
                            ) {
                                sizeBandLabels.forEachIndexed { index, label ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            selectedSizeBand = index
                                            sizeBandMenuExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                        Text(
                            "Gestor de depot: prepara primero el plan completo sin descargar. " +
                                "Después podrás autorizar la descarga. Pausar conserva archivos " +
                                "verificados; para continuar debes preparar otro plan.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        // A PICS result is scoped to an authenticated
                        // generation. Rust will reject stale generations and
                        // demand a fresh Steamroom login + depot permission.
                        if (!transferring &&
                            auth.phase in setOf("ready", "disconnected")
                        ) {
                            depotSnapshot.depots.take(4).forEach { depot ->
                                val noPending = cdnPilot.mode == "pilot" &&
                                    cdnPilot.phase == "all_verified" &&
                                    cdnPilot.appId == selectedGame?.appId &&
                                    cdnPilot.depotId == depot.depotId &&
                                    cdnPilot.sizeBand == selectedSizeBand
                                listOf(1, 5).forEach { fileLimit ->
                                    OutlinedButton(
                                        enabled = !noPending,
                                        onClick = {
                                            val appId = selectedGame?.appId ?: return@OutlinedButton
                                            actionError = null
                                            scope.launch {
                                                val accepted = withContext(Dispatchers.IO) {
                                                    SteamLiteEngine.startCdnPilot(
                                                        context, appId, depot.depotId,
                                                        selectedSizeBand, fileLimit,
                                                    )
                                                }
                                                if (!accepted) {
                                                    actionError = "No se pudo iniciar la prueba CDN. " +
                                                        "Comprueba la sesión, PICS y el espacio libre. " +
                                                        "Para lotes se requieren al menos 272 MiB libres."
                                                }
                                            }
                                        },
                                    ) {
                                        Text(
                                            when {
                                                noPending -> "Sin más archivos elegibles en depot ${depot.depotId}"
                                                fileLimit == 1 ->
                                                    "Descargar siguiente archivo de prueba del depot ${depot.depotId}"
                                                else ->
                                                    "Descargar lote de prueba: hasta 5 archivos / 16 MiB"
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        }
                        if (auth.phase in setOf("ready", "disconnected") &&
                            selectedDepots.isNotEmpty()
                        ) {
                            OutlinedButton(
                                enabled = !transferring && !depotSnapshot.truncated,
                                onClick = {
                                    val appId = selectedGame?.appId ?: return@OutlinedButton
                                    val chosen = selectedDepots.toList().sorted()
                                    actionError = null
                                    scope.launch {
                                        val accepted = withContext(Dispatchers.IO) {
                                            SteamLiteEngine.installationBegin(
                                                context, appId, chosen, execute = false,
                                            )
                                        }
                                        if (accepted) {
                                            plannedDepots = chosen.toSet()
                                        } else {
                                            actionError = "No pudo iniciarse el plan de instalación. " +
                                                "Comprueba la sesión y la selección."
                                        }
                                    }
                                },
                            ) {
                                Text("4 · Verificar instalación seleccionada")
                            }
                            if (installation.phase == "planned" &&
                                installation.appId == selectedGame?.appId &&
                                plannedDepots == selectedDepots &&
                                selectedDepots.isNotEmpty()
                            ) {
                                Button(
                                    enabled = !transferring,
                                    onClick = {
                                        val appId = selectedGame?.appId ?: return@Button
                                        val chosen = selectedDepots.toList().sorted()
                                        actionError = null
                                        scope.launch {
                                            val accepted = withContext(Dispatchers.IO) {
                                                SteamLiteEngine.installationBegin(
                                                    context, appId, chosen, execute = true,
                                                )
                                            }
                                            if (!accepted) {
                                                actionError = "Plan vencido o depots cambiados. " +
                                                    "Verifica la instalación de nuevo."
                                            }
                                        }
                                    },
                                ) {
                                    Text(
                                        "Preparar instalación: " +
                                            "${installation.bytesTotal / (1024 * 1024)} MiB"
                                    )
                                }
                            }
                        }
                        if (installation.appId == selectedGame?.appId &&
                            installation.phase != "idle"
                        ) {
                            val message = when (installation.phase) {
                                "planning" -> "Verificando recibos y archivos locales de los depots..."
                                "checking" -> "Revalidando fuentes para ensamblar..."
                                "planned" -> "Archivos comprobados. Puedes preparar la instalación sin volver a descargarlos."
                                "existing_verified" -> "Instalación existente revalidada y registrada sin copiar archivos."
                                "copying" -> "Copiando archivos verificados al directorio privado..."
                                "assembled" -> "Instalación preparada. Ya puedes añadir el juego a tu biblioteca."
                                "cancelled" -> "Ensamblado cancelado; no se publicó una instalación."
                                "error" -> if (showAdvancedTools) {
                                    "Instalación detenida: ${installation.errorCode ?: "UNKNOWN"}"
                                } else {
                                    when (installation.errorCode) {
                                        "INSTALL_LOW_STORAGE" -> "No hay suficiente espacio para instalar."
                                        "INSTALL_MANIFEST_CHANGED" ->
                                            "Steam actualizó el contenido. Consulta los componentes de nuevo."
                                        "RECEIPT_MISSING" ->
                                            "Faltan archivos del juego. Prepara la descarga de los componentes."
                                        "INSTALL_EXISTING_FILE_MISMATCH" ->
                                            "La copia guardada no coincide con los archivos verificados."
                                        else -> "No se pudo preparar la instalación. " +
                                            "Revisa la descarga y vuelve a verificar."
                                    }
                                }
                                else -> "Instalación: ${installation.phase}"
                            }
                            Text(message, style = MaterialTheme.typography.bodySmall)
                            if (installation.phase == "copying" && installation.bytesTotal > 0) {
                                val progress = (
                                    (installation.bytesCopied + installation.bytesReused).toFloat() /
                                        installation.bytesTotal.toFloat()
                                ).coerceIn(0f, 1f)
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Text(
                                if (showAdvancedTools) {
                                    "Depots comprobados: ${installation.verifiedDepots} / " +
                                        "${installation.selectedDepots}. Archivos únicos: " +
                                        "${installation.totalFiles}; compartidos: " +
                                        "${installation.duplicateFiles}."
                                } else {
                                    "Archivos de la instalación: ${installation.totalFiles}. " +
                                        "Componentes verificados: ${installation.verifiedDepots} " +
                                        "de ${installation.selectedDepots}."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (installation.phase in setOf(
                                "existing_verified", "copying", "assembled"
                            )) {
                                Text(
                                    if (installation.phase == "existing_verified") {
                                        "Instalación comprobada: ${installation.totalFiles} archivos " +
                                            "(${installation.bytesTotal / (1024 * 1024)} MiB). " +
                                            "No fue necesario copiar archivos."
                                    } else {
                                        "Avance de instalación: " +
                                            "${(installation.bytesCopied + installation.bytesReused) / (1024 * 1024)} " +
                                            "de ${installation.bytesTotal / (1024 * 1024)} MiB."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (installation.phase in setOf("existing_verified", "assembled") &&
                                installation.executableCount > 0 &&
                                installation.appId == selectedGame?.appId
                            ) {
                                Button(
                                    enabled = !libraryRegistering,
                                    onClick = {
                                        val game = selectedGame ?: return@Button
                                        libraryRegistering = true
                                        libraryRegisterResult = null
                                        scope.launch {
                                            try {
                                                libraryRegisterResult = withContext(Dispatchers.IO) {
                                                    onRegisterSteamGame(game.appId, game.name)
                                                }
                                            } catch (error: Exception) {
                                                libraryRegisterResult = "No se pudo registrar: ${error.message}"
                                            } finally {
                                                libraryRegistering = false
                                            }
                                        }
                                    },
                                ) { Text("5 · Añadir a la biblioteca AndroidPC") }
                                Text(
                                    "El registro no descarga ni copia archivos. " +
                                        "Para iniciar desde la biblioteca se exigirá una " +
                                        "verificación vigente en esta sesión.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                libraryRegisterResult?.let { result ->
                                    Text(result, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (showAdvancedTools && installation.executableCount > 0) {
                                Text(
                                    "Diagnóstico PE sin ejecutar: ${installation.executableCount} archivos .exe. " +
                                        "Esto no verifica Wine, Box64, GPU, DRM ni compatibilidad.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                installation.executables.forEach { exe ->
                                    Text(
                                        "${exe.path} · CPU: ${exe.machine} · formato: ${exe.format}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (installation.phase in setOf(
                                        "existing_verified", "assembled"
                                    )) {
                                        OutlinedButton(
                                            enabled = !peChecking,
                                            onClick = {
                                                val appId = selectedGame?.appId
                                                    ?: return@OutlinedButton
                                                val exePath = exe.path
                                                peChecking = true
                                                scope.launch {
                                                    pePreflight = withContext(Dispatchers.IO) {
                                                        SteamLiteEngine.runtimePePreflight(
                                                            context, appId, exePath
                                                        )
                                                    }
                                                    pePreflightAppId = appId
                                                    peChecking = false
                                                }
                                            },
                                        ) {
                                            Text("Inspeccionar DLL y subsistema: ${exe.path}")
                                        }
                                    }
                                }
                                if (pePreflight.status != "not_checked" &&
                                    pePreflightAppId == selectedGame?.appId &&
                                    installation.phase in setOf("existing_verified", "assembled")
                                ) {
                                    Text(
                                        "Inspección PE: ${pePreflight.path}; estado: " +
                                            "${pePreflight.status}; subsistema: " +
                                            "${pePreflight.subsystem}; importaciones: " +
                                            "${pePreflight.importsStatus}.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        if (pePreflight.importedDlls.isEmpty())
                                            "No se identificaron DLL estáticas con este análisis. " +
                                                "No implica ausencia de dependencias dinámicas."
                                        else "DLL importadas (no significa que falten): " +
                                            pePreflight.importedDlls.take(24).joinToString(", ") +
                                            (if (pePreflight.importsTruncated ||
                                                pePreflight.importedDlls.size > 24)
                                                " (lista parcial)" else ""),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        "No se analizan importaciones diferidas, LoadLibrary, " +
                                            "controladores, DRM o anti-cheat.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            if (showAdvancedTools &&
                                installation.phase in setOf("existing_verified", "assembled")
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        deviceReadiness = SteamLiteEngine.deviceReadiness(context)
                                    },
                                ) {
                                    Text("Diagnosticar Android ARM64, RAM y APIs gráficas")
                                }
                                deviceReadiness?.let { device ->
                                    Text(
                                        "Android API ${device.androidApi}; ABIs: " +
                                            device.supportedAbis.joinToString() + "; " +
                                            "${device.cpuCount} procesadores lógicos visibles.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        "RAM visible para Android: " +
                                            "${device.kernelVisibleRamBytes / (1024 * 1024)} MiB; " +
                                            "RAM disponible estimada: " +
                                            "${device.availableRamBytes / (1024 * 1024)} MiB; " +
                                            "memoria baja: ${device.lowMemory}.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        "OpenGL ES declarado: ${device.glEsMajor}.${device.glEsMinor}; " +
                                            "Vulkan feature (código de versión bruto): " +
                                            (device.vulkanDeclaredVersion?.let {
                                                "0x" + Integer.toHexString(it)
                                            } ?: "no declarada") + ".",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        "Wine y Box64 no están integrados en Steam Lite. " +
                                            "Estos datos no demuestran soporte de drivers, " +
                                            "Vulkan utilizable ni ejecución Windows.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            if (showAdvancedTools &&
                                installation.errorCode == "RECEIPT_MISSING"
                            ) {
                                Text(
                                    "Para cada depot, vuelve a pulsar Preparar plan del depot " +
                                        "con la versión 0.6.9. Un depot 100 % verificado " +
                                        "generará su índice local sin descargar archivos.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (installing) {
                                OutlinedButton(onClick = {
                                    SteamLiteEngine.installationCancel()
                                }) { Text("Cancelar verificación o copia de instalación") }
                            }
                            if (showAdvancedTools && installation.phase == "assembled") {
                                Text(
                                    "Ubicación: steam-lite-installations/${installation.appId}/public-windows.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        val currentRecord = installationCatalog.records.firstOrNull { record ->
                            record.appId == selectedGame?.appId
                        }
                        if (currentRecord != null) {
                            Text(
                                if (showAdvancedTools) {
                                    "Registro local: AppID ${currentRecord.appId}; " +
                                        "${currentRecord.depots.size} depots; " +
                                        "${currentRecord.files} archivos; ${currentRecord.bytes} bytes."
                                } else {
                                    "Instalación guardada. Verifícala antes de jugar " +
                                        "si has reiniciado AndroidPC."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (cdnPilot.appId == selectedGame?.appId &&
                            cdnPilot.phase != "idle"
                        ) {
                            val description = when (cdnPilot.phase) {
                                "connecting" -> "Conectando con Steam CDN..."
                                "checking_license" -> "Verificando autorización del depot..."
                                "fetching_manifest" -> "Obteniendo manifiesto autorizado..."
                                "checking_existing" -> "Comprobando integridad de archivos anteriores..."
                                "planned" -> if (cdnPilot.depotExistingFiles == cdnPilot.depotTotalFiles &&
                                    cdnPilot.depotTotalFiles > 0)
                                    "Todos los archivos regulares del plan ya están verificados."
                                else "Plan del depot preparado. No se ha descargado ningún archivo nuevo."
                                "paused" -> "Gestor pausado. Los archivos verificados permanecen guardados."
                                "depot_files_complete" -> "Todos los archivos regulares compatibles están verificados. Esto no demuestra que el juego pueda ejecutarse."
                                "all_verified" -> "Todos los archivos elegibles de este rango ya están verificados."
                                "downloading" -> "Transfiriendo y verificando fragmentos..."
                                "completed" -> if (cdnPilot.maxFiles > 1)
                                    "Lote CDN completado; cada archivo publicado se verificó individualmente."
                                else "Archivo real descargado y verificado correctamente."
                                "cancelled" -> "Transferencia cancelada."
                                "error" -> if (showAdvancedTools) {
                                    "Error de descarga: ${cdnPilot.errorCode ?: "UNKNOWN"}"
                                } else {
                                    "No se pudo completar la descarga. " +
                                        "Comprueba tu sesión y vuelve a preparar el plan."
                                }
                                else -> "Estado: ${cdnPilot.phase}"
                            }
                            Text(description, style = MaterialTheme.typography.bodySmall)
                            if (showAdvancedTools && cdnPilot.mode == "pilot") {
                                Text(
                                    "Rango de esta prueba: ${sizeBandLabels.getOrElse(cdnPilot.sizeBand) { "Desconocido" }}.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            } else if (cdnPilot.mode != "pilot") {
                                Text(
                                    if (showAdvancedTools) {
                                        "Depot: ${cdnPilot.depotExistingFiles + cdnPilot.depotDownloadedFiles} " +
                                            "/ ${cdnPilot.depotTotalFiles} archivos. " +
                                            "${cdnPilot.depotExistingBytes + cdnPilot.depotDownloadedBytes} " +
                                            "/ ${cdnPilot.depotTotalBytes} bytes; " +
                                            "${cdnPilot.depotPendingBytes} bytes pendientes."
                                    } else {
                                        "Archivos comprobados: " +
                                            "${cdnPilot.depotExistingFiles + cdnPilot.depotDownloadedFiles} " +
                                            "de ${cdnPilot.depotTotalFiles}."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (cdnPilot.phase == "paused" || cdnPilot.phase == "error") {
                                    Text(
                                        "Para continuar, pulsa Preparar plan: Rust volverá a verificar " +
                                            "los archivos ya publicados antes de autorizar otra descarga.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            if (cdnPilot.errorCode == "NO_ELIGIBLE_FILE_IN_RANGE") {
                                Text(
                                    "El manifiesto no contiene archivos seguros dentro del rango seleccionado. " +
                                        "Puedes elegir otro rango, sin descargar nada.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (showAdvancedTools && cdnPilot.mode == "pilot" && cdnPilot.maxFiles > 1) {
                                Text(
                                    "Lote: ${cdnPilot.completedFiles} / ${cdnPilot.plannedFiles} archivos completados. " +
                                        "${cdnPilot.batchVerifiedBytes} / ${cdnPilot.batchTotalBytes} bytes procesados " +
                                        "y comprobados por fragmento.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (showAdvancedTools && cdnPilot.mode == "pilot" && cdnPilot.skippedVerifiedFiles > 0) {
                                Text(
                                    "Archivos existentes verificados: ${cdnPilot.skippedVerifiedFiles} (SHA-1 y tamaño).",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (showAdvancedTools && cdnPilot.fileName != null) {
                                Text(
                                    "Archivo: ${cdnPilot.fileName} · " +
                                        "${cdnPilot.verifiedBytes} / ${cdnPilot.totalBytes} bytes verificados",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (transferring) {
                                if (cdnPilot.mode == "depot_download") {
                                    OutlinedButton(onClick = {
                                        SteamLiteEngine.pauseDepotManager()
                                        cdnPilot = cdnPilot.copy(phase = "paused")
                                    }) {
                                        Text("Pausar descarga")
                                    }
                                } else {
                                    OutlinedButton(onClick = {
                                        SteamLiteEngine.cancelCdnPilot()
                                        cdnPilot = SteamLiteCdnPilotState()
                                    }) {
                                        Text(
                                            if (cdnPilot.maxFiles > 1) "Cancelar lote de prueba"
                                            else "Cancelar operación de prueba"
                                        )
                                    }
                                }
                            }
                        }
                        if (depotSnapshot.truncated || depotSnapshot.depots.size > 12) {
                            Text(
                                "Vista limitada. Falta verificar el acceso a cada depot.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                } // Herramientas manuales opcionales
            }
            auth.errorCode?.let { code ->
                val cdnActive = cdnPilot.phase in setOf(
                    "connecting", "checking_license", "fetching_manifest",
                    "checking_existing", "downloading",
                )
                if (showAdvancedTools || code != "CM_DISCONNECTED") {
                    Text(
                        if (code == "CM_DISCONNECTED" && cdnActive) {
                            "La conexión CM principal se interrumpió. " +
                                "La descarga autorizada puede continuar por otra conexión."
                        } else if (showAdvancedTools) {
                            "Diagnóstico Steam CM: $code."
                        } else {
                            "No se pudo completar la conexión con Steam. " +
                                "Revisa tu sesión y vuelve a intentarlo."
                        },
                        color = if (cdnActive) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (showAdvancedTools) {
                Text(
                    "Las credenciales se guardan cifradas en el almacenamiento privado. " +
                        "Una interrupción de Steam CM no implica necesariamente " +
                        "que el trabajador CDN haya perdido su autorización.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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

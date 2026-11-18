package com.harvey.pcruntimeparaandroid.ui.steam

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.harvey.pcruntimeparaandroid.data.steam.SteamClientManager
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteEngine
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteProbe
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Steam Lite is the primary installation flow. The original Windows Steam
 * client stays available under optional advanced tools, using AndroidPC's
 * existing Wine/Box64 runtime. This layout does not change native workers.
 */
@Composable
fun SteamScreen(
    manager: SteamClientManager,
    runtimeReady: Boolean,
    onPrepareRuntime: () -> Unit,
    onRepairHttps: suspend ((String) -> Unit) -> Int,
    onLaunch: (File, String, List<String>) -> Unit,
    onRegisterSteamGame: suspend (Long, String) -> String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloaded by remember(manager) { mutableStateOf(manager.hasDownloadedInstaller()) }
    var steamExe by remember(manager) { mutableStateOf(manager.installedClient()) }
    var downloading by remember { mutableStateOf(false) }
    var progressBytes by remember { mutableLongStateOf(0L) }
    var progressTotal by remember { mutableLongStateOf(-1L) }
    var message by remember { mutableStateOf<String?>(null) }
    var repairingHttps by remember { mutableStateOf(false) }
    var repairLog by remember { mutableStateOf<String?>(null) }
    var rustProbe by remember { mutableStateOf<SteamLiteProbe?>(null) }
    var showNativeDiagnostics by remember { mutableStateOf(false) }
    var showClassicTools by remember { mutableStateOf(false) }

    fun refresh() {
        downloaded = manager.hasDownloadedInstaller()
        steamExe = manager.installedClient()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
            }
            Surface(
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudDownload,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Conectar con Steam", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Función independiente de AndroidPC",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showClassicTools) {
                IconButton(onClick = { refresh() }) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = "Buscar cliente Steam para Windows",
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        Icons.Filled.Download,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text("Steam Lite · Biblioteca", style = MaterialTheme.typography.titleLarge)
                }
                Text(
                    "Tus juegos de Steam y AndroidPC, juntos en una sola biblioteca. " +
                        "Consulta tus títulos, descarga los archivos autorizados " +
                        "y ejecútalos con el runtime Wine/Box64 de AndroidPC.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        if (runtimeReady) "Runtime Windows de AndroidPC: listo"
                        else "Runtime Windows no preparado; las descargas Steam Lite siguen disponibles",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        SteamLegalNotice()
        SteamLiteAuthenticationCard(onRegisterSteamGame = onRegisterSteamGame)

        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = { showNativeDiagnostics = !showNativeDiagnostics },
        ) {
            Icon(Icons.Filled.Tune, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (showNativeDiagnostics) "Ocultar diagnóstico de Steam Lite"
                 else "Diagnóstico del motor Steam Lite")
        }
        if (showNativeDiagnostics) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Diagnóstico nativo", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Comprueba la biblioteca Rust integrada sin iniciar descargas " +
                            "ni ejecutar juegos.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { rustProbe = SteamLiteEngine.probe() }) {
                        Text("Verificar motor nativo")
                    }
                    rustProbe?.let { result ->
                        Text(
                            result.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (result.available) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = { showClassicTools = !showClassicTools },
        ) {
            Icon(Icons.Filled.Computer, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (showClassicTools) "Ocultar cliente Steam para Windows"
                 else "Cliente Steam para Windows y herramientas")
        }
        if (showClassicTools) {
            Text(
                "Ruta alternativa: instalador y cliente oficial de Steam para Windows " +
                    "sobre Wine/Box64. No es necesario para las descargas de Steam Lite.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

        if (!runtimeReady) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Primero prepara Wine y Box64", style = MaterialTheme.typography.titleMedium)
                    Text("El cliente de Steam necesita que el kit de ejecución esté instalado.")
                    Button(onClick = onPrepareRuntime) { Text("Preparar runtime") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Reparación HTTPS para Steam", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Si Steam falla al descargar su actualización (http error 0), " +
                        "comprueba las dependencias de Ubuntu. La reparación instala " +
                        "GnuTLS x86-64 y certificados CA oficiales sin borrar Steam, " +
                        "el prefijo Wine ni tus juegos.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (repairingHttps) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                OutlinedButton(
                    enabled = runtimeReady && !repairingHttps && !downloading,
                    onClick = {
                        repairingHttps = true
                        repairLog = "Preparando reparación HTTPS…"
                        message = null
                        scope.launch {
                            try {
                                val code = onRepairHttps { line ->
                                    repairLog = line
                                }
                                message = if (code == 0) {
                                    "Dependencias HTTPS verificadas. Cierra Steam si está abierto " +
                                        "y vuelve a probar su actualización."
                                } else {
                                    "La reparación terminó con código $code. " +
                                        "Revisa la última línea de diagnóstico."
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                message = "Error al reparar HTTPS: ${error.message}"
                            } finally {
                                repairingHttps = false
                            }
                        }
                    },
                ) { Text(if (repairingHttps) "Reparando…" else "Reparar HTTPS de Steam") }
                repairLog?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1 · Instalador original de Valve", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (downloaded) "SteamSetup.exe descargado."
                    else "SteamSetup.exe todavía no se ha descargado.",
                )
                if (downloading) {
                    if (progressTotal > 0L) {
                        LinearProgressIndicator(
                            progress = { (progressBytes.toFloat() / progressTotal).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Text(
                        if (progressTotal > 0L) "${progressBytes / 1024} de ${progressTotal / 1024} KiB"
                        else "${progressBytes / 1024} KiB descargados",
                    )
                }
                Button(
                    enabled = !downloading && !repairingHttps,
                    onClick = {
                        downloading = true
                        message = null
                        progressBytes = 0L
                        progressTotal = -1L
                        scope.launch {
                            try {
                                manager.downloadInstaller { done, total ->
                                    progressBytes = done
                                    progressTotal = total
                                }
                                refresh()
                                message = "Instalador descargado. Puedes ejecutarlo con Wine."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                message = "Error de descarga: ${error.message}"
                            } finally {
                                downloading = false
                            }
                        }
                    },
                ) { Text(if (downloaded) "Volver a descargar desde Valve" else "Descargar Steam original") }

                if (downloaded) {
                    OutlinedButton(
                        enabled = runtimeReady && !downloading && !repairingHttps,
                        onClick = { onLaunch(manager.installerFile, "Instalador de Steam", emptyList()) },
                    ) { Text("Ejecutar instalador con Wine") }
                }

                OutlinedButton(onClick = {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(SteamClientManager.OFFICIAL_PAGE)),
                    )
                }) { Text("Página oficial de Steam") }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("2 · Cliente de Steam", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (steamExe != null) "Se encontró Steam.exe en el prefijo Wine."
                    else "Steam.exe aún no se detecta en las ubicaciones habituales.",
                )
                Button(
                    enabled = runtimeReady && !repairingHttps && steamExe?.isFile == true,
                    onClick = {
                        steamExe?.takeIf { it.isFile }?.let { onLaunch(it, "Steam", emptyList()) }
                    },
                ) { Text("Abrir Steam y acceder a mi biblioteca") }
                OutlinedButton(
                    enabled = runtimeReady && !repairingHttps && steamExe?.isFile == true,
                    onClick = {
                        steamExe?.takeIf { it.isFile }?.let { file ->
                            onLaunch(
                                file,
                                "Steam (CEF sin aceleración GPU)",
                                listOf("-cef-disable-gpu", "-cef-disable-gpu-compositing"),
                            )
                        }
                    },
                ) { Text("Probar Steam sin aceleración GPU de CEF") }
                Text(
                    "Prueba opcional y reversible para la pantalla negra o los problemas " +
                        "de aceleración de la interfaz web de Steam. " +
                        "Puede aumentar el uso de CPU y NO garantiza reducir RAM. " +
                        "No desactiva steamwebhelper ni borra datos.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Cuando termine la instalación, vuelve a esta pantalla y pulsa " +
                        "Actualizar. Inicia sesión directamente dentro de Steam; " +
                        "AndroidPC nunca solicita ni guarda tu contraseña.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        Text(
            "La descarga de juegos y su ejecución dependen del cliente de Valve, " +
                "de la compatibilidad Wine/Box64 y de los requisitos de cada título. " +
                "Algunos juegos con DRM o antitrampas pueden no funcionar. " +
                "No se incluyen archivos de Steam en el APK.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        }
    }
}

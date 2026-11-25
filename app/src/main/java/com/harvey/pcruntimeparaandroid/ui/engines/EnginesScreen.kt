package com.harvey.pcruntimeparaandroid.ui.engines

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.WineBar
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.engine.CompatibilityStatus
import com.harvey.pcruntimeparaandroid.data.engine.EngineCompatibility
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.engine.EngineRelease
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitRelease
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent
import com.harvey.pcruntimeparaandroid.data.runtime.WineStatus
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnginesScreen(
    onBack: (() -> Unit)? = null,
    viewModel: EnginesViewModel = viewModel(factory = EnginesViewModel.Factory),
) {
    val ui by viewModel.ui.collectAsState()
    val installs by viewModel.installs.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val detecting by viewModel.detecting.collectAsState()
    val plan by viewModel.plan.collectAsState()
    val runtime by viewModel.runtime.collectAsState()
    val runtimeBusy by viewModel.runtimeBusy.collectAsState()
    val runtimeKitInstall by viewModel.runtimeKitInstall.collectAsState()
    val runtimeAuto by viewModel.runtimeAuto.collectAsState()
    val gpuTools by viewModel.gpuTools.collectAsState()
    val nativeGpu by viewModel.nativeGpu.collectAsState()
    val panvk by viewModel.panvk.collectAsState()
    val advice by viewModel.advice.collectAsState()
    var uninstallTarget by remember { mutableStateOf<Pair<EngineKind, String>?>(null) }
    var panvkConfirmation by remember { mutableStateOf<Boolean?>(null) }
    val panvkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importPanvk(uri)
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TgSubTopBar("Motores y descargas", onBack = onBack, actions = {
                IconButton(onClick = viewModel::refreshDevice, enabled = !detecting) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Redetectar dispositivo")
                }
            })
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                DeviceCard(
                    profile = profile,
                    detecting = detecting,
                    plan = plan,
                    onCancelPlan = viewModel::cancelPlan,
                )
            }
            item {
                RuntimeGuideCard(
                    runtime = runtime,
                    busy = runtimeBusy,
                    components = listOf(
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.ROOTFS,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.PROOT,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.KIT,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.BOX86,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.WINE_BIN,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.WINE_LIB,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.WINE_I386,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.HANGOVER,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.HANGOVER_FEX,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.FEX,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.FEXROOTFS,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.BOX64_WINLATOR,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.WL_ROOTFS,
                        com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent.WINE_ANDROID,
                    ).mapNotNull { viewModel.runtimeComponent(it) },
                    kitInstall = runtimeKitInstall,
                    auto = runtimeAuto,
                    gpuTools = gpuTools,
                    nativeGpu = nativeGpu,
                    panvk = panvk,
                    installedVersion = viewModel::installedComponentVersion,
                    onRefresh = viewModel::refreshRuntime,
                    onDownload = viewModel::installRuntimeComponent,
                    onCancel = viewModel::cancelRuntimeComponent,
                    onDismissError = viewModel::dismissRuntimeComponentError,
                    onConfigureAutomatically = viewModel::configureRuntimeAutomatically,
                    onCancelAuto = viewModel::cancelRuntimeAuto,
                    onPrepareRootfs = viewModel::prepareRootfs,
                    onTestWine = viewModel::testWine,
                    onPrepareGpuTools = viewModel::prepareGpuTools,
                    onProbeNativeGpu = viewModel::probeNativeGpu,
                    onImportPanvk = { panvkPicker.launch(arrayOf("*/*")) },
                    onTestPanvk = { withDxvk -> panvkConfirmation = withDxvk },
                    onDisablePanvk = viewModel::disablePanvk,
                )
            }
            if (advice != null || viewModel.advisorLabel != null) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = when {
                                advice != null -> "Orden y avisos de la IA (${advice?.model ?: viewModel.advisorLabel}) · una sola llamada por dispositivo"
                                else -> "Motores"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(start = 8.dp).weight(1f),
                        )
                        if (viewModel.advisorLabel != null) {
                            TextButton(onClick = viewModel::reanalyzeAdvice) { Text("Re-analizar") }
                        }
                    }
                }
            }
            items(ui, key = { it.kind.id }) { engine ->
                EngineCard(
                    engine = engine,
                    install = installs[engine.kind.id],
                    advice = advice?.reasonFor(engine.kind.id),
                    onInstall = { viewModel.install(engine.kind, it) },
                    onCancel = { viewModel.cancel(engine.kind) },
                    onDismissError = { viewModel.dismissError(engine.kind) },
                    onActivate = { viewModel.activate(engine.kind, it) },
                    onConfirmUninstall = { uninstallTarget = engine.kind to it },
                    onVerify = { viewModel.verify(engine.kind, it) },
                )
            }
        }
    }

    panvkConfirmation?.let { withDxvk ->
        AlertDialog(
            onDismissRequest = { panvkConfirmation = null },
            title = { Text(if (withDxvk) "Prueba Direct3D 11 con PanVK" else "Prueba experimental PanVK") },
            text = {
                Text(
                    "Vas a ejecutar un controlador GPU de terceros en PRoot. " +
                        "Si no es compatible con el kernel kbase, podría congelar " +
                        "la GPU o reiniciar el teléfono. Guarda tu trabajo antes. " +
                        "No se lanzará ningún juego ni se modificarán drivers del sistema."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    panvkConfirmation = null
                    viewModel.testPanvk(withDxvk)
                }) { Text(if (withDxvk) "Acepto: probar DXVK" else "Acepto: probar PanVK") }
            },
            dismissButton = {
                TextButton(onClick = { panvkConfirmation = null }) {
                    Text("Cancelar")
                }
            },
        )
    }
    uninstallTarget?.let { (kind, version) ->
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("Desinstalar v$version") },
            text = { Text("Se eliminará ${kind.displayName} v$version del dispositivo. Esta acción no se puede deshacer.") },
            confirmButton = {
                TextButton(onClick = {
                    uninstallTarget = null
                    viewModel.uninstall(kind, version)
                }) { Text("Desinstalar") }
            },
            dismissButton = {
                TextButton(onClick = { uninstallTarget = null }) { Text("Cancelar") }
            },
        )
    }
}

// ------------------------------------------------------------------
//  Tarjeta de detección del dispositivo y descargas inteligentes
// ------------------------------------------------------------------

@Composable
private fun DeviceCard(
    profile: DeviceProfile?,
    detecting: Boolean,
    plan: AutoPlanUi?,
    onCancelPlan: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Tu dispositivo", style = MaterialTheme.typography.titleMedium)
            if (detecting || profile == null) {
                Text(
                    "Detectando arquitectura, GPU, CPU, memoria y Android…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                return@Column
            }

            Row {
                DeviceFact("Arquitectura", profile.primaryAbi, Icons.Filled.Memory, Modifier.weight(1f))
                DeviceFact(
                    "Procesador",
                    "${profile.socLabel.ifBlank { "?" }} · ${profile.cores} núc.",
                    Icons.Filled.Settings,
                    Modifier.weight(1f),
                )
            }
            Row {
                DeviceFact("GPU", profile.gpuLabel.ifBlank { "desconocida" }, Icons.Filled.Diamond, Modifier.weight(1f))
                DeviceFact("RAM", formatBytes(profile.totalMemoryBytes), Icons.Filled.Storage, Modifier.weight(1f))
            }
            Row {
                DeviceFact("Android", profile.androidLabel, Icons.Filled.Android, Modifier.weight(1f))
            }

            if (!profile.isArm64) {
                Text(
                    "Runtime no soportado: esta aplicación necesita un chip arm64 nativo. " +
                        "Este dispositivo (${profile.primaryAbi}) ejecuta arm64 por traducción, " +
                        "así que la instalación automática no puede completarse.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            if (plan?.isRunning == true) {
                val p = plan
                Text(
                    text = "Descarga ${p.done}/${p.total} · ${p.currentKind?.displayName ?: ""}",
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(
                    progress = { if (p.total > 0) p.done.toFloat() / p.total else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = onCancelPlan) { Text("Cancelar descargas") }
            } else {
                Text(
                    "Información de hardware actualizada.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ------------------------------------------------------------------
//  Kit de ejecución (PRoot + rootfs + binarios) — guía visual
// ------------------------------------------------------------------

@Composable
private fun RuntimeGuideCard(
    runtime: WineStatus?,
    busy: Boolean,
    components: List<RuntimeKitRelease>,
    kitInstall: RuntimeKitInstallUi?,
    auto: RuntimeAutoUi?,
    gpuTools: GpuToolsUi,
    nativeGpu: NativeGpuUi,
    panvk: PanvkUi,
    installedVersion: (RuntimeKitRelease) -> String?,
    onRefresh: () -> Unit,
    onDownload: (RuntimeKitRelease) -> Unit,
    onCancel: (RuntimeKitRelease) -> Unit,
    onDismissError: () -> Unit,
    onConfigureAutomatically: () -> Unit,
    onCancelAuto: () -> Unit,
    onPrepareRootfs: () -> Unit = {},
    onTestWine: () -> Unit = {},
    onPrepareGpuTools: () -> Unit,
    onProbeNativeGpu: () -> Unit,
    onImportPanvk: () -> Unit,
    onTestPanvk: (Boolean) -> Unit,
    onDisablePanvk: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Kit de ejecución", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Lo necesario para arrancar juegos: PRoot + rootfs glibc + binarios Wine/Box64.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = onRefresh, enabled = !busy) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Comprobar")
                }
            }

            val s = runtime
            when {
                s == null && !busy -> Text(
                    "No se ha podido comprobar el estado todavía.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                busy && s == null -> Text(
                    "Comprobando el entorno…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> {
                    RuntimeLine(
                        "PRoot",
                        ok = s!!.prootReady,
                        okText = "ejecutable presente",
                        koText = "falta el binario PRoot",
                    )
                    RuntimeLine(
                        "RootFS",
                        ok = s.rootfsReady,
                        okText = "sistema glibc",
                        koText = "faltan archivos del sistema",
                        path = s.rootfsPath,
                    )
                    RuntimeLine(
                        "Box64",
                        ok = s.box64Version != null,
                        okText = s.box64Version ?: "",
                        koText = "sin binario box64",
                    )
                    RuntimeLine(
                        "Wine",
                        ok = s.wineVersion != null,
                        okText = s.wineVersion ?: "en rootfs",
                        koText = "sin binario wine/wineboot",
                    )
                    RuntimeLine(
                        "Entorno amd64",
                        ok = s.amd64Ready,
                        okText = "libc6:amd64 listo",
                        koText = "faltan librerías x86_64",
                    )
                }
            }

            HorizontalDivider()

            Text(
                "Fase 1 · Vulkan nativo de Android",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                "Esta prueba usa el controlador Vulkan del sistema Android. No " +
                    "significa que Wine ni DXVK tengan acceso a esa GPU.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                onClick = onProbeNativeGpu,
                enabled = !nativeGpu.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (nativeGpu.busy) "Comprobando Vulkan Android…"
                    else "Probar Vulkan nativo",
                )
            }
            nativeGpu.result?.let { result ->
                val explanation = if (result.hardwareConfirmed) {
                    "GPU Vulkan del sistema confirmada: " +
                        "${result.deviceName} (API ${result.apiVersion}). " +
                        "Aún falta comprobar el controlador dentro de Wine."
                } else {
                    "Vulkan nativo no confirmado: ${result.diagnostic.take(180)}"
                }
                SelectionContainer {
                    Text(
                        explanation,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (result.hardwareConfirmed) {
                            MaterialTheme.colorScheme.primary
                        } else MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(
                "Fase 2 · PanVK experimental sobre kbase (solo glibc ARM64)",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                "Importa una biblioteca PanVK glibc ARM64. Un paquete Android " +
                    "Bionic/AdrenoTools no se puede ejecutar directamente en Ubuntu. " +
                    "El archivo queda aislado y solo se usa para el sondeo manual.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                onClick = onImportPanvk,
                enabled = !panvk.busy && !nativeGpu.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Importar PanVK glibc (prueba)") }
            panvk.staged?.let {
                Text(
                    "Controlador importado: SHA-256 ${it}…",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { onTestPanvk(false) },
                    enabled = !panvk.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Probar PanVK en PRoot (experimental)") }
                if (com.harvey.pcruntimeparaandroid.BuildConfig.BUILD_TYPE == "qa") {
                    OutlinedButton(
                        onClick = { onTestPanvk(true) },
                        enabled = !panvk.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Probar Direct3D 11 con DXVK") }
                }
            }
            panvk.active?.let {
                Text(
                    "Activación de una versión anterior: ${it}… " +
                        "El ICD experimental queda fuera del lanzamiento de juegos.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                OutlinedButton(
                    onClick = onDisablePanvk,
                    enabled = !panvk.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Desactivar PanVK") }
            }
            if (panvk.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            panvk.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            panvk.error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider()

            if (gpuTools.ready) {
                Text(
                    "vulkaninfo y glxinfo detectados. Esto NO significa que Wine " +
                        "tenga acceso a la GPU del teléfono.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Button(
                onClick = onPrepareGpuTools,
                enabled = !gpuTools.busy && !busy &&
                    (auto?.isRunning != true || auto?.isDone == true),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        gpuTools.busy -> "Preparando verificación GPU…"
                        gpuTools.ready -> "Revisar herramientas GPU"
                        else -> "Preparar verificación GPU"
                    },
                )
            }
            Text(
                "Comprueba o repara las herramientas sin reinstalar Wine. " +
                    "Al iniciar un juego, busca [GPU-DIAG] en el registro " +
                    "para ver el controlador real o el error Vulkan.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (gpuTools.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            gpuTools.message?.let { message ->
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
            gpuTools.error?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            RuntimeAutoSection(
                auto = auto,
                onConfigureAutomatically = onConfigureAutomatically,
                onCancelAuto = onCancelAuto,
                onPrepareRootfs = onPrepareRootfs,
                onTestWine = onTestWine,
            )

            components.forEach { release ->
                RuntimeKitDownloadSection(
                    release = release,
                    installedVersion = installedVersion(release),
                    install = kitInstall?.takeIf { it.version == release.version },
                    onDownload = { onDownload(release) },
                    onCancel = { onCancel(release) },
                    onDismissError = onDismissError,
                )
            }

            HorizontalDivider()

            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.AutoMirrored.Filled.Help,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        Text(
                            "Dónde va cada pieza",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                    val base = s?.rootfsPath ?: "<datos de la aplicación>/runtime"
                    GuideStep("1", "RootFS (sistema glibc con bin, lib64 o lib, proc)", "$base/rootfs")
                    GuideStep(
                        "2",
                        "Binario PRoot para tu arquitectura (dado de alta como ejecutable)",
                        "$base/proot-dist/root/bin/proot",
                    )
                    GuideStep(
                        "3",
                        "Binarios compilados de Box64, Box86 y Wine (para el rootfs)",
                        "$base/usr/bin/box64 · $base/usr/bin/box86 · $base/usr/bin/wine64",
                    )
                    Text(
                        "Pulsa «Configurar automáticamente» para descargar e instalar las piezas que falten " +
                            "en orden (RootFS → PRoot → binarios Wine/Box64) con verificación SHA-256. " +
                            "Cada pieza puede instalarse también por separado desde las tarjetas de arriba.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }
    }
}

/**
 * Botón de despliegue automático del kit (RootFS → PRoot → binarios).
 */
@Composable
private fun RuntimeAutoSection(
    auto: RuntimeAutoUi?,
    onConfigureAutomatically: () -> Unit,
    onCancelAuto: () -> Unit,
    onPrepareRootfs: () -> Unit,
    onTestWine: () -> Unit,
) {
    val running = auto?.isRunning == true
    val context = androidx.compose.ui.platform.LocalContext.current
    var showAdvanced by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Surface(
        color = if (running) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Preparar Todo",
                style = MaterialTheme.typography.labelLarge,
            )
            when {
                running -> {
                    val done = auto?.done ?: 0
                    val total = auto?.total ?: 0
                    val current = auto?.current
                    val failed = auto?.failed == true
                    val unsupported = auto?.unsupported == true
                    when {
                        unsupported -> Text(
                            "Dispositivo no compatible",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        failed -> Text(
                            "Instalación detenida: $current",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        current != null -> Text(
                            "Descargando e instalando $current…",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val fraction = auto?.fraction
                    val written = auto?.writtenBytes
                    val pieceTotal = auto?.totalBytes
                    LinearProgressIndicator(
                        // Suma el avance de la pieza en curso: si no, la barra se queda clavada
                        // durante descargas largas (wine-android son ~450 MB).
                        progress = {
                            if (total == 0) 0f
                            else ((done + (fraction ?: 0f)) / total).coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        when {
                            unsupported -> "Se requiere un chip arm64 real (móvil o tablet)."
                            failed -> "$done de $total pasos completados · puedes reintentar"
                            auto?.isDone == true -> "Configuración finalizada"
                            fraction != null && written != null && pieceTotal != null ->
                                "$done de $total pasos · ${formatBytes(written)} / ${formatBytes(pieceTotal)} (${(fraction * 100).toInt()}%)"
                            fraction != null -> "$done de $total pasos · ${(fraction * 100).toInt()}% de la pieza actual"
                            else -> "$done de $total piezas listas"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failed || unsupported) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    
                    if (auto?.log?.isNotEmpty() == true) {
                        val scrollState = rememberScrollState()
                        androidx.compose.runtime.LaunchedEffect(auto.log.size) {
                            scrollState.animateScrollTo(scrollState.maxValue)
                        }
                        Surface(
                            color = androidx.compose.ui.graphics.Color.Black,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 320.dp)
                                .padding(top = 8.dp)
                        ) {
                            SelectionContainer {
                                androidx.compose.foundation.layout.Box(
                                    modifier = Modifier.verticalScroll(scrollState)
                                ) {
                                    Text(
                                        text = auto.log.joinToString("\n"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                        color = androidx.compose.ui.graphics.Color.Green,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (auto?.log?.isNotEmpty() == true) {
                            TextButton(onClick = {
                                val text = (auto?.log ?: emptyList()).joinToString("\n")
                                runCatching {
                                    val clip = android.content.ClipData.newPlainText("runtime_log", text)
                                    (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                                        .setPrimaryClip(clip)
                                    android.widget.Toast.makeText(
                                        context,
                                        "Log copiado (${auto?.log?.size ?: 0} líneas)",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }) { Text("Copiar log") }
                        }
                        if (failed) {
                            TextButton(onClick = onConfigureAutomatically) { Text("Reintentar") }
                        }
                        TextButton(onClick = onCancelAuto) {
                            Text(
                                when {
                                    auto?.isDone == true || failed || unsupported -> "Cerrar"
                                    auto?.kitReady == true -> "Instalar luego"
                                    else -> "Cancelar"
                                }
                            )
                        }
                    }
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Cada pieza se instala por separado con su tarjeta de arriba. " +
                                "Estos son los pasos del entorno y las pruebas:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = onPrepareRootfs, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Preparar RootFS (amd64 + wine64)")
                        }
                        OutlinedButton(onClick = onTestWine, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Probar Wine")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Descarga e instalación de un componente del kit de ejecución
 * ([RuntimeKitRelease]) desde su release, con verificación SHA-256.
 */
@Composable
private fun RuntimeKitDownloadSection(
    release: RuntimeKitRelease,
    installedVersion: String?,
    install: RuntimeKitInstallUi?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
) {
    when {
        install?.error != null -> {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Error al instalar ${release.kind.label}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = install.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    TextButton(onClick = onDismissError) { Text("Cerrar") }
                }
            }
        }
        install != null -> {
            Text(
                text = "${release.kind.label} · ${install.stage} (v${install.version})",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth(),
            )
            if (install.fraction != null) {
                LinearProgressIndicator(
                    progress = { install.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel) { Text("Cancelar") }
            }
        }
        release.url.isBlank() -> {
            Text(
                "${release.kind.label} (v${release.version}) — aún no tiene enlace de descarga.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        installedVersion != null && installedVersion == release.version -> {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "${release.kind.label} instalado",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = "Pieza lista · versión $installedVersion",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
        installedVersion != null -> {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${release.kind.label} desactualizado",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        Text(
                            text = "Instalada $installedVersion → disponible v${release.version}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                    Button(onClick = onDownload) { Text("Actualizar") }
                }
            }
        }
        else -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${release.kind.label} (v${release.version})",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        if (release.sizeBytes > 0)
                            "Precompilado · ${formatBytes(release.sizeBytes)} · verificación SHA-256"
                        else
                            "Pieza esencial del kit de ejecución",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = onDownload) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Descargar")
                }
            }
        }
    }
}

@Composable
private fun RuntimeLine(label: String, ok: Boolean, okText: String, koText: String, path: String? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(start = 8.dp).align(Alignment.CenterVertically),
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                if (ok) okText else koText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (path != null) {
                Text(
                    path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GuideStep(number: String, what: String, where: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            number,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
        Column(Modifier.padding(start = 8.dp)) {
            Text(
                what,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Text(
                where,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

// ------------------------------------------------------------------
//  Tarjeta de un motor
// ------------------------------------------------------------------

@Composable
private fun EngineCard(
    engine: EngineUi,
    install: InstallUi?,
    advice: String? = null,
    onInstall: (EngineRelease) -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
    onActivate: (String) -> Unit,
    onConfirmUninstall: (String) -> Unit,
    onVerify: (String) -> Unit,
) {
    val compat = engine.compat
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = kindIcon(engine.kind),
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(
                    Modifier.padding(start = 12.dp).weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(engine.kind.displayName, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = engine.kind.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (engine.hasUpdate) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text(
                            text = "Actualización",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            if (advice != null) {
                // Resaltado de la IA: qué instalar/activar primero y por qué.
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = advice,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
            }

            CompatibilityChip(compat)

            if (engine.activeVersion != null) {
                Text(
                    text = "Activo: ${engine.activeVersion}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (engine.installed.isNotEmpty()) {
                HorizontalDivider()
                Text("Instaladas", style = MaterialTheme.typography.labelLarge)
                engine.installed.forEach { version ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !version.isActive) { onActivate(version.version) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = version.isActive,
                            onClick = { onActivate(version.version) },
                        )
                        Column(Modifier.weight(1f).padding(start = 4.dp)) {
                            Text("v${version.version}", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "${formatBytes(version.sizeBytes)} · ${
                                    if (version.verifiedAt > 0) "verificado" else "sin verificar"
                                }",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { onVerify(version.version) }) {
                            Text("Verificar", style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = { onConfirmUninstall(version.version) }) {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = "Desinstalar v${version.version}",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            when {
                compat.isSupported -> {
                    val pending = engine.releases.filter { release ->
                        engine.installed.none { it.version == release.version }
                    }
                    if (pending.isNotEmpty()) {
                        Text("Otras versiones", style = MaterialTheme.typography.labelLarge)
                        pending.forEach { release ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("v${release.version}", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = "${release.format.label} · ${
                                            if (release.sizeBytes > 0) formatBytes(release.sizeBytes) else "tamaño desconocido"
                                        }",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Button(onClick = { onInstall(release) }) {
                                    Text(if (release.version == engine.latest?.version) "Actualizar" else "Descargar")
                                }
                            }
                        }
                    }
                }
                else -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "No compatible con tu dispositivo",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = compat.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            install?.let { state ->
                HorizontalDivider()
                if (state.error != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Error al instalar v${state.version}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = state.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            TextButton(onClick = onDismissError) {
                                Text("Cerrar")
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "v${state.version} · ${state.stage}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onCancel) { Text("Cancelar") }
                    }
                    if (state.fraction != null) {
                        LinearProgressIndicator(
                            progress = { state.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceFact(title: String, value: String, icon: ImageVector, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.padding(start = 6.dp)) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CompatibilityChip(compat: EngineCompatibility) {
    val container = when (compat.status) {
        CompatibilityStatus.REQUIRED -> MaterialTheme.colorScheme.primaryContainer
        CompatibilityStatus.RECOMMENDED -> MaterialTheme.colorScheme.secondaryContainer
        CompatibilityStatus.OPTIONAL -> MaterialTheme.colorScheme.surfaceVariant
        CompatibilityStatus.NOT_SUPPORTED -> MaterialTheme.colorScheme.errorContainer
    }
    val content = when (compat.status) {
        CompatibilityStatus.REQUIRED -> MaterialTheme.colorScheme.onPrimaryContainer
        CompatibilityStatus.RECOMMENDED -> MaterialTheme.colorScheme.onSecondaryContainer
        CompatibilityStatus.OPTIONAL -> MaterialTheme.colorScheme.onSurfaceVariant
        CompatibilityStatus.NOT_SUPPORTED -> MaterialTheme.colorScheme.onErrorContainer
    }
    Surface(color = container, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = statusLabel(compat.status),
                style = MaterialTheme.typography.labelSmall,
                color = content,
            )
            Text(
                text = " — ${compat.summary}",
                style = MaterialTheme.typography.bodySmall,
                color = content,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

private fun statusLabel(status: CompatibilityStatus): String = when (status) {
    CompatibilityStatus.REQUIRED -> "Requerido"
    CompatibilityStatus.RECOMMENDED -> "Recomendado"
    CompatibilityStatus.OPTIONAL -> "Opcional"
    CompatibilityStatus.NOT_SUPPORTED -> "No compatible"
}

private fun kindIcon(kind: EngineKind): ImageVector = when (kind) {
    EngineKind.WINE -> Icons.Filled.WineBar
    EngineKind.BOX64 -> Icons.Filled.Memory
    EngineKind.DXVK -> Icons.Filled.Layers
    EngineKind.VKD3D -> Icons.Filled.Bolt
    EngineKind.MESA -> Icons.Filled.ViewInAr
    EngineKind.TURNIP -> Icons.Filled.Palette
}

package com.harvey.pcruntimeparaandroid.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.harvey.pcruntimeparaandroid.data.ProfileEnvVars
import com.harvey.pcruntimeparaandroid.data.db.EngineVersionEntity
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.db.GameProfileEntity
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes

private val RESOLUTION_PRESETS = listOf(
    // 0x0 = usar la resolución real de la pantalla del dispositivo.
    Triple("Auto", 0, 0),
    Triple("720p", 1280, 720),
    Triple("1080p", 1920, 1080),
    Triple("1440p", 2560, 1440),
    Triple("4K", 3840, 2160),
)

private val FPS_OPTIONS = listOf(
    "0 (sin límite)" to 0,
    "30 FPS" to 30,
    "60 FPS" to 60,
    "90 FPS" to 90,
    "120 FPS" to 120,
    "144 FPS" to 144,
    "240 FPS" to 240,
)

private val RAM_OPTIONS = listOf(
    "0 (sin límite)" to 0,
    "2 GB" to 2,
    "4 GB" to 4,
    "6 GB" to 6,
    "8 GB" to 8,
    "12 GB" to 12,
)

/** Código guardado -> etiqueta mostrada. "Auto" usa lo que haya instalado. */
private val GRAPHICS_MODES = listOf(
    "Auto" to "Automático",
    "Vulkan" to "Vulkan (GPU)",
    "OpenGL" to "OpenGL (GPU)",
    "DXVK" to "Vulkan + DXVK",
    "VKD3D" to "Vulkan + VKD3D",
)

private val BOX64_LOG_OPTIONS = listOf(
    "0 (silencio)" to 0,
    "1 (errores)" to 1,
    "2" to 2,
    "3" to 3,
    "4 (info)" to 4,
    "5 (máximo)" to 5,
)

/** Gestor de perfiles de un juego: lista, activación y edición. */
@Composable
fun ProfileDialog(
    game: GameEntity,
    onDismiss: () -> Unit,
    viewModel: LibraryViewModel,
) {
    val profiles by viewModel.observeProfiles(game.id).collectAsState(initial = emptyList())
    val engines by viewModel.installedEngines.collectAsState(initial = emptyList())

    var editing by remember(game.id) { mutableStateOf<GameProfileEntity?>(null) }
    var creating by remember(game.id) { mutableStateOf(false) }
    var exeOptions by remember(game.id) {
        mutableStateOf<List<com.harvey.pcruntimeparaandroid.data.db.GameExecutable>>(emptyList())
    }
    var networkNotes by remember(game.id, game.networkNotes) {
        mutableStateOf(game.networkNotes.orEmpty())
    }
    androidx.compose.runtime.LaunchedEffect(game.id, game.uri) {
        exeOptions = viewModel.executableOptions(game)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Perfiles · ${game.name}") },
        text = {
            if (editing != null || creating) {
                ProfileEditorForm(
                    profile = editing,
                    engines = engines,
                    onCancel = {
                        editing = null
                        creating = false
                    },
                    onSave = { form ->
                        viewModel.saveProfile(
                            gameId = game.id,
                            existing = editing,
                            name = form.name.ifBlank { editing?.name ?: "Perfil por defecto" },
                            resolutionWidth = form.resolutionWidth,
                            resolutionHeight = form.resolutionHeight,
                            fpsLimit = form.fpsLimit,
                            virtualRamGb = form.virtualRamGb,
                            renderer = form.renderer,
                            wineVersion = form.wineVersion,
                            box64Version = form.box64Version,
                            dxvkVersion = form.dxvkVersion,
                            vkd3dVersion = form.vkd3dVersion,
                            envVarsJson = ProfileEnvVars.encode(ProfileEnvVars.parse(form.envVarsText)),
                            box64Cache = form.box64Cache,
                            box64LogLevel = form.box64LogLevel,
                            box64EnvJson = ProfileEnvVars.encode(ProfileEnvVars.parse(form.box64EnvText)),
                        )
                        editing = null
                        creating = false
                    },
                )
            } else {
                ProfileListContent(
                    game = game,
                    exeOptions = exeOptions,
                    networkNotes = networkNotes,
                    onNetworkNotesChange = { networkNotes = it },
                    onSelectExe = { viewModel.setGameExecutable(game, it) },
                    onSaveNetwork = { status ->
                        viewModel.setGameNetworkInfo(game.id, status, networkNotes)
                    },
                    profiles = profiles,
                    activeProfileId = game.activeProfileId,
                    onCreate = { creating = true },
                    onEdit = { editing = it },
                    onActivate = { viewModel.setActiveProfile(game.id, it) },
                    onDuplicate = { viewModel.duplicateProfile(it) },
                    onDelete = { viewModel.deleteProfile(it) },
                )
            }
        },
        confirmButton = {
            if (editing == null && !creating) {
                TextButton(onClick = onDismiss) { Text("Cerrar") }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ProfileListContent(
    game: GameEntity,
    exeOptions: List<com.harvey.pcruntimeparaandroid.data.db.GameExecutable>,
    networkNotes: String,
    onNetworkNotesChange: (String) -> Unit,
    onSelectExe: (com.harvey.pcruntimeparaandroid.data.db.GameExecutable) -> Unit,
    onSaveNetwork: (com.harvey.pcruntimeparaandroid.data.db.OnlineStatus) -> Unit,
    profiles: List<GameProfileEntity>,
    activeProfileId: Long?,
    onCreate: () -> Unit,
    onEdit: (GameProfileEntity) -> Unit,
    onActivate: (Long) -> Unit,
    onDuplicate: (GameProfileEntity) -> Unit,
    onDelete: (GameProfileEntity) -> Unit,
) {
    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // --- Ejecutable principal ---------------------------------------
        Text(
            text = "Ejecutable principal",
            style = MaterialTheme.typography.titleSmall,
        )
        var exeExpanded by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(
            expanded = exeExpanded,
            onExpandedChange = { exeExpanded = it },
        ) {
            OutlinedTextField(
                value = game.fileName,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                label = { Text("Archivo .exe") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = exeExpanded) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
            ExposedDropdownMenu(
                expanded = exeExpanded,
                onDismissRequest = { exeExpanded = false },
            ) {
                exeOptions.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "${option.displayName}  ·  ${formatBytes(option.sizeBytes)}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            exeExpanded = false
                            onSelectExe(option)
                        },
                    )
                }
            }
        }
        Text(
            text = "Si el juego necesita un launcher concreto (Steam, Epic…), elígelo aquí.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider(Modifier.padding(vertical = 6.dp))

        // --- Online / red ------------------------------------------------
        Text(
            text = "Multijugador / red",
            style = MaterialTheme.typography.titleSmall,
        )
        androidx.compose.foundation.layout.FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            com.harvey.pcruntimeparaandroid.data.db.OnlineStatus.entries.forEach { status ->
                FilterChip(
                    selected = game.onlineStatus == status,
                    onClick = { onSaveNetwork(status) },
                    label = { Text(status.label) },
                )
            }
        }
        if (!game.networkNotes.isNullOrBlank()) {
            Text(
                text = game.networkNotes,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = networkNotes,
            onValueChange = onNetworkNotesChange,
            label = { Text("Nota de red (servidores, anticheat…)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 1,
            maxLines = 3,
        )
        TextButton(onClick = { onSaveNetwork(game.onlineStatus) }) {
            Text("Guardar nota")
        }

        HorizontalDivider(Modifier.padding(vertical = 6.dp))

        // --- Perfiles ----------------------------------------------------
        Text(
            text = "Perfiles de ejecución",
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = "${profiles.size} perfil(es) · usa el perfil activo al lanzar el juego",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (profiles.isEmpty()) {
            Text(
                text = "Aún no hay perfiles. Crea uno para ajustar resolución, FPS, RAM virtual y las versiones de Wine, Box64, DXVK y VKD3D.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }

        profiles.forEach { profile ->
            val isActive = profile.id == activeProfileId
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { onActivate(profile.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = isActive, onClick = { onActivate(profile.id) })
                Column(Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isActive) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = describeProfile(profile),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { onEdit(profile) }) {
                    Icon(Icons.Filled.Edit, contentDescription = "Editar ${profile.name}")
                }
                IconButton(onClick = { onDuplicate(profile) }) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Duplicar ${profile.name}")
                }
                IconButton(onClick = { onDelete(profile) }) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = "Eliminar ${profile.name}",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        Button(onClick = onCreate, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Nuevo perfil")
        }
    }
}

private fun describeProfile(p: GameProfileEntity): String = buildString {
    if (p.resolutionWidth <= 0 || p.resolutionHeight <= 0) append("Auto")
    else append("${p.resolutionWidth}x${p.resolutionHeight}")
    if (p.fpsLimit > 0) append(" · ${p.fpsLimit} FPS")
    if (p.virtualRamGb > 0) append(" · ${p.virtualRamGb} GB RAM")
    append(" · ${p.renderer}")
    if (p.box64LogLevel > 0) append(" · log Box64 ${p.box64LogLevel}")
    val pins = listOfNotNull(
        p.wineVersion?.let { "Wine $it" },
        p.box64Version?.let { "Box64 $it" },
        p.dxvkVersion?.let { "DXVK $it" },
        p.vkd3dVersion?.let { "VKD3D $it" },
    )
    if (pins.isNotEmpty()) append(" · " + pins.joinToString(" "))
}

private data class ProfileForm(
    val name: String,
    val resolutionWidth: Int,
    val resolutionHeight: Int,
    val fpsLimit: Int,
    val virtualRamGb: Int,
    val renderer: String,
    val wineVersion: String?,
    val box64Version: String?,
    val dxvkVersion: String?,
    val vkd3dVersion: String?,
    val envVarsText: String,
    val box64Cache: Boolean = true,
    val box64LogLevel: Int = 0,
    val box64EnvText: String = "",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditorForm(
    profile: GameProfileEntity?,
    engines: List<EngineVersionEntity>,
    onCancel: () -> Unit,
    onSave: (ProfileForm) -> Unit,
) {
    var name by remember(profile) { mutableStateOf(profile?.name ?: "") }
    var width by remember(profile) { mutableStateOf((profile?.resolutionWidth ?: 0).toString()) }
    var height by remember(profile) { mutableStateOf((profile?.resolutionHeight ?: 0).toString()) }
    var fps by remember(profile) { mutableStateOf(profile?.fpsLimit ?: 60) }
    var ram by remember(profile) { mutableStateOf(profile?.virtualRamGb ?: 6) }
    var renderer by remember(profile) {
        mutableStateOf(
            profile?.renderer?.takeUnless { it.equals("Software", ignoreCase = true) } ?: "Auto"
        )
    }
    var wine by remember(profile) { mutableStateOf(profile?.wineVersion.orEmpty()) }
    var box64 by remember(profile) { mutableStateOf(profile?.box64Version.orEmpty()) }
    var dxvk by remember(profile) { mutableStateOf(profile?.dxvkVersion.orEmpty()) }
    var vkd3d by remember(profile) { mutableStateOf(profile?.vkd3dVersion.orEmpty()) }
    var envText by remember(profile) {
        mutableStateOf(
            ProfileEnvVars.decode(profile?.envVarsJson.orEmpty())
                .joinToString("\n") { "${it.name}=${it.value}" }
        )
    }
    var box64Cache by remember(profile) { mutableStateOf(profile?.box64Cache ?: true) }
    var box64Log by remember(profile) { mutableStateOf(profile?.box64LogLevel ?: 0) }
    var box64EnvText by remember(profile) {
        mutableStateOf(
            ProfileEnvVars.decode(profile?.box64EnvJson.orEmpty())
                .joinToString("\n") { "${it.name}=${it.value}" }
        )
    }

    val widthInt = width.toIntOrNull() ?: 0
    val heightInt = height.toIntOrNull() ?: 0

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = if (profile == null) "Nuevo perfil" else "Editar perfil",
            style = MaterialTheme.typography.titleSmall,
        )

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Nombre del perfil") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // Resolución
        Text("Resolución", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RESOLUTION_PRESETS.forEach { (label, w, h) ->
                FilterChip(
                    selected = widthInt == w && heightInt == h,
                    onClick = {
                        width = w.toString()
                        height = h.toString()
                    },
                    label = { Text(label) },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Ancho", width, { width = it }, Modifier.weight(1f))
            Text("×", modifier = Modifier.align(Alignment.CenterVertically))
            NumberField("Alto", height, { height = it }, Modifier.weight(1f))
        }

        // FPS y RAM
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DropdownField("Límite FPS", fpsToLabel(fps), FPS_OPTIONS.map { it.first }, Modifier.weight(1f)) { label ->
                fps = FPS_OPTIONS.firstOrNull { it.first == label }?.second ?: fps
            }
            DropdownField("RAM virtual", ramToLabel(ram), RAM_OPTIONS.map { it.first }, Modifier.weight(1f)) { label ->
                ram = RAM_OPTIONS.firstOrNull { it.first == label }?.second ?: ram
            }
        }

        // Renderizado (API gráfica y stack D3D→Vulkan/GL)
        DropdownField("Renderizado", graphicsLabel(renderer), GRAPHICS_MODES.map { it.second }) { label ->
            renderer = GRAPHICS_MODES.firstOrNull { it.second == label }?.first ?: "Auto"
        }
        Text(
            text = "Solo GPU real: se prueba Vulkan primero y OpenGL acelerado después. " +
                "Si el driver no supera la comprobación, el juego no arrancará.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Pins de versiones (solo versiones instaladas)
        Text("Versiones de motores", style = MaterialTheme.typography.labelLarge)
        VersionField("Wine", wine, engines, EngineKind.WINE.id) { wine = it }
        VersionField("Box64", box64, engines, EngineKind.BOX64.id) { box64 = it }
        VersionField("DXVK", dxvk, engines, EngineKind.DXVK.id) { dxvk = it }
        VersionField("VKD3D-Proton", vkd3d, engines, EngineKind.VKD3D.id) { vkd3d = it }
        Text(
            text = "Deja en \"Por defecto\" para usar la versión activa del Gestor de Motores.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Variables de entorno
        OutlinedTextField(
            value = envText,
            onValueChange = { envText = it },
            label = { Text("Variables de entorno") },
            supportingText = { Text("Una por línea, formato NOMBRE=valor") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )

        // Box64 (caché de traducción y configuración por juego)
        Text("Box64", style = MaterialTheme.typography.labelLarge)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Caché de traducción", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "Guarda el código JIT en <prefijo>/.box64 para arranques más rápidos.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = box64Cache, onCheckedChange = { box64Cache = it })
        }
        DropdownField("Log de Box64", box64LogToLabel(box64Log), BOX64_LOG_OPTIONS.map { it.first }) { label ->
            box64Log = BOX64_LOG_OPTIONS.firstOrNull { it.first == label }?.second ?: box64Log
        }
        OutlinedTextField(
            value = box64EnvText,
            onValueChange = { box64EnvText = it },
            label = { Text("Variables BOX64_ extra") },
            supportingText = { Text("Una por línea · p. ej. BOX64_DYNAREC=1 · BOX64_X87=1") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onCancel) { Text("Cancelar") }
            TextButton(
                // width/height = 0 significa "Auto (pantalla)".
                enabled = widthInt >= 0 && heightInt >= 0,
                onClick = {
                    onSave(
                        ProfileForm(
                            name = name,
                            resolutionWidth = widthInt,
                            resolutionHeight = heightInt,
                            fpsLimit = fps,
                            virtualRamGb = ram,
                            renderer = renderer,
                            wineVersion = wine.ifBlank { null },
                            box64Version = box64.ifBlank { null },
                            dxvkVersion = dxvk.ifBlank { null },
                            vkd3dVersion = vkd3d.ifBlank { null },
                            envVarsText = envText,
                            box64Cache = box64Cache,
                            box64LogLevel = box64Log,
                            box64EnvText = box64EnvText,
                        )
                    )
                },
            ) { Text(if (profile == null) "Guardar" else "Actualizar") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VersionField(
    label: String,
    value: String,
    engines: List<EngineVersionEntity>,
    kindId: String,
    onSelect: (String) -> Unit,
) {
    val versions = engines.filter { it.kind == kindId }.map { it.version }
    DropdownField(
        label = label,
        value = value.ifBlank { "Por defecto" },
        options = listOf("Por defecto") + versions.map { it },
        onSelect = { selected ->
            onSelect(if (selected == "Por defecto") "" else selected)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DropdownField(
    label: String,
    value: String,
    options: List<String>,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { new -> if (new.all { it.isDigit() } && new.length <= 5) onValueChange(new) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

private fun fpsToLabel(fps: Int): String =
    FPS_OPTIONS.firstOrNull { it.second == fps }?.first ?: "$fps FPS"

private fun ramToLabel(ram: Int): String =
    RAM_OPTIONS.firstOrNull { it.second == ram }?.first ?: "$ram GB"

private fun box64LogToLabel(level: Int): String =
    BOX64_LOG_OPTIONS.firstOrNull { it.second == level }?.first ?: "$level"

private fun graphicsLabel(code: String): String =
    GRAPHICS_MODES.firstOrNull { it.first == code }?.second ?: code
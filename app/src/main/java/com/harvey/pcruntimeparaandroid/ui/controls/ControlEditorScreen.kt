package com.harvey.pcruntimeparaandroid.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.data.controls.ControlBinding
import com.harvey.pcruntimeparaandroid.data.controls.ControlCodec
import com.harvey.pcruntimeparaandroid.data.controls.ControlKind
import com.harvey.pcruntimeparaandroid.data.controls.ControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.ControlPlacement
import com.harvey.pcruntimeparaandroid.data.controls.ControlZone
import com.harvey.pcruntimeparaandroid.data.controls.DefaultControlLayout
import com.harvey.pcruntimeparaandroid.data.controls.DefaultNeonLayout
import com.harvey.pcruntimeparaandroid.data.controls.GamepadAction
import com.harvey.pcruntimeparaandroid.data.controls.GamepadButton
import com.harvey.pcruntimeparaandroid.data.controls.GamepadMapping
import com.harvey.pcruntimeparaandroid.data.controls.Gesture
import com.harvey.pcruntimeparaandroid.data.controls.JoystickMode
import com.harvey.pcruntimeparaandroid.data.controls.LogInputBridge
import com.harvey.pcruntimeparaandroid.data.controls.MacroStep
import com.harvey.pcruntimeparaandroid.data.controls.WineKeyMap
import com.harvey.pcruntimeparaandroid.data.db.ControlProfileEntity
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first

/**
 * Editor de controles a pantalla completa, orientado a horizontal.
 * Solo modifica perfiles guardados; no cambia el overlay de controles en partidas.
 */
private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlEditorScreen(
    game: GameEntity,
    viewModel: LibraryViewModel,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.hostActivity() }
    // El manifest ya gestiona orientation|screenSize; se devuelve la orientación
    // anterior al cerrar el editor, sin alterar las pantallas de partidas.
    DisposableEffect(activity) {
        val previous = activity?.requestedOrientation
        if (activity != null) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        onDispose {
            if (activity != null && previous != null) activity.requestedOrientation = previous
        }
    }

    val profiles by viewModel.observeControlProfiles(game.id).collectAsState(initial = emptyList())
    val appState by viewModel.state.collectAsState()
    var activeId by remember(game.id) { mutableStateOf(game.activeControlProfileId) }
    val layoutSaver = remember {
        Saver<ControlLayout, String>(
            save = { ControlCodec.encode(it) },
            restore = { ControlCodec.decode(it) },
        )
    }
    var layout by rememberSaveable(game.id, stateSaver = layoutSaver) { mutableStateOf(ControlLayout()) }
    var playing by remember(game.id) { mutableStateOf(false) }
    var selectedId by remember(game.id) { mutableStateOf<String?>(null) }
    var showGamepad by remember(game.id) { mutableStateOf(false) }
    var showProperties by remember(game.id) { mutableStateOf(false) }
    var showAdd by remember(game.id) { mutableStateOf(false) }
    var showProfiles by remember(game.id) { mutableStateOf(false) }
    var lastEvent by remember(game.id) { mutableStateOf<String?>(null) }
    val bridge = remember(context) { LogInputBridge(context) }

    // Espera el primer resultado real de Room antes de crear un perfil:
    // collectAsState(initial=emptyList()) NO indica que la base de datos esté vacía.
    LaunchedEffect(game.id) {
        if (viewModel.observeControlProfiles(game.id).first().isEmpty()) {
            viewModel.createControlProfile(
                game.id, "Controles por defecto", ControlCodec.encode(DefaultControlLayout),
            ) { id -> activeId = id }
        }
    }

    LaunchedEffect(profiles, activeId) {
        if (activeId == null && profiles.isNotEmpty()) activeId = profiles.first().id
    }
    LaunchedEffect(activeId, profiles) {
        profiles.firstOrNull { it.id == activeId }?.let {
            layout = ControlCodec.decode(it.layoutJson)
        }
    }

    fun save() {
        activeId?.let { id ->
            viewModel.updateControlProfile(
                game.id, id, ControlCodec.encode(layout.copy(version = maxOf(layout.version, 4))),
            )
            lastEvent = "Perfil guardado"
        }
    }
    fun saveAndExit() {
        save()
        onClose()
    }

    BackHandler {
        when {
            showGamepad -> showGamepad = false
            showAdd -> showAdd = false
            showProfiles -> showProfiles = false
            showProperties -> showProperties = false
            else -> saveAndExit()
        }
    }

    fun createControl(kind: ControlKind) {
        val last = layout.controls.lastOrNull()
        val x = last?.x?.coerceAtMost(0.72f) ?: 0.5f
        val y = last?.y?.plus(0.08f)?.coerceAtMost(0.9f) ?: 0.5f
        val binding = when (kind) {
            ControlKind.BUTTON -> ControlBinding(kind = kind, x = x, y = y)
            ControlKind.JOYSTICK -> ControlBinding(kind = kind, x = 0.16f, y = 0.72f, size = 0.24f)
            ControlKind.DPAD -> ControlBinding(kind = kind, x = 0.85f, y = 0.22f, size = 0.2f)
            ControlKind.MACRO -> ControlBinding(
                kind = kind, label = "Macro", x = x, y = y,
                macro = listOf(MacroStep(key = WineKeyMap.vkFor(android.view.KeyEvent.KEYCODE_SPACE))),
            )
            ControlKind.GESTURE -> ControlBinding(
                kind = kind, x = 0.5f, y = 0.5f, gesture = Gesture.SWIPE_UP,
            )
            ControlKind.MOUSE -> ControlBinding(
                kind = kind, x = 0.5f, y = 0.5f, size = 0.3f, opacity = 0.2f,
            )
            ControlKind.TOUCHPAD -> ControlBinding(
                kind = kind, x = 0.5f, y = 0.5f, size = 0.4f, sizeY = 0.7f, opacity = 0.22f,
            )
        }
        layout = layout.copy(controls = layout.controls + binding)
        selectedId = binding.id
        showAdd = false
    }

    // Ninguna barra ocupa altura del lienzo: las herramientas flotan sobre él.
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color(0xFF10141E)),
    ) {
        CanvasArea(
            layout = layout,
            playing = playing,
            selectedId = selectedId,
            viewportAspect = appState.bandsAspect.value,
            bridge = bridge,
            onEvent = { lastEvent = it },
            onMove = { id, x, y ->
                layout = layout.copy(
                    controls = layout.controls.map {
                        if (it.id == id) it.copy(x = x, y = y) else it
                    },
                )
            },
            onResize = { id, size ->
                layout = layout.copy(
                    controls = layout.controls.map {
                        if (it.id == id) it.copy(size = size) else it
                    },
                )
            },
            onSelect = { id -> selectedId = id; showProperties = false },
            onOpenProperties = { id ->
                if (!playing) {
                    selectedId = id
                    showProperties = true
                }
            },
            onDeleteSelected = {
                selectedId?.let { id ->
                    layout = layout.copy(controls = layout.controls.filterNot { it.id == id })
                }
                selectedId = null
                showProperties = false
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Pequeña barra flotante, como en el editor de PPSSPP. No reduce el
        // espacio de coordenadas de la vista previa ni de los controles.
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xEE1C2432))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            IconButton(onClick = { saveAndExit() }) {
                Icon(Icons.Filled.Close, contentDescription = "Guardar y salir", tint = Color.White)
            }
            Text(
                text = "Editar · ${game.name}",
                color = Color.White,
                maxLines = 1,
                modifier = Modifier.widthIn(max = 156.dp),
                style = MaterialTheme.typography.labelMedium,
            )
            if (!playing) {
                TextButton(onClick = { showProfiles = true }) { Text("Perfiles") }
                IconButton(onClick = { showAdd = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "Añadir control", tint = Color.White)
                }
                IconButton(onClick = { showGamepad = true }) {
                    Icon(Icons.Filled.Gamepad, contentDescription = "Gamepad", tint = Color.White)
                }
                TextButton(onClick = {
                    save()
                }) { Text("Guardar") }
            }
            TextButton(onClick = {
                playing = !playing
                selectedId = null
                showProperties = false
            }) { Text(if (playing) "Editar" else "Probar") }
        }

        if (!playing) {
            val selected = layout.controls.firstOrNull { it.id == selectedId }
            if (selected != null && !showProperties) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xEE1C2432))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${selected.kind.label} · ${selected.displayLabel()}",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { showProperties = true }) { Text("Configurar") }
                    IconButton(onClick = { selectedId = null }) {
                        Icon(Icons.Filled.Close, contentDescription = "Deseleccionar", tint = Color.White)
                    }
                }
            }
        }

        if (showProperties && !playing && selectedId != null) {
            // Inspector superpuesto: el control se configura sin reducir la
            // superficie lógica que guarda las coordenadas x/y normalizadas.
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(top = 60.dp, bottom = 4.dp, end = 4.dp)
                    .width(minOf(maxWidth * 0.43f, 350.dp))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xF51C2432)),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Personalizar control",
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { showProperties = false }) {
                        Icon(Icons.Filled.Close, contentDescription = "Cerrar propiedades", tint = Color.White)
                    }
                }
                PropPanel(
                    layout = layout,
                    selectedId = selectedId,
                    modifier = Modifier.weight(1f),
                    onChange = { updated ->
                        layout = layout.copy(
                            controls = layout.controls.map {
                                if (it.id == updated.id) updated else it
                            },
                        )
                    },
                )
            }
        }

        if (!playing && lastEvent != null) {
            Text(
                text = lastEvent.orEmpty(),
                modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
                color = Color(0xFFB9C8D8),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("Añadir control") },
            text = {
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    ControlKind.entries.forEach { kind ->
                        TextButton(onClick = { createControl(kind) }, modifier = Modifier.fillMaxWidth()) {
                            Text(kind.label)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAdd = false }) { Text("Cerrar") }
            },
        )
    }

    if (showProfiles) {
        AlertDialog(
            onDismissRequest = { showProfiles = false },
            title = { Text("Perfiles de controles") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Selecciona un perfil o crea uno nuevo.")
                    ProfileBar(
                        profiles = profiles,
                        activeId = activeId,
                        onSelect = { id ->
                            save()
                            viewModel.setActiveControlProfile(game.id, id)
                            activeId = id
                            selectedId = null
                            showProperties = false
                        },
                        onAdd = {
                            save()
                            viewModel.createControlProfile(
                                game.id, "Perfil ${profiles.size + 1}",
                                ControlCodec.encode(ControlLayout()),
                            ) { id -> activeId = id }
                        },
                        onAddNeon = {
                            save()
                            viewModel.createControlProfile(
                                game.id, "Mando neón", ControlCodec.encode(DefaultNeonLayout),
                            ) { id -> activeId = id }
                        },
                        onDelete = { profile ->
                            viewModel.deleteControlProfile(profile)
                            if (profile.id == activeId) activeId = null
                        },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showProfiles = false }) { Text("Listo") } },
        )
    }

    if (showGamepad) {
        GamepadDialog(
            layout = layout,
            onDismiss = { showGamepad = false },
            onSave = { mappings -> layout = layout.copy(gamepad = mappings) },
        )
    }
}

// ---------------------------------------------------------------------------
// Bar de perfiles
// ---------------------------------------------------------------------------

@Composable
private fun ProfileBar(
    profiles: List<ControlProfileEntity>,
    activeId: Long?,
    onSelect: (Long) -> Unit,
    onAdd: () -> Unit,
    onAddNeon: () -> Unit,
    onDelete: (ControlProfileEntity) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        profiles.forEach { p ->
            FilterChip(
                selected = p.id == activeId,
                onClick = { onSelect(p.id) },
                label = { Text(p.name) },
            )
        }
        IconButton(onClick = onAdd) { Icon(Icons.Filled.Add, contentDescription = "Nuevo perfil") }
        IconButton(onClick = onAddNeon) {
            Icon(Icons.Filled.SportsEsports, contentDescription = "Nuevo perfil con mando neón")
        }
        profiles.firstOrNull { it.id == activeId }?.let { p ->
            IconButton(onClick = { onDelete(p) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Eliminar perfil")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Lienzo con los controles
// ---------------------------------------------------------------------------

@Composable
private fun CanvasArea(
    layout: ControlLayout,
    playing: Boolean,
    selectedId: String?,
    viewportAspect: Float,
    bridge: LogInputBridge,
    onEvent: (String) -> Unit,
    onMove: (id: String, x: Float, y: Float) -> Unit,
    onResize: (id: String, size: Float) -> Unit,
    onSelect: (String?) -> Unit,
    onOpenProperties: (String) -> Unit,
    onDeleteSelected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier.background(Color(0xFF14141A)),
    ) {
        val pxW = constraints.maxWidth
        val pxH = constraints.maxHeight
        val screenAspect = if (pxH > 0) pxW.toFloat() / pxH else 1f
        // Vista previa del estilo «Bandas»: 4:3 (proporción por defecto) para que
        // cada control se dibuje en su zona igual que en la partida.
        val effectiveViewport = if (viewportAspect > 0f) viewportAspect else 4f / 3f
        val viewFraction = if (screenAspect > effectiveViewport) effectiveViewport / screenAspect else 1f
        val bandFraction = ((1f - viewFraction) / 2f).coerceIn(0.13f, 0.45f)
        val hasZones = layout.controls.any { it.zone != ControlZone.SCREEN }

        if (hasZones) {
            // Guías de las bandas laterales del estilo «Bandas».
            listOf(bandFraction, 1f - bandFraction).forEach { edge ->
                Box(
                    Modifier
                        .offset { IntOffset((edge * pxW).roundToInt(), 0) }
                        .width(1.dp)
                        .height(with(density) { pxH.toDp() })
                        .background(Color(0x33FFFFFF)),
                )
            }
        }

        layout.controls.forEach { control ->
            key(control.id) {
                val latestControl by rememberUpdatedState(control)
            val rect = ControlPlacement.place(control, screenAspect, effectiveViewport)
            val wPx = (rect.width * pxW).coerceAtLeast(24f)
            val hPx = (rect.height * pxH).coerceAtLeast(24f)

            Box(
                Modifier
                    .offset { IntOffset((rect.left * pxW).roundToInt(), (rect.top * pxH).roundToInt()) }
                    .size(with(density) { wPx.toDp() }, with(density) { hPx.toDp() })
                    .then(
                        if (!playing) {
                            Modifier.pointerInput(control.id, control.zone, pxW, pxH, bandFraction) {
                                var dragX = control.x
                                var dragY = control.y
                                detectDragGestures(
                                    onDragStart = {
                                        dragX = latestControl.x
                                        dragY = latestControl.y
                                        onSelect(control.id)
                                    },
                                    onDrag = { change, drag ->
                                        change.consume()
                                        val width = when (control.zone) {
                                            ControlZone.LEFT_BAND, ControlZone.RIGHT_BAND ->
                                                (bandFraction * pxW).coerceAtLeast(1f)
                                            else -> pxW.coerceAtLeast(1).toFloat()
                                        }
                                        dragX = (dragX + drag.x / width).coerceIn(0.02f, 0.98f)
                                        dragY = (dragY + drag.y / pxH.coerceAtLeast(1).toFloat())
                                            .coerceIn(0.02f, 0.98f)
                                        onMove(control.id, dragX, dragY)
                                    },
                                )
                            }.pointerInput(control.id) {
                                detectTapGestures { onOpenProperties(control.id) }
                            }
                        } else Modifier
                    ),
            ) {
                ControlView(
                    control = control,
                    playing = playing,
                    selected = selectedId == control.id,
                    bridge = bridge,
                    onEvent = onEvent,
                )
                if (!playing && selectedId == control.id) {
                    // Asa de redimensionado
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .pointerInput(control.id, pxW) {
                                var nextSize = control.size
                                detectDragGestures(
                                    onDragStart = { nextSize = latestControl.size },
                                    onDrag = { change, drag ->
                                        change.consume()
                                        val sizeUnit = when (control.zone) {
                                            ControlZone.SCREEN -> pxH.coerceAtLeast(1).toFloat()
                                            ControlZone.LEFT_BAND, ControlZone.RIGHT_BAND ->
                                                (bandFraction * pxW).coerceAtLeast(1f)
                                            ControlZone.BOTTOM_BAR -> pxW.coerceAtLeast(1).toFloat()
                                        }
                                        nextSize = (nextSize + drag.x / sizeUnit)
                                            .coerceIn(0.05f, 0.45f)
                                        onResize(control.id, nextSize)
                                    },
                                )
                            },
                    )
                    IconButton(
                        onClick = onDeleteSelected,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .size(22.dp),
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = "Eliminar", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        }
    }
}

/** Dibuja un control según su tipo y enruta las interacciones del modo juego. */
@Composable
private fun ControlView(
    control: ControlBinding,
    playing: Boolean,
    selected: Boolean,
    bridge: LogInputBridge,
    onEvent: (String) -> Unit,
) {
    val base = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val borderW = if (selected) 2.dp else 1.dp

    when (control.kind) {
        ControlKind.BUTTON, ControlKind.MACRO -> {
            val isMacro = control.kind == ControlKind.MACRO
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(base.copy(alpha = control.opacity))
                    .border(borderW, borderColor, CircleShape)
                    .then(
                        if (playing) {
                            Modifier.pointerInput(control.id) {
                                detectTapGestures(
                                    onPress = {
                                        if (isMacro) {
                                            bridge.macro(control.macro)
                                            onEvent("Macro: ${control.macro.size} pasos")
                                        } else {
                                            control.keys.forEach { bridge.key(it, true) }
                                            onEvent("${control.label} ↓")
                                        }
                                        val released = tryAwaitRelease()
                                        if (released && !isMacro) {
                                            control.keys.forEach { bridge.key(it, false) }
                                            onEvent("${control.label} ↑")
                                        }
                                    },
                                )
                            }
                        } else Modifier
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = control.displayLabel(),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }
        }

        ControlKind.JOYSTICK -> {
            var knobX by remember(control.id) { mutableStateOf(0f) }
            var knobY by remember(control.id) { mutableStateOf(0f) }
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(base.copy(alpha = control.opacity))
                    .border(borderW, borderColor, CircleShape),
            ) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .offset { IntOffset(knobX.roundToInt(), knobY.roundToInt()) }
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.9f))
                        .border(2.dp, MaterialTheme.colorScheme.surface)
                        .then(
                            if (playing) {
                                Modifier.pointerInput(control.id) {
                                    detectDragGestures { change, drag ->
                                        change.consume()
                                        val limit = 24f
                                        knobX = (knobX + drag.x).coerceIn(-limit, limit)
                                        knobY = (knobY + drag.y).coerceIn(-limit, limit)
                                        if (control.joystickMode == JoystickMode.RELATIVE) {
                                            bridge.mouseMove(drag.x, drag.y)
                                        } else {
                                            bridge.key(com.harvey.pcruntimeparaandroid.data.controls.WineKeyMap.vkFor(android.view.KeyEvent.KEYCODE_W), knobY < -8)
                                            bridge.key(com.harvey.pcruntimeparaandroid.data.controls.WineKeyMap.vkFor(android.view.KeyEvent.KEYCODE_S), knobY > 8)
                                            bridge.key(com.harvey.pcruntimeparaandroid.data.controls.WineKeyMap.vkFor(android.view.KeyEvent.KEYCODE_A), knobX < -8)
                                            bridge.key(com.harvey.pcruntimeparaandroid.data.controls.WineKeyMap.vkFor(android.view.KeyEvent.KEYCODE_D), knobX > 8)
                                        }
                                        onEvent("Joystick (${knobX.roundToInt()}, ${knobY.roundToInt()})")
                                    }
                                }
                            } else Modifier
                        ),
                )
            }
        }

        ControlKind.DPAD -> {
            val keys = mapOf(
                "▲" to android.view.KeyEvent.KEYCODE_DPAD_UP,
                "▼" to android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                "◀" to android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                "▶" to android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            )
            Column(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = control.opacity)),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    DpadArrow("▲", Modifier.size(30.dp), playing) {
                        bridge.key(WineKeyMap.vkFor(keys["▲"]!!), true)
                        bridge.key(WineKeyMap.vkFor(keys["▲"]!!), false)
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    DpadArrow("◀", Modifier.size(30.dp), playing) {
                        bridge.key(WineKeyMap.vkFor(keys["◀"]!!), true)
                        bridge.key(WineKeyMap.vkFor(keys["◀"]!!), false)
                    }
                    Spacer(Modifier.width(34.dp))
                    DpadArrow("▶", Modifier.size(30.dp), playing) {
                        bridge.key(WineKeyMap.vkFor(keys["▶"]!!), true)
                        bridge.key(WineKeyMap.vkFor(keys["▶"]!!), false)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    DpadArrow("▼", Modifier.size(30.dp), playing) {
                        bridge.key(WineKeyMap.vkFor(keys["▼"]!!), true)
                        bridge.key(WineKeyMap.vkFor(keys["▼"]!!), false)
                    }
                }
            }
        }

        ControlKind.GESTURE -> {
            val arrow = when (control.gesture) {
                Gesture.SWIPE_UP -> "⇧"
                Gesture.SWIPE_DOWN -> "⇩"
                Gesture.SWIPE_LEFT -> "⇦"
                Gesture.SWIPE_RIGHT -> "⇨"
                Gesture.TAP -> "◉"
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(base.copy(alpha = control.opacity))
                    .border(borderW, borderColor, CircleShape)
                    .then(
                        if (playing) {
                            Modifier.pointerInput(control.id) {
                                detectTapGestures {
                                    val (dx, dy) = when (control.gesture) {
                                        Gesture.SWIPE_UP -> 0f to -80f
                                        Gesture.SWIPE_DOWN -> 0f to 80f
                                        Gesture.SWIPE_LEFT -> -80f to 0f
                                        Gesture.SWIPE_RIGHT -> 80f to 0f
                                        Gesture.TAP -> 0f to 0f
                                    }
                                    bridge.mouseMove(dx, dy)
                                    onEvent("Gesto ${control.gesture.name}")
                                }
                            }
                        } else Modifier
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(arrow, color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = MaterialTheme.typography.titleLarge.fontSize)
            }
        }

        ControlKind.TOUCHPAD -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.15f))
                    .border(borderW, borderColor)
                    .then(
                        if (playing) {
                            Modifier.pointerInput(control.id) {
                                detectTapGestures {
                                    bridge.mouseButton(1, true)
                                    onEvent("Clic izquierdo")
                                }
                            }
                        } else Modifier
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("▤", fontSize = 22.sp)
            }
        }
        ControlKind.MOUSE -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.15f))
                    .border(borderW, borderColor)
                    .then(
        if (playing) {
            Modifier.pointerInput(control.id) {
                detectTapGestures {
                    bridge.mouseButton(1, true)
                    onEvent("Clic izquierdo")
                }
            }
        } else Modifier
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("🖱", fontSize = 22.sp)
            }
        }
    }
}

@Composable
private fun DpadArrow(text: String, modifier: Modifier, playing: Boolean, onTrigger: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.8f))
            .then(
                if (playing) {
                    Modifier.pointerInput(text) {
                        detectTapGestures(onTap = { onTrigger() })
                    }
                } else Modifier
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontWeight = FontWeight.Bold)
    }
}

// ---------------------------------------------------------------------------
// Panel de propiedades del control seleccionado
// ---------------------------------------------------------------------------

@Composable
private fun PropPanel(
    layout: ControlLayout,
    selectedId: String?,
    modifier: Modifier = Modifier,
    onChange: (ControlBinding) -> Unit,
) {
    val control = layout.controls.firstOrNull { it.id == selectedId } ?: return
    Card(modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(10.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${control.kind.label} · ${control.displayLabel()}",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    onChange(control.copy(x = 0.5f, y = 0.75f, size = 0.12f))
                }) { Text("Centrar") }
            }
            Text(
                "Posición exacta (0–100 %)",
                style = MaterialTheme.typography.labelLarge,
            )
            listOf("X" to control.x, "Y" to control.y).forEach { (axis, value) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "$axis: ${(value * 1000f).roundToInt() / 10f}%",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        val moved = (value - 0.005f).coerceIn(0.02f, 0.98f)
                        onChange(if (axis == "X") control.copy(x = moved) else control.copy(y = moved))
                    }) { Text("−") }
                    TextButton(onClick = {
                        val moved = (value + 0.005f).coerceIn(0.02f, 0.98f)
                        onChange(if (axis == "X") control.copy(x = moved) else control.copy(y = moved))
                    }) { Text("+") }
                }
                Slider(
                    value = value.coerceIn(0.02f, 0.98f),
                    onValueChange = { newValue ->
                        onChange(
                            if (axis == "X") control.copy(x = newValue)
                            else control.copy(y = newValue),
                        )
                    },
                    valueRange = 0.02f..0.98f,
                )
            }
            HorizontalDivider()
            OutlinedTextField(
                value = control.label,
                onValueChange = { onChange(control.copy(label = it.take(12))) },
                label = { Text("Etiqueta") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Slider(
                value = control.size,
                onValueChange = { onChange(control.copy(size = it)) },
                valueRange = 0.05f..0.45f,
            )
            Text("Tamaño: ${(control.size * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall)
            Slider(
                value = control.opacity,
                onValueChange = { onChange(control.copy(opacity = it)) },
                valueRange = 0.1f..1f,
            )
            Text("Opacidad: ${(control.opacity * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall)

            HorizontalDivider()
            Text(
                "Zona (estilo «Bandas»: juego al centro)",
                style = MaterialTheme.typography.labelSmall,
            )
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                ControlZone.entries.forEach { zone ->
                    androidx.compose.material3.FilterChip(
                        selected = control.zone == zone,
                        onClick = { onChange(control.copy(zone = zone)) },
                        label = { Text(zone.label) },
                    )
                }
            }
            if (control.zone != ControlZone.SCREEN) {
                // En zonas de banda el alto se mide en anchos de banda; en la barra
                // inferior, en alto de pantalla.
                val range = if (control.zone == ControlZone.BOTTOM_BAR) 0.04f..0.30f else 0.2f..2.5f
                val heightValue = control.sizeY ?: control.size
                Slider(
                    value = heightValue.coerceIn(range.start, range.endInclusive),
                    onValueChange = { onChange(control.copy(sizeY = it)) },
                    valueRange = range,
                )
                Text(
                    "Alto: ${(heightValue * 100).roundToInt()}%" + if (control.sizeY == null) " (cuadrado)" else "",
                    style = MaterialTheme.typography.labelSmall,
                )
                TextButton(onClick = { onChange(control.copy(sizeY = null)) }) { Text("Cuadrado") }
            }

            when (control.kind) {
                ControlKind.BUTTON, ControlKind.MACRO -> {
                    HorizontalDivider()
                    DropdownField(
                        label = "Tecla principal",
                        value = control.keys.firstOrNull()?.let { WineKeyMap.labelForVk(it) } ?: "Ninguna",
                        options = listOf("Ninguna") + WineKeyMap.COMMON_KEYS.map { it.first },
                    ) { selected ->
                        val vk = WineKeyMap.COMMON_KEYS.firstOrNull { it.first == selected }?.third
                        onChange(control.copy(keys = if (vk != null) listOf(vk) else emptyList()))
                    }
                }
                ControlKind.MACRO -> {
                    Text("Macro (pasos)", style = MaterialTheme.typography.labelLarge)
                    control.macro.forEachIndexed { index, step ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DropdownField(
                                label = "Paso ${index + 1}",
                                value = WineKeyMap.labelForVk(step.key),
                                options = WineKeyMap.COMMON_KEYS.map { it.first },
                                modifier = Modifier.weight(1f),
                            ) { selected ->
                                val vk = WineKeyMap.COMMON_KEYS.firstOrNull { it.first == selected }?.third ?: return@DropdownField
                                val updated = control.macro.toMutableList()
                                updated[index] = step.copy(key = vk)
                                onChange(control.copy(macro = updated))
                            }
                            IconButton(onClick = {
                                onChange(control.copy(macro = control.macro.filterIndexed { i, _ -> i != index }))
                            }) { Icon(Icons.Filled.Delete, contentDescription = "Quitar paso", tint = MaterialTheme.colorScheme.error) }
                        }
                    }
                    TextButton(onClick = {
                        onChange(control.copy(macro = control.macro + MacroStep(key = control.keys.firstOrNull() ?: 0)))
                    }) { Text("+ Añadir paso") }
                }
                ControlKind.GESTURE -> {
                    DropdownField(
                        label = "Gesto",
                        value = control.gesture.name,
                        options = Gesture.entries.map { it.name },
                    ) { selected ->
                        Gesture.entries.firstOrNull { it.name == selected }?.let { onChange(control.copy(gesture = it)) }
                    }
                }
                ControlKind.JOYSTICK -> {
                    DropdownField(
                        label = "Modo",
                        value = control.joystickMode.name,
                        options = JoystickMode.entries.map { it.name },
                    ) { selected ->
                        JoystickMode.entries.firstOrNull { it.name == selected }?.let { onChange(control.copy(joystickMode = it)) }
                    }
                }
                ControlKind.TOUCHPAD -> {
                    Text(
                        "Touchpad relativo: arrastra para mover la cámara; tocar sin arrastrar = clic izquierdo.",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                else -> { }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Mapeo de gamepad físico
// ---------------------------------------------------------------------------

@Composable
private fun GamepadDialog(
    layout: ControlLayout,
    onDismiss: () -> Unit,
    onSave: (List<GamepadMapping>) -> Unit,
) {
    var mappings by remember(layout.gamepad) { mutableStateOf(layout.gamepad) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Gamepad físico") },
        text = {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Asigna cada botón del mando a una tecla o acción del ratón.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                GamepadButton.entries.forEach { button ->
                    val current = mappings.firstOrNull { it.button == button }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(button.label, modifier = Modifier.width(56.dp), fontWeight = FontWeight.Medium)
                        DropdownField(
                            label = "Acción",
                            value = (current?.action ?: GamepadAction.NONE).label,
                            options = GamepadAction.entries.map { it.label },
                            modifier = Modifier.weight(1f),
                        ) { label ->
                            val action = GamepadAction.entries.firstOrNull { it.label == label } ?: GamepadAction.NONE
                            val updated = mappings.toMutableList().apply {
                                removeAll { it.button == button }
                                if (action != GamepadAction.NONE) add(GamepadMapping(button, action, current?.key ?: 0))
                            }
                            mappings = updated
                        }
                        if (current?.action == GamepadAction.KEY) {
                            DropdownField(
                                label = "Tecla",
                                value = WineKeyMap.labelForVk(current.key),
                                options = WineKeyMap.COMMON_KEYS.map { it.first },
                                modifier = Modifier.weight(1f),
                            ) { label ->
                                val vk = WineKeyMap.COMMON_KEYS.firstOrNull { it.first == label }?.third ?: return@DropdownField
                                mappings = mappings.map {
                                    if (it.button == button) it.copy(key = vk) else it
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(mappings); onDismiss() }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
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

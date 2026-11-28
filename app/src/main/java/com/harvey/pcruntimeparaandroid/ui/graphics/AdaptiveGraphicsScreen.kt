package com.harvey.pcruntimeparaandroid.ui.graphics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.graphics.GpuCapabilityProfile
import com.harvey.pcruntimeparaandroid.data.graphics.GraphicsRoute
import com.harvey.pcruntimeparaandroid.data.graphics.RouteReadiness
import com.harvey.pcruntimeparaandroid.ui.TgSubTopBar
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass

/**
 * "Motor gráfico adaptativo" — the user-facing half of the AGB milestone.
 *
 * The default experience is two taps (calibrate / automatic configuration); the
 * evidence, blockers and raw counters stay visible but compact.
 */
@Composable
fun AdaptiveGraphicsScreen(
    onBack: (() -> Unit)? = null,
    viewModel: AdaptiveGraphicsViewModel = viewModel(factory = AdaptiveGraphicsViewModel.Factory),
) {
    val state by viewModel.ui.collectAsState()

    Scaffold(
        containerColor = Color.Transparent,
        topBar = { TgSubTopBar("Motor gráfico adaptativo", onBack = onBack) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val profile = state.profile
            val staleReasons = state.staleReasons
            when {
                profile != null -> ProfileCard(profile, state.testConfirmed)
                staleReasons != null -> StaleCard(staleReasons)
                else -> EmptyCard()
            }

            state.plan?.let { plan ->
                Text(
                    "Rutas evaluadas",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                plan.routes.forEach { route ->
                    RouteCard(route, recommended = plan.recommended == route.kind, selected = state.selectedRoute == route.kind)
                }
                if (plan.notes.isNotEmpty()) {
                    GlassCard {
                        plan.notes.forEach { note ->
                            Text("· $note", style = MaterialTheme.typography.bodySmall, color = TgColors.Secondary)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = viewModel::calibrate, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    Text(if (profile == null) "Calibrar GPU" else "Recalibrar")
                }
                OutlinedButton(
                    onClick = viewModel::autoConfigure,
                    enabled = !state.busy && profile != null,
                    modifier = Modifier.weight(1f),
                ) { Text("Automático") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = viewModel::testAcceleration, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    Text("Probar aceleración")
                }
                OutlinedButton(onClick = viewModel::restoreStable, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    Text("Restaurar")
                }
            }
            OutlinedButton(
                onClick = viewModel::testBridge,
                enabled = !state.busy && profile != null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Probar puente AGB (frame real)") }

            if (state.busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.width(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Sondeando el controlador Vulkan…", style = MaterialTheme.typography.bodySmall)
                }
            }
            state.message?.let {
                GlassCard {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = TgColors.Accent)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun GlassCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlass()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) { content() }
}

@Composable
private fun ProfileCard(profile: GpuCapabilityProfile, testConfirmed: Boolean?) {
    GlassCard {
        Text(profile.device.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Text(
            "${profile.vendor.label} · ${profile.family.label} · Vulkan ${profile.device.apiVersion}",
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
        )
        Text(
            "Driver ${profile.device.driverVersion}${profile.driver?.let { " · ${it.name}" }.orEmpty()}",
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            when (testConfirmed) {
                true -> "Aceleración física confirmada por prueba explícita"
                false -> "La última prueba no confirmó hardware"
                null -> "Aceleración física detectada en el sondeo; sin prueba de juego"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (testConfirmed == false) MaterialTheme.colorScheme.error else TgColors.Accent,
        )
        Text(
            "Capacidades declaradas: " + profile.declaredSummary().ifEmpty { listOf("ninguna destacada") }.joinToString(", "),
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
        )
        val memory = profile.memory.deviceLocalBytes
        Text(
            "Memoria local ${formatBytes(memory)} · colas ${profile.queues.count { it.graphics }} graf. · " +
                "subgroup ${profile.subgroup?.size ?: 0} · perfil ${formatBytes(profile.rawBytes.toLong())}",
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
        )
    }
}

@Composable
private fun RouteCard(route: GraphicsRoute, recommended: Boolean, selected: Boolean) {
    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                route.kind.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                route.readiness.label,
                style = MaterialTheme.typography.labelSmall,
                color = when (route.readiness) {
                    RouteReadiness.BLOCKED -> MaterialTheme.colorScheme.error
                    RouteReadiness.CANDIDATE -> TgColors.Accent
                    else -> TgColors.Secondary
                },
            )
        }
        Text(route.headline, style = MaterialTheme.typography.bodySmall, color = TgColors.Secondary)
        if (recommended || selected) {
            Text(
                if (recommended) "Recomendada por el perfil" else "Seleccionada por ti",
                style = MaterialTheme.typography.labelSmall,
                color = TgColors.Accent,
            )
        }
        route.evidence.take(3).forEach {
            Text("· $it", style = MaterialTheme.typography.labelSmall, color = TgColors.Secondary)
        }
        route.blockers.take(3).forEach {
            Text("✕ $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun StaleCard(reasons: List<String>) {
    GlassCard {
        Text("Perfil desactualizado", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFFFB020))
        Text(
            "Cambió el entorno desde la última calibración; hay que repetirla.",
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
        )
        reasons.forEach { Text("· $it", style = MaterialTheme.typography.labelSmall, color = TgColors.Secondary) }
    }
}

@Composable
private fun EmptyCard() {
    GlassCard {
        Text("Sin perfil de GPU", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        Text(
            "Calibra para leer las capacidades reales del controlador Vulkan de Android.",
            style = MaterialTheme.typography.bodySmall,
            color = TgColors.Secondary,
        )
    }
}

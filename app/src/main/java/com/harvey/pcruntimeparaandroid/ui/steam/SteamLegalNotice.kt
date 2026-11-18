package com.harvey.pcruntimeparaandroid.ui.steam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.harvey.pcruntimeparaandroid.ui.AndroidPcLegalLinks
import com.harvey.pcruntimeparaandroid.ui.openExternal

/**
 * Informational notice, NOT a Valve authorization, permission screen, legal
 * waiver, or a replacement for AndroidPC's own published privacy policy.
 *
 * All URLs below are official Valve hosts, and never include account tokens,
 * Steam IDs, QR challenges, or user-specific query parameters.
 */
internal object SteamOfficialLinks {
    const val SUBSCRIBER_AGREEMENT = "https://store.steampowered.com/subscriber_agreement/"
    const val VALVE_PRIVACY = "https://store.steampowered.com/privacy_agreement/"
    const val STEAM_GUARD_SUPPORT = "https://help.steampowered.com/faqs/view/7EFD-3CAE-64D3-1C31"
}

@Composable
internal fun SteamLegalNotice() {
    val context = LocalContext.current
    var showLinks by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Integración independiente", style = MaterialTheme.typography.titleMedium)
            Text(
                "AndroidPC no pertenece a Valve ni está patrocinada, aprobada " +
                    "o afiliada oficialmente con Steam. Esta función utiliza " +
                    "una implementación no oficial.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Para acceder a tus juegos necesitas tu propia cuenta, " +
                    "los permisos correspondientes y respetar las condiciones " +
                    "de Steam y las licencias de cada juego.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = {
                openExternal(context, AndroidPcLegalLinks.PRIVACY)
            }) { Text("Privacidad propia de AndroidPC") }
            TextButton(onClick = {
                openExternal(context, AndroidPcLegalLinks.STEAM_DISCLOSURE)
            }) { Text("Estado de la integración no oficial") }
            TextButton(onClick = { showLinks = !showLinks }) {
                Text(if (showLinks) "Ocultar enlaces oficiales" else "Leer términos y privacidad de Valve")
            }
            if (showLinks) {
                for ((label, url) in listOf(
                    "Acuerdo de Suscriptor de Steam" to SteamOfficialLinks.SUBSCRIBER_AGREEMENT,
                    "Privacidad de Valve" to SteamOfficialLinks.VALVE_PRIVACY,
                    "Ayuda oficial de Steam Guard" to SteamOfficialLinks.STEAM_GUARD_SUPPORT,
                )) {
                    TextButton(onClick = { openExternal(context, url) }) {
                        Text(label, modifier = Modifier.weight(1f, fill = false))
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Abrir enlace externo")
                    }
                }
                Text(
                    "La política de privacidad de Valve describe los servicios de Valve; " +
                        "no sustituye la política de privacidad de AndroidPC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "©2026 Valve Corporation. Steam y el logotipo de Steam son marcas " +
                        "comerciales o marcas registradas de Valve Corporation " +
                        "en EE. UU. y otros países.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

package com.harvey.pcruntimeparaandroid.data.update

import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.plugins.PluginField
import com.harvey.pcruntimeparaandroid.data.plugins.PluginManifest

/** Estado de una actualización detectada. */
enum class UpdateStatus { OK, PENDING }

/**
 * Fase 14 — Actualizador. Modelos que describen las actualizaciones
 * disponibles de motores (Wine, Box64, DXVK, VKD3D-Proton, Mesa, Turnip)
 * y de los plugins del launcher, sin necesidad de reinstalar la aplicación.
 */

/** Entrada de motor del manifiesto remoto de actualizaciones. */
data class RemoteEngineEntry(
    val kind: String,
    val version: String,
    val url: String,
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val abi: String? = null,
    val minSdk: Int = 0,
)

/** Entrada de plugin del manifiesto (metadatos y opciones actualizables). */
data class RemotePluginEntry(
    val id: String,
    val version: String,
    val name: String? = null,
    val summary: String? = null,
    val fields: List<PluginField>? = null,
)

/** Manifiesto completo de actualizaciones obtenido de la fuente remota. */
data class UpdateManifest(
    val engines: List<RemoteEngineEntry>,
    val plugins: List<RemotePluginEntry>,
)

/** Estado de un motor frente a la última versión publicada. */
data class EngineUpdate(
    val kind: EngineKind,
    val currentVersion: String?,
    val targetVersion: String?,
    val status: UpdateStatus,
    val detail: String,
) {
    val hasUpdate: Boolean get() = status == UpdateStatus.PENDING
}

/** Estado de un plugin frente a su versión publicada. */
data class PluginUpdate(
    val manifest: PluginManifest,
    val currentVersion: String,
    val targetVersion: String,
    val status: UpdateStatus,
    val hasUpdate: Boolean,
)

/** Informe completo de actualizaciones tras una comprobación. */
data class UpdateReport(
    val usingRemote: Boolean,
    val checkedAt: Long,
    val engines: List<EngineUpdate>,
    val plugins: List<PluginUpdate>,
) {
    val pendingCount: Int
        get() = engines.count { it.hasUpdate } + plugins.count { it.hasUpdate }
}
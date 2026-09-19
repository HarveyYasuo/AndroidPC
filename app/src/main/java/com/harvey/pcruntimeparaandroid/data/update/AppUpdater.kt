package com.harvey.pcruntimeparaandroid.data.update

import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.engine.EngineInstallProgress
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.engine.EngineRelease
import com.harvey.pcruntimeparaandroid.data.engine.EngineRepository
import com.harvey.pcruntimeparaandroid.data.plugins.PluginCatalog
import com.harvey.pcruntimeparaandroid.data.plugins.PluginController
import com.harvey.pcruntimeparaandroid.data.plugins.PluginOverlay
import kotlinx.coroutines.flow.first

/**
 * Fase 14 — Actualizador. Comprueba el manifiesto remoto, compara con lo
 * instalado y actualiza motores o plugins **sin reinstalar la aplicación**:
 *
 *  - Motores: descarga atómica de la nueva versión, activa y poda las
 *    anteriores (siempre se conserva la más reciente).
 *  - Plugins: aplica el overlay remoto de metadatos/opciones que deriva en
 *    el [com.harvey.pcruntimeparaandroid.data.plugins.PluginController].
 */
class AppUpdater(
    private val engineRepository: EngineRepository,
    private val pluginController: PluginController,
    private val source: UpdateSource = RemoteUpdateSource(),
) {

    /** Compara las versiones instaladas con el manifiesto remoto. */
    suspend fun check(profile: DeviceProfile): UpdateReport {
        val fetched = source.fetch()
        val manifest = fetched ?: EmbeddedUpdateSource.fetch() ?: UpdateManifest(emptyList(), emptyList())
        val installed = engineRepository.observeInstalled().first()
        val overlays = pluginController.appliedOverlays()

        val engineUpdates = EngineKind.entries.map { kind ->
            val target = manifest.engines
                .filter { it.kind == kind.id && compatible(it, profile) }
                .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
            val current = installed
                .filter { it.kind == kind.id }
                .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
            when {
                target == null -> EngineUpdate(kind, current?.version, null, UpdateStatus.OK, "Sin versión publicada")
                current?.version == target.version -> EngineUpdate(kind, current.version, target.version, UpdateStatus.OK, "Al día (v${target.version})")
                current == null -> EngineUpdate(kind, null, target.version, UpdateStatus.PENDING, "Instalar v${target.version}")
                else -> EngineUpdate(kind, current.version, target.version, UpdateStatus.PENDING, "Actualizar v${current.version} → v${target.version}")
            }
        }.sortedBy { it.kind.ordinal }

        val pluginUpdates = PluginCatalog.all.map { (id, manifestSnapshot) ->
            val remote = manifest.plugins.firstOrNull { it.id == id }
            val currentVersion = overlays[id]?.version ?: "v${manifestSnapshot.version}"
            val targetVersion = remote?.version ?: currentVersion
            PluginUpdate(
                manifest = manifestSnapshot,
                currentVersion = currentVersion,
                targetVersion = targetVersion,
                status = if (targetVersion != currentVersion) UpdateStatus.PENDING else UpdateStatus.OK,
                hasUpdate = targetVersion != currentVersion,
            )
        }.sortedBy { it.manifest.category }

        return UpdateReport(
            usingRemote = fetched != null,
            checkedAt = System.currentTimeMillis(),
            engines = engineUpdates,
            plugins = pluginUpdates,
        )
    }

    /** Reinstala el motor [kind] a la última versión publicada y poda las antiguas. */
    suspend fun updateEngine(kind: EngineKind, profile: DeviceProfile, onProgress: (EngineInstallProgress) -> Unit): Boolean {
        val fetched = source.fetch()
        val manifest = fetched ?: (EmbeddedUpdateSource.fetch() ?: return false)
        val target = manifest.engines
            .filter { it.kind == kind.id && compatible(it, profile) }
            .maxWithOrNull { a, b -> compareVersions(a.version, b.version) } ?: return false

        // 1) Descarga e instalación atómica (no-op si ya está presente).
        val installed = engineRepository.observeInstalled().first()
        if (installed.any { it.kind == kind.id && it.version == target.version }) {
            engineRepository.activate(kind.id, target.version)
            return true
        }
        val release = EngineRelease(
            kind = target.kind,
            version = target.version,
            url = target.url,
            sha256 = target.sha256,
            sizeBytes = target.sizeBytes,
            abi = target.abi,
            minSdk = target.minSdk,
        )
        engineRepository.install(release, onProgress)

        // 2) Activar la nueva versión.
        engineRepository.activate(kind.id, target.version)

        // 3) Podar versiones anteriores (libera almacenamiento).
        engineRepository.observeInstalled().first()
            .filter { it.kind == kind.id && it.version != target.version }
            .forEach { engineRepository.uninstall(kind.id, it.version) }

        engineRepository.activate(kind.id, target.version)
        return true
    }

    /** Aplica los manifiestos remotos de los plugins. Devuelve el nº de plugins actualizados. */
    suspend fun updatePlugins(profile: DeviceProfile = DeviceProfile.EMPTY): Int {
        val fetched = source.fetch()
        val manifest = fetched ?: (EmbeddedUpdateSource.fetch() ?: return 0)
        if (fetched == null) return 0
        val current = pluginController.appliedOverlays()
        val overlays = manifest.plugins.mapNotNull { entry ->
            val base = PluginCatalog.all[entry.id] ?: return@mapNotNull null
            val baseVersion = current[entry.id]?.version ?: "v${base.version}"
            if (entry.version == baseVersion) return@mapNotNull null
            entry.id to PluginOverlay(
                version = entry.version,
                name = entry.name,
                summary = entry.summary,
                fields = entry.fields,
            )
        }.toMap()
        pluginController.applyOverlays(overlays)
        return overlays.size
    }

    /** Actualiza todos los motores pendientes, y en segundo plano en memoria. */
    suspend fun updateAll(
        profile: DeviceProfile,
        onEngineProgress: (EngineKind, EngineInstallProgress) -> Unit,
    ): UpdateSummary {
        val report = check(profile)
        val engineKinds = report.engines.filter { it.hasUpdate && it.targetVersion != null }.map { it.kind }
        var enginesUpdated = 0
        for (kind in engineKinds) {
            runCatching {
                val ok = updateEngine(kind, profile) { p -> onEngineProgress(kind, p) }
                if (ok) enginesUpdated++
            }
        }
        val pluginsUpdated = updatePlugins(profile)
        return UpdateSummary(enginesUpdated, pluginsUpdated)
    }

    private fun compatible(entry: RemoteEngineEntry, profile: DeviceProfile): Boolean {
        val abiOk = entry.abi == null || profile.abis.contains(entry.abi)
        val sdkOk = entry.minSdk <= 0 || profile.androidSdk >= entry.minSdk
        return abiOk && sdkOk
    }

    /** Compara versiones segmento a segmento (numéricas), con respaldo alfabético. */
    private fun compareVersions(a: String, b: String): Int {
        val aa = a.split('.')
        val bb = b.split('.')
        for (i in 0 until maxOf(aa.size, bb.size)) {
            val x = aa.getOrNull(i)?.toIntOrNull()
            val y = bb.getOrNull(i)?.toIntOrNull()
            if (x != null && y != null) {
                if (x != y) return x.compareTo(y)
            } else {
                val xs = aa.getOrNull(i) ?: ""
                val ys = bb.getOrNull(i) ?: ""
                val cmp = xs.compareTo(ys)
                if (cmp != 0) return cmp
            }
        }
        return 0
    }
}

data class UpdateSummary(val enginesUpdated: Int, val pluginsUpdated: Int)
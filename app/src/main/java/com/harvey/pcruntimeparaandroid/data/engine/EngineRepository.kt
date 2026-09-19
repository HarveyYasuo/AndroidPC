package com.harvey.pcruntimeparaandroid.data.engine

import com.harvey.pcruntimeparaandroid.data.db.EngineVersionDao
import com.harvey.pcruntimeparaandroid.data.db.EngineVersionEntity
import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * Orquesta el ciclo de vida de los motores: catálogo (versiones
 * disponibles), estado instalado (Room) y operaciones de instalación
 * sobre almacenamiento.
 */
class EngineRepository(
    private val dao: EngineVersionDao,
    private val installer: EngineInstaller,
) {

    fun observeInstalled(): Flow<List<EngineVersionEntity>> = dao.observeAll()

    fun releasesFor(kind: EngineKind): List<EngineRelease> = EngineCatalog.releasesFor(kind)

    /**
     * Versiones del catálogo descargables en este terminal: excluye los
     * artefactos cuyo ABI o SDK mínimo no coinciden con el perfil detectado
     * (Fase 13 — Descargas Inteligentes).
     */
    fun releasesFor(kind: EngineKind, profile: DeviceProfile): List<EngineRelease> =
        releasesFor(kind).filter { release ->
            val abiOk = release.abi == null || profile.abis.contains(release.abi)
            val sdkOk = release.minSdk <= 0 || profile.androidSdk >= release.minSdk
            abiOk && sdkOk
        }

    fun latest(kind: EngineKind): EngineRelease? = EngineCatalog.latest(kind)

    /** Compatibilidad del motor con el terminal (Fase 13). */
    fun compatibility(kind: EngineKind, profile: DeviceProfile): EngineCompatibility =
        EngineCompatibilityEvaluator.evaluate(kind, profile)

    /** Plan de descarga recomendado para el terminal detectado. */
    fun plan(profile: DeviceProfile): List<EngineCompatibility> =
        EngineCompatibilityEvaluator.plan(profile)

    fun engineDir(kind: String, version: String): File = installer.engineDir(kind, version)

    val enginesRoot: File get() = installer.enginesRoot

    fun cancel(kind: String, version: String) = installer.cancel(kind, version)

    /** Instala una versión y la activa si no hay otra activa de su tipo. */
    suspend fun install(
        release: EngineRelease,
        onProgress: (EngineInstallProgress) -> Unit,
    ): EngineVersionEntity {
        val dir = installer.install(release, onProgress)
        val isActive = dao.activeCount(release.kind) == 0
        val verifiedAt = if (release.sha256.isNotBlank()) System.currentTimeMillis() else -1L
        val entity = EngineVersionEntity(
            kind = release.kind,
            version = release.version,
            url = release.url,
            sha256 = release.sha256,
            sizeBytes = installer.installedSize(release.kind, release.version),
            installPath = dir.absolutePath,
            installedAt = System.currentTimeMillis(),
            verifiedAt = verifiedAt,
            isActive = isActive,
        )
        dao.upsert(entity)
        return entity
    }

    /** Activa una versión ya instalada. */
    suspend fun activate(kind: String, version: String) {
        dao.deactivateAll(kind)
        dao.activate(kind, version)
        dao.markVerified(kind, version, System.currentTimeMillis())
    }

    suspend fun uninstall(kind: String, version: String) {
        installer.engineDir(kind, version).deleteRecursively()
        val wasActive = dao.all(kind).firstOrNull { it.version == version }?.isActive == true
        dao.delete(kind, version)
        if (wasActive) {
            dao.deactivateAll(kind)
            dao.all(kind).firstOrNull()?.let { next -> dao.activate(kind, next.version) }
        }
    }

    /** Verifica la integridad de una instalación local y actualiza su marca. */
    suspend fun verify(kind: String, version: String): Boolean {
        val dir = installer.engineDir(kind, version)
        val manifest = File(dir, ".engine-manifest")
        val ok = dir.exists() && manifest.exists().let { exists ->
            if (!exists) false else {
                val content = manifest.readText()
                content.contains("kind=$kind") && content.contains("version=$version")
            }
        }
        if (ok) {
            dao.updateSize(kind, version, installer.installedSize(kind, version))
            dao.markVerified(kind, version, System.currentTimeMillis())
        }
        return ok
    }
}
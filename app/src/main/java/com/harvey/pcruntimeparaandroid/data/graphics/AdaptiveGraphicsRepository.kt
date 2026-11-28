package com.harvey.pcruntimeparaandroid.data.graphics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Entry point used by the UI and, later, by the engine selector.
 *
 * Responsibilities:
 *  - run the (short, on-demand) native capability calibration,
 *  - persist the profile with its fingerprint,
 *  - reject stale profiles,
 *  - compute the deterministic route plan.
 *
 * Calibration is deliberately never automatic on every launch: it costs a
 * Vulkan instance plus device enumeration, so the UI calls it explicitly and the
 * cached profile is reused until the fingerprint changes.
 */
class AdaptiveGraphicsRepository(
    private val store: GraphicsCapabilityStore,
    private val probe: (GraphicsFingerprint) -> GpuCapabilityProfile = { fingerprint ->
        AgbVulkanProfiler.profile(fingerprint, System.currentTimeMillis())
    },
) {

    private val decisionFile = File(store.directory, "agb_selection.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /** Cached profile that is still valid for the current environment. */
    fun cachedProfile(): GpuCapabilityProfile? =
        store.load()?.takeIf { store.invalidationReason(it) == null }

    fun staleProfile(): GpuCapabilityProfile? =
        store.load()?.takeIf { store.invalidationReason(it) != null }

    fun invalidation(profile: GpuCapabilityProfile): List<String>? = store.invalidationReason(profile)

    suspend fun calibrate(): GpuCapabilityProfile = withContext(Dispatchers.IO) {
        val profile = probe(store.environmentFingerprint())
        if (profile.profiled) store.save(profile)
        profile
    }

    fun plan(profile: GpuCapabilityProfile?): AdaptiveGraphicsPlan = AdaptiveGraphicsRouter.plan(profile)

    /** Records the route the user accepted, without touching runtime files yet. */
    fun rememberSelection(profile: GpuCapabilityProfile, kind: GraphicsRouteKind) {
        runCatching {
            decisionFile.parentFile?.mkdirs()
            decisionFile.writeText(
                json.encodeToString(GraphicsSelection.serializer(), GraphicsSelection(kind, profile.fingerprint)),
            )
        }
    }

    fun selectedRoute(profile: GpuCapabilityProfile): GraphicsRouteKind? = runCatching {
        if (!decisionFile.isFile) return null
        val stored = json.decodeFromString(GraphicsSelection.serializer(), decisionFile.readText())
        stored.route.takeIf { stored.fingerprint.matches(profile.fingerprint) }
    }.getOrNull()

    /** Snapshot accepted by the user as the fallback configuration. */
    fun promoteToStable(profile: GpuCapabilityProfile) = store.saveStable(profile)

    /** Restores the stable snapshot. Returns false when none was stored. */
    fun restoreStable(): Boolean {
        val stable = store.loadStable() ?: return false
        store.save(stable)
        return true
    }

    fun forget() {
        store.clear()
        runCatching { decisionFile.delete() }
    }
}

@Serializable
private data class GraphicsSelection(
    val route: GraphicsRouteKind,
    val fingerprint: GraphicsFingerprint,
)

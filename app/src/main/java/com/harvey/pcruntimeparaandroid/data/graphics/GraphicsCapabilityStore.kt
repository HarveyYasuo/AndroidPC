package com.harvey.pcruntimeparaandroid.data.graphics

import android.content.Context
import android.os.Build
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persistent storage for the AGB capability profile.
 *
 * The profile is reused only while its fingerprint still matches the current
 * environment. When the driver, Android build, runtime graphics stack, backend
 * or the profiler itself changes, [invalidationReason] reports why and the UI
 * must recalibrate instead of trusting stale numbers.
 */
class GraphicsCapabilityStore(
    context: Context,
    private val runtimeId: String = "prort+wine+box64",
    private val backendId: String = "android-vulkan-native",
) {

    private val appContext = context.applicationContext

    /** Directory used for AGB state; also used by the repository for its selection. */
    val directory = File(appContext.filesDir, "graphics")

    private val profileFile = File(directory, "agb_capability_profile.json")
    private val stableFile = File(directory, "agb_capability_stable.json")

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    /** Environment half of the fingerprint. Vendor/API/driver come from the probe. */
    fun environmentFingerprint(): GraphicsFingerprint = GraphicsFingerprint(
        profilerSchema = GpuCapabilityProfile.SCHEMA,
        androidSdk = Build.VERSION.SDK_INT,
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        androidBuildId = Build.ID.orEmpty(),
        runtimeId = runtimeId,
        backendId = backendId,
    )

    fun load(): GpuCapabilityProfile? = read(profileFile)

    fun loadStable(): GpuCapabilityProfile? = read(stableFile)

    fun save(profile: GpuCapabilityProfile) {
        write(profileFile, profile)
    }

    /** Snapshot explicitly accepted by the user as the fallback configuration. */
    fun saveStable(profile: GpuCapabilityProfile) {
        write(stableFile, profile)
    }

    fun clear() {
        runCatching { profileFile.delete() }
        runCatching { stableFile.delete() }
    }

    /**
     * Returns null when the stored profile is still valid for this environment,
     * or the concrete list of changes that force a recalibration.
     */
    fun invalidationReason(profile: GpuCapabilityProfile): List<String>? {
        val current = environmentFingerprint()
        val stored = profile.fingerprint
        val sameEnvironment = stored.profilerSchema == current.profilerSchema &&
            stored.androidSdk == current.androidSdk &&
            stored.androidRelease == current.androidRelease &&
            stored.androidBuildId == current.androidBuildId &&
            stored.runtimeId == current.runtimeId &&
            stored.backendId == current.backendId
        return if (sameEnvironment) null else stored.describeChanges(current)
    }

    private fun read(file: File): GpuCapabilityProfile? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(GpuCapabilityProfile.serializer(), file.readText()) }
            .getOrNull()
    }

    private fun write(file: File, profile: GpuCapabilityProfile) {
        runCatching {
            directory.mkdirs()
            file.writeText(json.encodeToString(GpuCapabilityProfile.serializer(), profile))
        }
    }
}

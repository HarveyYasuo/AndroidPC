package com.harvey.pcruntimeparaandroid.data.graphics

/**
 * JNI bridge to the AGB native capability probe. It loads the same native
 * library used by [com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe]
 * but calls a separate entry point that returns the full capability document.
 *
 * The probe never loads a custom ICD; it asks Android's own libvulkan.so.
 */
internal object AgbVulkanProfiler {

    private val libraryReady: Boolean by lazy {
        try {
            System.loadLibrary("androidpc_gpu_probe")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private external fun runNative(): String

    /** Raw `key=value` document, or a synthetic failure document. */
    fun rawProfile(): String {
        if (!libraryReady) return "status=UNAVAILABLE\nerror=native_library_missing"
        return try {
            runNative()
        } catch (_: UnsatisfiedLinkError) {
            "status=UNAVAILABLE\nerror=jni_entry_missing"
        } catch (error: Exception) {
            "status=ERROR\nerror=" + error.javaClass.simpleName
        }
    }

    fun profile(fingerprint: GraphicsFingerprint, capturedAtEpochMs: Long): GpuCapabilityProfile =
        GpuCapabilityParser.parse(rawProfile(), fingerprint, capturedAtEpochMs)
}

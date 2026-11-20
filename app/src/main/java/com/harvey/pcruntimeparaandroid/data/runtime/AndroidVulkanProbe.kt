package com.harvey.pcruntimeparaandroid.data.runtime

/**
 * Native Android Vulkan probe via the platform's libvulkan.so, not Mesa/PRoot.
 * A positive result proves an Android Vulkan logical device can be created;
 * it does NOT prove that Wine/DXVK can see the same GPU.
 */
internal data class AndroidVulkanResult(
    val status: String,
    val deviceName: String?,
    val apiVersion: String?,
    val diagnostic: String,
    val vendorId: UInt?,
    val deviceId: UInt?,
) {
    val hardwareConfirmed: Boolean get() = status == "HARDWARE"
}

internal object AndroidVulkanProbe {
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

    fun probe(): AndroidVulkanResult {
        if (!libraryReady) {
            return parse("UNAVAILABLE|native_library_missing")
        }
        val raw = try {
            runNative()
        } catch (_: UnsatisfiedLinkError) {
            "UNAVAILABLE|jni_entry_missing"
        } catch (error: Exception) {
            "ERROR|native_exception=" + error.javaClass.simpleName
        }
        return parse(raw)
    }

    /** Kept pure for JVM tests, independent of Android/JNI availability. */
    fun parse(raw: String): AndroidVulkanResult {
        val safe = raw.take(512).replace(Regex("""[\r\n]"""), " ")
        val parts = safe.split('|')
        val status = parts.firstOrNull().orEmpty()
        val fields = parts.drop(1).mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.take(i) to part.drop(i + 1)
        }.toMap()
        val name = fields["name"]?.takeIf { it.isNotBlank() }
        val validStatus = status == "HARDWARE" && name != null &&
            fields["type"] in setOf("1", "2") &&
            !HardwareGpuPolicy.rejectSoftwareName(name) &&
            fields["api"]?.matches(Regex("""\d+\.\d+\.\d+""")) == true
        return AndroidVulkanResult(
            status = if (validStatus) "HARDWARE" else if (status == "HARDWARE") "INVALID" else status,
            deviceName = if (validStatus) name else null,
            apiVersion = if (validStatus) fields["api"] else null,
            diagnostic = safe,
            vendorId = if (validStatus) fields["vendor"]?.toUIntOrNull() else null,
            deviceId = if (validStatus) fields["device"]?.toUIntOrNull() else null,
        )
    }
}

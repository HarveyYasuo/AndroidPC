package com.harvey.pcruntimeparaandroid.data.graphics

/**
 * JNI bridge to the AGB native host and its Bionic self test.
 *
 * [startHost] runs the bridge listener inside the app process using Android's
 * own `libvulkan.so`; [selfTest] drives the same wire protocol the glibc ICD
 * uses, so the transport and the Mali rendering path can be validated before
 * involving PRoot.
 */
internal object AgbBridge {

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

    private external fun startHost(socketPath: String): Int
    private external fun stopHost(): Int
    private external fun hostRunning(): Int
    private external fun selfTestNative(socketPath: String, ppmPath: String): String
    private external fun physicalSummary(): String

    fun start(socketPath: String): Boolean =
        libraryReady && startHost(socketPath) == 0

    fun stop() {
        if (libraryReady) runCatching { stopHost() }
    }

    fun running(): Boolean = libraryReady && hostRunning() == 1

    fun selfTest(socketPath: String, ppmPath: String): String =
        if (!libraryReady) "AGB|fail=native-library" else runCatching { selfTestNative(socketPath, ppmPath) }
            .getOrElse { "AGB|fail=jni|error=${it.javaClass.simpleName}" }

    fun physical(): String =
        if (!libraryReady) "AGB|fail=native-library" else runCatching { physicalSummary() }
            .getOrElse { "AGB|fail=jni|error=${it.javaClass.simpleName}" }
}

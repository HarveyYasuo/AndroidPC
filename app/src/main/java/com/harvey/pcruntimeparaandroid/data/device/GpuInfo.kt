package com.harvey.pcruntimeparaandroid.data.device

/**
 * Familia de GPU identificada a partir del vendor/renderer de OpenGL ES.
 * Condiciona qué drivers de Vulkan son descargables (Turnip solo Adreno,
 * Mamalikon para Mali, llvmpipe para software, etc.).
 */
enum class GpuFamily { ADRENO, MALI, POWERVR, NVIDIA, INTEL, TEGRA, SOFTWARE, OTHER }

/**
 * Parámetros de la GPU leídos directamente de OpenGL ES a través de un
 * contexto EGL efímero (Fase 13).
 */
data class GpuInfo(
    val vendor: String?,
    val renderer: String?,
    val version: String?,
) {
    /** Familia clasificada a partir del vendor/renderer. */
    val family: GpuFamily
        get() = GpuClassifier.classify(vendor, renderer)
}

object GpuClassifier {
    fun classify(vendor: String?, renderer: String?): GpuFamily {
        val text = listOfNotNull(vendor, renderer)
            .joinToString(" ")
            .lowercase()
        // ANGLE puede ser hardware o software. Solo indicar SOFTWARE cuando
        // el renderer expone explícitamente un rasterizador por CPU.
        val actualRenderer = renderer.orEmpty().lowercase()
        return when {
            listOf("llvmpipe", "lavapipe", "softpipe", "swrast", "swiftshader")
                .any { it in actualRenderer } -> GpuFamily.SOFTWARE
            "adreno" in text -> GpuFamily.ADRENO
            "mali" in text -> GpuFamily.MALI
            "powervr" in text -> GpuFamily.POWERVR
            "tegra" in text -> GpuFamily.TEGRA
            "nvidia" in text -> GpuFamily.NVIDIA
            "intel" in text -> GpuFamily.INTEL
            listOf("llvmpipe", "lavapipe", "softpipe", "swrast", "swiftshader")
                .any { it in text } -> GpuFamily.SOFTWARE
            else -> GpuFamily.OTHER
        }
    }
}
package com.harvey.pcruntimeparaandroid.data.engine

import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.device.GpuFamily

/** Estado de compatibilidad de un motor con el terminal detectado. */
enum class CompatibilityStatus {
    REQUIRED,
    RECOMMENDED,
    OPTIONAL,
    NOT_SUPPORTED,
}

/**
 * Verdict de compatibilidad de un motor con el [DeviceProfile] detectado
 * (Fase 13). Combina reglas de arquitectura, SoC, GPU, memoria y Android
 * para decidir qué componentes son descargables y cuál es el motivo.
 */
data class EngineCompatibility(
    val kind: EngineKind,
    val status: CompatibilityStatus,
    /** Texto corto para la insignia (p. ej. "Adreno"). */
    val badge: String,
    /** Resumen de una línea del motivo. */
    val summary: String,
    /** Explicación detallada para la tarjeta. */
    val detail: String,
) {
    val isSupported: Boolean get() = status != CompatibilityStatus.NOT_SUPPORTED
}

/**
 * Evalúa las compatibilidades de cada motor con el dispositivo detectado
 * (Fase 13). Las reglas combinan arquitectura (arm64/x86_64/32 bits),
 * familia de GPU (y su Vulkan por hardware), memoria y versión de Android.
 */
object EngineCompatibilityEvaluator {

    private const val TURNIP_MIN_SDK = 28
    private const val VKD3D_MIN_SDK = 30

    fun evaluate(profile: DeviceProfile): List<EngineCompatibility> =
        EngineKind.entries.map { evaluate(it, profile) }

    /** Decide la compatibilidad de un motor individual. */
    fun evaluate(kind: EngineKind, profile: DeviceProfile): EngineCompatibility {
        val abi64 = profile.isArm64 || profile.isX86_64
        return when (kind) {
            EngineKind.WINE -> wine(kind, abi64)
            EngineKind.BOX64 -> box64(kind, profile)
            EngineKind.DXVK -> d3d(kind, abi64, profile, "D3D 9/10/11")
            EngineKind.VKD3D -> d3d(kind, abi64, profile, "D3D 12", VKD3D_MIN_SDK)
            EngineKind.MESA -> mesa(kind, abi64, profile)
            EngineKind.TURNIP -> turnip(kind, profile)
        }
    }

    /** Plan de instalación recomendado: motores compatibles en orden de dependencia. */
    fun plan(profile: DeviceProfile): List<EngineCompatibility> =
        EngineKind.entries
            .sortedBy { INSTALL_ORDER[it] ?: Int.MAX_VALUE }
            .map { evaluate(it, profile) }
            .filter { it.isSupported }

    // ------------------------------------------------------------------
    //  Reglas por motor
    // ------------------------------------------------------------------

    private fun wine(kind: EngineKind, abi64: Boolean) = if (abi64) {
        required(
            kind, "Requerido", "Núcleo de la capa de compatibilidad.",
            "Wine ejecuta los EXE de Windows. Tu procesador de 64 bits es compatible.",
        )
    } else {
        notSupported(
            kind, "32 bits", "Wine no funciona en 32 bits.",
            "Los binarios de Wine exigen arm64 o x86_64; un dispositivo ARM de 32 bits no puede usarlos.",
        )
    }

    private fun box64(kind: EngineKind, profile: DeviceProfile) = when {
        profile.isArm64 -> required(
            kind, "Requerido", "Emula x86_64 sobre ARM64.",
            "Junto a Wine convierte el binario x86_64 del juego a instrucciones de tu procesador.",
        )
        profile.isX86_64 -> optional(
            kind, "Innecesario", "En x86_64 Wine corre nativo.",
            "Tu dispositivo ya es x86_64, así que Wine no necesita emulador.",
        )
        else -> notSupported(
            kind, "32 bits", "Requiere arm64 o x86_64.",
            "Box64 necesita un procesador de 64 bits y la arquitectura principal no lo es.",
        )
    }

    /** DXVK (D3D 9/10/11) y VKD3D-Proton (D3D 12): traducción a Vulkan. */
    private fun d3d(
        kind: EngineKind,
        abi64: Boolean,
        profile: DeviceProfile,
        label: String,
        minSdk: Int = 0,
    ): EngineCompatibility {
        if (!abi64) {
            return notSupported(
                kind, "32 bits", "$label requiere 64 bits.",
                "Las traducciones D3D→Vulkan necesitan el proceso Wine de 64 bits.",
            )
        }
        if (profile.gpu?.family == GpuFamily.SOFTWARE) {
            return notSupported(
                kind, "Software", "Sin Vulkan por hardware.",
                "El render por software (llvmpipe/ANGLE) no alcanza para $label.",
            )
        }
        if (minSdk > 0 && profile.androidSdk < minSdk) {
            return optional(
                kind, "Vulkan", "$label disponible en Android 11+.",
                "Tu versión (${androidLabel(profile)}) limita $label; se puede instalar igualmente.",
            )
        }
        return recommended(
            kind, "Vulkan", "$label a Vulkan.",
            "GPU ${gpuName(profile)} · ${androidLabel(profile)}.",
        )
    }

    private fun mesa(kind: EngineKind, abi64: Boolean, profile: DeviceProfile) = when {
        profile.gpu?.family == GpuFamily.MALI -> required(
            kind, "Mali", "Drivers Vulkan/OpenGL para tu GPU.",
            "En Mali, Mesa aporta el driver Vulkan (panvk) y llvmpipe como respaldo.",
        )
        profile.gpu?.family == GpuFamily.ADRENO -> recommended(
            kind, "Adreno", "Render de respaldo + llvmpipe.",
            "Turnip cubre Vulkan en Adreno; Mesa aporta el driver de respaldo y llvmpipe.",
        )
        profile.gpu?.family == GpuFamily.SOFTWARE -> required(
            kind, "Software", "llvmpipe es tu renderizador.",
            "Sin GPU dedicada, Mesa (llvmpipe) es el renderizador disponible.",
        )
        !abi64 -> recommended(
            kind, "Respaldo", "Driver Vulkan de respaldo.",
            "Mesa aporta Vulkan de respaldo incluso en 32 bits (llvmpipe).",
        )
        else -> recommended(
            kind, "Respaldo", "Driver Vulkan de respaldo.",
            "Mesa aporta panvk/llvmpipe además de los drivers del fabricante.",
        )
    }

    private fun turnip(kind: EngineKind, profile: DeviceProfile) = when {
        profile.gpu?.family != GpuFamily.ADRENO -> notSupported(
            kind, "No es Adreno", "Turnip solo es para GPU Adreno.",
            "Tu GPU es de otra familia; usa Mesa (panvk/llvmpipe) para Vulkan.",
        )
        profile.androidSdk < TURNIP_MIN_SDK -> notSupported(
            kind, "Android bajo", "Requiere Android 9 (API 28) como mínimo.",
            "El driver Vulkan Turnip es estable solo desde Android 9 en adelante.",
        )
        else -> recommended(
            kind, "Adreno", "Vulkan nativo para tu GPU.",
            "Turnip es el driver Vulkan de Mesa para Adreno: mejor rendimiento y compatibilidad D3D.",
        )
    }

    // ------------------------------------------------------------------
    //  Constructores
    // ------------------------------------------------------------------

    private fun required(kind: EngineKind, badge: String, summary: String, detail: String) =
        EngineCompatibility(kind, CompatibilityStatus.REQUIRED, badge, summary, detail)

    private fun recommended(kind: EngineKind, badge: String, summary: String, detail: String) =
        EngineCompatibility(kind, CompatibilityStatus.RECOMMENDED, badge, summary, detail)

    private fun optional(kind: EngineKind, badge: String, summary: String, detail: String) =
        EngineCompatibility(kind, CompatibilityStatus.OPTIONAL, badge, summary, detail)

    private fun notSupported(kind: EngineKind, badge: String, summary: String, detail: String) =
        EngineCompatibility(kind, CompatibilityStatus.NOT_SUPPORTED, badge, summary, detail)

    private fun gpuName(profile: DeviceProfile): String =
        profile.gpu?.renderer ?: "desconocida"

    private fun androidLabel(profile: DeviceProfile): String =
        if (profile.androidSdk > 0) "API ${profile.androidSdk}" else "API ?"

    private val INSTALL_ORDER = mapOf(
        EngineKind.WINE to 0,
        EngineKind.BOX64 to 1,
        EngineKind.MESA to 2,
        EngineKind.TURNIP to 3,
        EngineKind.DXVK to 4,
        EngineKind.VKD3D to 5,
    )
}
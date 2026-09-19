package com.harvey.pcruntimeparaandroid.data.device

import android.os.Build

/**
 * Modelo del terminal detectado por [DeviceDetector] (Fase 13 — Descargas
 * Inteligentes).
 *
 * Agrupa las cinco dimensiones que condicionan qué componentes gráficos y de
 * compatibilidad descargar:
 *  - Arquitectura ([abi] / [isArm64] / [isX86_64])
 *  - GPU ([gpu])
 *  - CPU/SoC ([socManufacturer], [socModel], [cores])
 *  - Memoria ([totalMemoryBytes])
 *  - Sistema ([androidSdk], [androidRelease])
 */
data class DeviceProfile(
    val abis: List<String>,
    val isArm64: Boolean,
    val isX86_64: Boolean,
    val cores: Int,
    val totalMemoryBytes: Long,
    val androidSdk: Int,
    val androidRelease: String,
    val socManufacturer: String,
    val socModel: String,
    val hardware: String,
    val gpu: GpuInfo?,
) {
    val primaryAbi: String get() = abis.firstOrNull() ?: "unknown"

    val totalMemoryGb: Double
        get() = if (totalMemoryBytes > 0) totalMemoryBytes / (1024.0 * 1024.0 * 1024.0) else 0.0

    val gpuLabel: String
        get() = gpu?.let { "${it.renderer} · ${it.vendor}" } ?: "desconocida"

    val socLabel: String
        get() = buildString {
            if (socManufacturer.isNotBlank()) append(socManufacturer)
            if (socModel.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append(socModel)
            }
            if (isEmpty()) {
                if (hardware.isNotBlank()) append(hardware) else append(Build.MODEL)
            }
        }

    /** Versión de Android legible (p.ej. "14 (API 34)"). */
    val androidLabel: String
        get() = if (androidSdk > 0) "$androidRelease (API $androidSdk)" else androidRelease

    companion object {
        /** Perfil defectuoso usado mientras la detección no ha terminado. */
        val EMPTY = DeviceProfile(
            abis = emptyList(),
            isArm64 = false,
            isX86_64 = false,
            cores = 0,
            totalMemoryBytes = 0L,
            androidSdk = 0,
            androidRelease = "",
            socManufacturer = "",
            socModel = "",
            hardware = "",
            gpu = null,
        )
    }
}
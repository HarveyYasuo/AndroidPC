package com.harvey.pcruntimeparaandroid.data.engine

/**
 * Motores y bibliotecas gestionables por el Gestor de Componentes.
 * Cada uno agrupa varias versiones descargables e instalables.
 */
enum class EngineKind(
    val id: String,
    val displayName: String,
    val description: String,
) {
    WINE(
        id = "wine",
        displayName = "Wine",
        description = "Capa de compatibilidad para ejecutar aplicaciones Windows sobre Linux/Android.",
    ),
    BOX64(
        id = "box64",
        displayName = "Box64",
        description = "Emulador x86_64 en espacio de usuario con dynarec para ARM64.",
    ),
    DXVK(
        id = "dxvk",
        displayName = "DXVK",
        description = "Traducción de Direct3D 9/10/11 a Vulkan para Wine.",
    ),
    VKD3D(
        id = "vkd3d-proton",
        displayName = "VKD3D-Proton",
        description = "Implementación de Direct3D 12 sobre Vulkan (rama de Proton).",
    ),
    MESA(
        id = "mesa",
        displayName = "Mesa3D",
        description = "Drivers gráficos de código abierto (Vulkan y OpenGL) para el host.",
    ),
    TURNIP(
        id = "turnip",
        displayName = "Turnip (Freedreno)",
        description = "Driver Vulkan de Mesa para GPU Adreno (Qualcomm).",
    ),
}
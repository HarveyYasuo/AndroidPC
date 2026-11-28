package com.harvey.pcruntimeparaandroid.data.graphics

/** Candidate graphics paths known to AndroidPC. */
enum class GraphicsRouteKind(val label: String) {
    AGB_NATIVE("Puente AGB (Vulkan nativo)"),
    PANVK_KBASE("PanVK-kbase"),
    TURNIP("Turnip"),
    SYSTEM_VULKAN("Vulkan del sistema + Xvfb"),
}

enum class RouteReadiness(val label: String) {
    /** Physically available path that still needs a proven end-to-end test. */
    EXPERIMENTAL("experimental"),
    /** Meets every documented requirement of the driver; can be selected. */
    CANDIDATE("candidata"),
    /** Reference path already used by AndroidPC, kept as fallback. */
    BASELINE("base estable"),
    /** A hard requirement is missing; must not be offered. */
    BLOCKED("bloqueada"),
}

data class GraphicsRoute(
    val kind: GraphicsRouteKind,
    val readiness: RouteReadiness,
    val headline: String,
    val evidence: List<String> = emptyList(),
    val blockers: List<String> = emptyList(),
)

data class AdaptiveGraphicsPlan(
    val routes: List<GraphicsRoute>,
    val recommended: GraphicsRouteKind?,
    val accelerationAvailable: Boolean,
    val notes: List<String> = emptyList(),
)

/**
 * Deterministic route selection. No AI, no network: the same profile always
 * yields the same plan, and the reasons are shown to the user.
 *
 * It never promotes a route to "verified" by name alone. AGB stays experimental
 * until the guest transport proves it, and the Mesa paths are only candidates
 * based on vendor/architecture evidence plus the capability requirements their
 * drivers document.
 */
object AdaptiveGraphicsRouter {

    fun plan(profile: GpuCapabilityProfile?): AdaptiveGraphicsPlan {
        if (profile == null) {
            return AdaptiveGraphicsPlan(
                routes = emptyList(),
                recommended = null,
                accelerationAvailable = false,
                notes = listOf("Sin perfil de GPU: calibra el motor gráfico para detectar capacidades."),
            )
        }
        if (!profile.profiled) {
            return AdaptiveGraphicsPlan(
                routes = listOf(
                    GraphicsRoute(
                        kind = GraphicsRouteKind.SYSTEM_VULKAN,
                        readiness = RouteReadiness.BLOCKED,
                        headline = "Vulkan de Android no confirmado",
                        blockers = listOf("estado del sondeo: ${profile.status}") + profile.diagnostics,
                    )
                ),
                recommended = null,
                accelerationAvailable = false,
                notes = listOf("La GPU física no respondió al sondeo; no se propone ninguna ruta acelerada."),
            )
        }

        val notes = mutableListOf<String>()
        notes += "Android Vulkan Profiles oficiales: integración pendiente; todavía no clasifican rutas."
        val hasGraphicsQueue = profile.queues.any { it.graphics }
        val hasComputeQueue = profile.queues.any { it.compute }

        // ---- AGB native host bridge --------------------------------------
        // Only a verified importability answer counts here: an advertised
        // extension or a declared fd handle type does not prove the transport.
        val agbBlockers = mutableListOf<String>()
        if (!profile.supportsAtLeast(1, 1)) agbBlockers += "requiere Vulkan 1.1 (tiene ${profile.device.apiVersion})"
        if (!hasGraphicsQueue) agbBlockers += "sin cola gráfica"
        val ahbVerified = profile.ahb?.importable == true
        if (!ahbVerified) agbBlockers += "AHardwareBuffer sin importación de buffers verificada"
        val externalSync = profile.feature("timelineSemaphore") || profile.capability("externalSemaphoreFd")
        if (!externalSync) agbBlockers += "sin semáforos externos ni timeline semaphores"
        val agbEvidence = buildList {
            add("Vulkan ${profile.device.apiVersion} · ${profile.device.name}")
            profile.ahb?.takeIf { it.importable }?.let {
                add("AHardwareBuffer importable verificado (buffers 0x%08X)".format(it.compatibleHandles))
            }
            profile.ahb?.takeIf { it.imageImportable }?.let {
                add("AHardwareBuffer importable verificado (imágenes 0x%08X)".format(it.imageCompatibleHandles))
            }
            if (profile.capability("externalSemaphoreFd")) add("semáforo opaco por fd verificado")
            if (profile.feature("timelineSemaphore")) add("timeline semaphores")
            if (profile.feature("dynamicRendering")) add("dynamic rendering")
            if (hasComputeQueue) add("cola de cómputo separada disponible")
        }
        val agb = GraphicsRoute(
            kind = GraphicsRouteKind.AGB_NATIVE,
            readiness = if (agbBlockers.isEmpty()) RouteReadiness.EXPERIMENTAL else RouteReadiness.BLOCKED,
            headline = if (agbBlockers.isEmpty()) {
                "Cumple los requisitos del puente; transporte invitado en desarrollo"
            } else {
                "No cumple los requisitos del puente"
            },
            evidence = agbEvidence,
            blockers = agbBlockers,
        )

        // ---- PanVK-kbase --------------------------------------------------
        val panvkBlockers = mutableListOf<String>()
        val panvkReadiness = when {
            profile.vendor != GpuVendor.ARM_MALI -> {
                panvkBlockers += "solo aplica a GPU ARM Mali"
                RouteReadiness.BLOCKED
            }
            profile.family == GpuArchitectureFamily.MALI_MIDGARD -> {
                panvkBlockers += "PanVK cubre Bifrost y Valhall; esta GPU es Midgard"
                RouteReadiness.BLOCKED
            }
            profile.family == GpuArchitectureFamily.MALI_BIFROST ||
                profile.family == GpuArchitectureFamily.MALI_VALHALL -> {
                if (!profile.feature("textureCompressionASTC_LDR")) {
                    notes += "Mali sin ASTC declarado: revisar transcodificación de texturas."
                }
                RouteReadiness.CANDIDATE
            }
            else -> {
                panvkBlockers += "arquitectura Mali sin clasificar; requiere prueba física"
                RouteReadiness.EXPERIMENTAL
            }
        }
        if (panvkBlockers.isEmpty() && !profile.supportsAtLeast(1, 0)) {
            panvkBlockers += "sin Vulkan utilizable"
        }
        val panvk = GraphicsRoute(
            kind = GraphicsRouteKind.PANVK_KBASE,
            readiness = if (panvkBlockers.isNotEmpty() && panvkReadiness == RouteReadiness.CANDIDATE) {
                RouteReadiness.BLOCKED
            } else panvkReadiness,
            headline = when (panvkReadiness) {
                RouteReadiness.CANDIDATE -> "Camino Mesa recomendado para ${profile.device.name}"
                RouteReadiness.EXPERIMENTAL -> "Mali sin clasificar: probar antes de adoptar"
                else -> "No aplicable a esta GPU"
            },
            evidence = buildList {
                add("${profile.vendor.label} · ${profile.family.label}")
                add("compatibilidad por arquitectura; pendiente de prueba física en este equipo")
                add("driver ${profile.device.driverVersion}")
                profile.formats["ASTC_8x8_UNORM_BLOCK"]?.let { add(if (it) "ASTC nativo" else "sin ASTC nativo") }
            },
            blockers = panvkBlockers,
        )

        // ---- Turnip -------------------------------------------------------
        val turnipBlockers = mutableListOf<String>()
        val turnipReadiness = when {
            profile.vendor != GpuVendor.QUALCOMM_ADRENO -> {
                turnipBlockers += "solo aplica a Qualcomm Adreno"
                RouteReadiness.BLOCKED
            }
            !hasGraphicsQueue -> {
                turnipBlockers += "sin cola gráfica"
                RouteReadiness.BLOCKED
            }
            else -> RouteReadiness.CANDIDATE
        }
        val turnip = GraphicsRoute(
            kind = GraphicsRouteKind.TURNIP,
            readiness = turnipReadiness,
            headline = if (turnipReadiness == RouteReadiness.CANDIDATE) {
                "Camino Mesa para Adreno"
            } else "No aplicable a esta GPU",
            evidence = buildList {
                add("${profile.vendor.label} · ${profile.family.label}")
                add("compatibilidad por arquitectura; pendiente de prueba física en este equipo")
                if (profile.feature("textureCompressionASTC_LDR")) add("ASTC nativo")
                if (profile.feature("shaderFloat16")) add("FP16")
            },
            blockers = turnipBlockers,
        )

        val baseline = GraphicsRoute(
            kind = GraphicsRouteKind.SYSTEM_VULKAN,
            readiness = RouteReadiness.BASELINE,
            headline = "Vulkan nativo de Android (presente) con Xvfb",
            evidence = buildList {
                add("${profile.device.name} · Vulkan ${profile.device.apiVersion}")
                if (hasGraphicsQueue) add("cola gráfica disponible")
                profile.ids.deviceUuid?.let { add("UUID de dispositivo registrado") }
            },
        )

        val routes = listOf(agb, panvk, turnip, baseline)
        // AGB is never auto-recommended while the guest transport is unproven.
        val recommended = routes.firstOrNull { it.readiness == RouteReadiness.CANDIDATE }?.kind
            ?: GraphicsRouteKind.SYSTEM_VULKAN

        return AdaptiveGraphicsPlan(
            routes = routes,
            recommended = recommended,
            accelerationAvailable = true,
            notes = notes,
        )
    }
}

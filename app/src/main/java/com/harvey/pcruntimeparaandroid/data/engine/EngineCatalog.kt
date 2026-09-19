package com.harvey.pcruntimeparaandroid.data.engine

/**
 * Catálogo de versiones disponibles por motor. Es una instantánea embebida;
 * en producción se sustituirá por un manifiesto JSON remoto con SHA-256
 * de cada artefacto y una representación mejorada de distribución.
 *
 * Las entradas apuntan a artefactos reales de los repositorios oficiales.
 * Cuando un artefacto no expone suma estable, `sha256` queda vacío y la
 * verificación de integridad se basa en el manifiesto de instalación local.
 */
object EngineCatalog {

    private val RELEASES: List<EngineRelease> = listOf(
        // NOTA DE DISEÑO: Wine y Box64 NO se listan aquí. Sus binarios
        // precompilados (arm64) viajan en la pieza "Binarios Wine + Box64"
        // del kit de ejecución (RuntimeKitCatalog → runtime.tar.gz), que se
        // superpone al rootfs en usr/bin/{box64,wine64,wineboot}. Listarlos
        // aquí como tarballs de fuente solo duplicaría la descarga (y el
        // código fuente no es utilizable sin compilar en el dispositivo).
        //
        // Mesa/Turnip tampoco se listan: los artefactos oficiales son
        // fuentes gigantes que provocan timeouts y no aportan binarios.
        // Cuando exista un artefacto binario publicado, añadir su entrada.
        //
        // DXVK (binarios oficiales publicados por doitsujin/dxvk).
        EngineRelease(
            kind = EngineKind.DXVK.id,
            version = "3.0.2",
            url = "https://github.com/doitsujin/dxvk/releases/download/v3.0.2/dxvk-3.0.2.tar.gz",
        ),
        EngineRelease(
            kind = EngineKind.DXVK.id,
            version = "2.6.2",
            url = "https://github.com/doitsujin/dxvk/releases/download/v2.6.2/dxvk-2.6.2.tar.gz",
        ),

        // VKD3D-Proton (binarios oficiales; publican .tar.zst desde v2.13).
        EngineRelease(
            kind = EngineKind.VKD3D.id,
            version = "3.0.1",
            url = "https://github.com/HansKristian-Work/vkd3d-proton/releases/download/v3.0.1/vkd3d-proton-3.0.1.tar.zst",
            format = EngineRelease.ArchiveFormat.TAR_ZST,
        ),
        EngineRelease(
            kind = EngineKind.VKD3D.id,
            version = "2.14.1",
            url = "https://github.com/HansKristian-Work/vkd3d-proton/releases/download/v2.14.1/vkd3d-proton-2.14.1.tar.zst",
            format = EngineRelease.ArchiveFormat.TAR_ZST,
        ),
    )

    /** Versiones publicadas para un motor, de más reciente a más antigua. */
    fun releasesFor(kind: EngineKind): List<EngineRelease> = RELEASES.filter { it.kind == kind.id }

    /** Última versión publicada del catálogo para un motor (si existe). */
    fun latest(kind: EngineKind): EngineRelease? = releasesFor(kind).firstOrNull()
}
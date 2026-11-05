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
        // Se sirven desde el espejo propio; el origen oficial queda como fallback.
        EngineRelease(
            kind = EngineKind.DXVK.id,
            version = "3.0.2",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/dxvk-3.0.2.tar.gz",
            mirrors = listOf(
                "https://github.com/doitsujin/dxvk/releases/download/v3.0.2/dxvk-3.0.2.tar.gz",
                "https://www.mediafire.com/file/2idismhzfuf71qw/dxvk-3.0.2.tar.gz/file",
            ),
            sha256 = "9C538924110A7CDEF871CA36DEE218C0774124374FFDEB38AF4B76BE55BDF7C2",
            sizeBytes = 17_999_049L,
        ),
        EngineRelease(
            kind = EngineKind.DXVK.id,
            version = "2.6.2",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/dxvk-2.6.2.tar.gz",
            mirrors = listOf(
                "https://github.com/doitsujin/dxvk/releases/download/v2.6.2/dxvk-2.6.2.tar.gz",
                "https://www.mediafire.com/file/31kdwv1xwo6elbg/dxvk-2.6.2.tar.gz/file",
            ),
            sha256 = "17761876556AFD55736CB895D184F5A1C55D43350F1B1E3B129F8D28706D7992",
            sizeBytes = 10_107_492L,
        ),

        // VKD3D-Proton (binarios oficiales; publican .tar.zst desde v2.13).
        EngineRelease(
            kind = EngineKind.VKD3D.id,
            version = "3.0.1",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/vkd3d-proton-3.0.1.tar.zst",
            mirrors = listOf(
                "https://github.com/HansKristian-Work/vkd3d-proton/releases/download/v3.0.1/vkd3d-proton-3.0.1.tar.zst",
                "https://www.mediafire.com/file/urcoshazjzy5dhl/vkd3d-proton-3.0.1.tar.zst/file",
            ),
            sha256 = "3CF2315522AF5E43605EF6D3C41DAD91387040BF97199934F3F7AB76CAAA2F0C",
            sizeBytes = 5_163_266L,
            format = EngineRelease.ArchiveFormat.TAR_ZST,
        ),
        EngineRelease(
            kind = EngineKind.VKD3D.id,
            version = "2.14.1",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/vkd3d-proton-2.14.1.tar.zst",
            mirrors = listOf(
                "https://github.com/HansKristian-Work/vkd3d-proton/releases/download/v2.14.1/vkd3d-proton-2.14.1.tar.zst",
                "https://www.mediafire.com/file/0ge0l02kem0kgwk/vkd3d-proton-2.14.1.tar.zst/file",
            ),
            sha256 = "AC70CCFE01D610B51CA67A0A44E4F24F5DA29C665FACC0C2FAF47E0818D23168",
            sizeBytes = 2_902_050L,
            format = EngineRelease.ArchiveFormat.TAR_ZST,
        ),
    )

    /** Versiones publicadas para un motor, de más reciente a más antigua. */
    fun releasesFor(kind: EngineKind): List<EngineRelease> = RELEASES.filter { it.kind == kind.id }

    /** Última versión publicada del catálogo para un motor (si existe). */
    fun latest(kind: EngineKind): EngineRelease? = releasesFor(kind).firstOrNull()
}
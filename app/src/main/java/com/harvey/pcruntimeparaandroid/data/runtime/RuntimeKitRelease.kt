package com.harvey.pcruntimeparaandroid.data.runtime

/** Tipo de componente que se descarga e instala en el kit de ejecución. */
enum class RuntimeSetupComponent(
    val id: String,
    val label: String,
) {
    /** Sistema GNU/Linux glibc (root de archivos que se desempaqueta a `runtime/rootfs`). */
    ROOTFS("rootfs", "RootFS"),

    /** Binario PRoot estático ARM64 (se instala en `runtime/proot`). */
    PROOT("proot", "PRoot"),

    /** Binarios Wine + Box64 (árbol `usr/` que se superpone al rootfs). */
    KIT("kit", "Binarios Wine + Box64"),

    /** Binario Box86 (emulación x86 32 bits). */
    BOX86("box86", "Binario Box86 (32 bits)"),

    /**
     * Wine 11.1 de WineHQ: lanzador `wine`, `wineserver` y datos
     * (`share/wine`: NLS, fuentes, `wine.inf`). Se instala en `/opt/wine-devel`
     * conservando su layout para que el loader resuelva sus rutas.
     */
    WINE_BIN("wine-bin", "Wine 11 (binarios y datos)"),

    /**
     * Librerías de Wine 11.1 de WineHQ (`lib/wine/x86_64-unix` +
     * `x86_64-windows`). Las del kit venían sin compilar la parte PE
     * (sin `mingw-w64`): `msvcrt.dll`/`ntdll.dll` eran stubs de 3,5 KB y Wine
     * fallaba con "msvcrt.dll failed to initialize".
     */
    WINE_LIB("wine-lib", "Wine 11 (librerías x86_64)"),

    /**
     * Librerías i386 de Wine 11.1 (`i386-unix` + `i386-windows`). Necesarias
     * para que WoW64 cargue `C:\windows\syswow64\ntdll.dll` (juegos de 32 bits).
     */
    WINE_I386("wine-i386", "Wine 11 (librerías 32 bits)"),

    /**
     * Hangover: Wine **arm64 nativo** + backend WoW64 `wowbox64.dll` (box64
     * embebido). Es la vía soportada para apps Windows de **32 y 64 bits** en
     * ARM64: Wine corre nativo y emula x86/x86_64 con wowbox64.
     */
    HANGOVER("hangover", "Hangover (Wine arm64 + WoW64)"),

    /**
     * Backends de Hangover: `libarm64ecfex.dll` (emula x86_64, Arm64EC) y
     * `libwow64fex.dll`/`wowbox64.dll` (emula x86 32 bits).
     */
    HANGOVER_FEX("hangover-fex", "Hangover: backends x86/x64"),

    /**
     * FEX-Emu: emulador x86/x86_64 (alternativa a box64) con forwarding de
     * GL/Vulkan a las librerías del host. Se usa para el Wine x86_64.
     */
    FEX("fex", "FEX-Emu (emulador x86/x64)"),

    /** Imagen RootFS x86-64 (squashfs) que FEX usa para emular. */
    FEXROOTFS("fex-rootfs", "FEX: RootFS x86-64"),

    /** Box64 de Winlator (parcheado): reemplaza al del kit. */
    BOX64_WINLATOR("box64-winlator", "Box64 de Winlator (0.4.4)"),

    /**
     * RootFS de Winlator con su **Wine parcheado** (`/opt/wine`) y glibc
     * parcheada. Superpone el runtime completo que sí funciona con box64.
     */
    WL_ROOTFS("wl-rootfs", "Winlator: rootfs + Wine"),

    /**
     * Wine 10.10 **recompilado para Android 15+/targetSdk 35**: mapea las
     * secciones ejecutables de forma anónima (fallback `pread`) en vez de un
     * `mmap` privado del fichero, de modo que la relocación de las imágenes no
     * dispare `execmod` — que SELinux deniega en `untrusted_app_29`/`shell`.
     * Se superpone sobre `/opt/wine`.
     */
    WINE_ANDROID("wine-android", "Wine 10.10 para Android 15+ (SDK 35)"),
}

/**
 * Lanzamiento de un componente del kit de ejecución.
 *
 * El `RuntimeKitInstaller` sabe dónde depositar cada tipo:
 *  - `ROOTFS` → extrae el árbol completo debajo de `filesDir/runtime/rootfs`.
 *  - `PROOT`  → coloca el binario en `filesDir/runtime/proot`.
 *  - `KIT`    → superpone `usr/` sobre el rootfs.
 *
 * Un `url` vacío indica que el componente aún no tiene artefacto publicado
 * en el catálogo (la app avisará, sin romper el flujo).
 */
data class RuntimeKitRelease(
    val kind: RuntimeSetupComponent,
    val id: String,
    val version: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    /**
     * Espejos adicionales, en orden de preferencia. Se prueban solo si [url]
     * falla (CDN caído, bloqueo regional, límite de GitHub…). Todos deben
     * servir el MISMO artefacto: la integridad se comprueba con [sha256].
     */
    val mirrors: List<String> = emptyList(),
)

/** Catálogo embebido de componentes del kit de ejecución. */
object RuntimeKitCatalog {

private val RELEASES: List<RuntimeKitRelease> = listOf(
        // RootFS ARM64 glibc: Ubuntu 24.04.4 base oficial (cdimage.ubuntu.com).
        RuntimeKitRelease(
            kind = RuntimeSetupComponent.ROOTFS,
            id = "rootfs",
            // -p2: extracción que preserva symlinks + usrmerge (/bin, /lib symlinks).
            version = "24.04.4-p2",
            url = "https://github.com/HarveyYasuo/ubuntu_base_24_04_4_arm64/releases/download/RootFS/ubuntu-base-24.04.4-base-arm64.tar.gz",
            mirrors = listOf(
                "https://www.mediafire.com/file/wk3tyztdjn3peq1/ubuntu-base-24.04.4-base-arm64.tar.gz/file",
            ),
            sha256 = "04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2",
            sizeBytes = 29_870_567L,
        ),

        // PRoot ARM64 de Termux 5.1.107.89 (fork con workarounds seccomp/SIGSYS).
        RuntimeKitRelease(
            kind = RuntimeSetupComponent.PROOT,
            id = "proot",
            version = "5.1.107.89",
            url = "https://github.com/HarveyYasuo/PRoot/releases/download/PRoot/proot-termux-bundle.tar.gz",
            mirrors = listOf(
                "https://www.mediafire.com/file/vxemysow4m5yaz6/proot-termux-bundle.tar.gz/file",
            ),
            sha256 = "10AA4BA57BA7ED3E29A219405BDBD017D2E38AAFEA86D6328683519762DE55D9",
            sizeBytes = 126_745L,
        ),

        // Box64 de Winlator v0.4.4 (parcheado, casado con su Wine).
        RuntimeKitRelease(
            kind = RuntimeSetupComponent.BOX64_WINLATOR,
            id = "box64-winlator",
            // -p1: parchea PT_INTERP del box64 de Winlator al loader del rootfs.
            version = "0.4.4-p1",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/box64-0.4.4.tzst",
            mirrors = listOf(
                "https://github.com/brunodev85/winlator-app/raw/main/app/src/main/assets/box64/box64-0.4.4.tzst",
                "https://www.mediafire.com/file/8tbalml42kgdvz6/box64-0.4.4.tzst/file",
            ),
            sha256 = "e1a34fed50bb38ef7fbf51ad5e5b9a76ec4c8178f9cfb4b9f6def0497f2f446c",
            sizeBytes = 4_540_371L,
        ),

        // Runtime de Winlator: rootfs con su Wine parcheado (/opt/wine).
        RuntimeKitRelease(
            kind = RuntimeSetupComponent.WL_ROOTFS,
            id = "wl-rootfs",
            // -p6: Wine en /opt/wine + enlaces a rutas compiladas (opt, NLS, tmp).
            version = "11.2-p6",
            url = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/rootfs.tzst",
            mirrors = listOf(
                "https://github.com/brunodev85/winlator-app/raw/main/app/src/main/assets/rootfs.tzst",
                "https://www.mediafire.com/file/k1zcac1girrbcuh/rootfs.tzst/file",
            ),
            sha256 = "aeea2938cc63b0708cb2da999b5a0e3915229b6ab4eac13de061c87f34ffc1dc",
            sizeBytes = 65_254_618L,
        ),

        // Wine 10.10 recompilado (sin execmod): superpone /opt/wine.
        RuntimeKitRelease(
            kind = RuntimeSetupComponent.WINE_ANDROID,
            id = "wine-android",
            // -p3: build completa (Vulkan/DXVK + X11 + fuentes + audio) y 32 bits.
            // Es la versión correcta y definitiva (p1/p2 se descartaron).
            version = "10.10-35-p3",
            url = "https://github.com/HarveyYasuo/wine10_parcheado/releases/download/Wine10_10Parchado/wine10-android-35-p3.tgz",
            mirrors = listOf(
                "https://www.mediafire.com/file/v4pgkv9tvy6e7ih/wine10-android-35-p3.tgz/file",
            ),
            sha256 = "b34f23a86254636db72385ab12846f30cbf329f95a802b145a0fba1ec3de8ff7",
            sizeBytes = 450_948_474L,
        ),
    )

    /** Ya no hay kit separado: el runtime lo aporta Winlator (`WL_ROOTFS`). */
    fun latest(): RuntimeKitRelease? = RELEASES.lastOrNull()

    /** Todos los componentes del kit, en el orden de instalación recomendado. */
    fun plan(): List<RuntimeKitRelease> = RELEASES

    /** Componente publicado de un tipo (null si no existe). */
    fun component(kind: RuntimeSetupComponent): RuntimeKitRelease? =
        RELEASES.firstOrNull { it.kind == kind }
}
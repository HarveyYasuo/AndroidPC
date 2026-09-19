# DEPENDENCIAS — PC Runtime para Android (Fase 1)

> Lista de dependencias y componentes necesarios. Última actualización: 2026-08-06.

---

## 1. Componentes de ejecución (run-time)

| Componente | Rol | Repositorio oficial | Estado 2026 | ABI objetivo | Licencia |
|---|---|---|---|---|---|
| **PRoot** | Containización en userspace (chroot sin root) | https://github.com/proot-me/proot | Estable | ARM64 | GPL-2.0 |
| **Ubuntu RootFS** | Userspace base (libc, X11, ALSA, utils) | https://releases.ubuntu.com/focal (o builds del proyecto) | — (custom build) | ARM64 glibc | Varias (open source) |
| **Wine** (modo **new WoW64**) | Capa de compatibilidad Windows (32+64 bits) | https://gitlab.winehq.org/wine/wine | Wine 9.x/10.x, WoW64 estable | ARM64 (x86_64 de Wine) | LGPL-2.1 |
| **Box64** | Traductor x86_64 → ARM64 (dynarec) | https://github.com/ptitSeb/box64 | Activo (0.3.x) | ARM64 | MIT |
| **Box86** *(solo fallback 32-bit armhf)* | Traductor x86 → ARM32 | https://github.com/ptitSeb/box86 | Activo | ARM32/armhf | MIT |
| **DXVK** | D3D9/10/11 + DXGI → Vulkan | https://github.com/doitsujin/dxvk | Activo (2.x) | ARM64 (build AArch64) | Zlib |
| **VKD3D-Proton** | D3D12 → Vulkan | https://github.com/HansKristian-Work/vkd3d-proton | Activo | ARM64 | MIT |
| **WineD3D** | D3D → OpenGL (fallback, incluido en Wine) | parte de Wine | Estable | ARM64 | LGPL-2.1 |
| **D8VK** (opcional) | DirectX 8 → Vulkan | https://github.com/AlpyneDreams/d8vk | Activo | ARM64 | Zlib |
| **CNC-DDraw** (opcional) | DirectDraw → OpenGL/D3D | https://github.com/FunkyFr3sh/cnc-ddraw | Activo | ARM64 | — |
| **Mesa 3D (Turnip)** | Driver Vulkan para Adreno | https://gitlab.freedesktop.org/mesa/mesa | v26.x (soporte Adreno 8xx) | ARM64 (`freedreno` + `kgsl`) | MIT |
| **Mesa 3D (Zink)** | OpenGL sobre Vulkan | ídem | Estable | ARM64 | MIT |
| **Mesa 3D (VirGL)** | Renderizado virtual (GLES) | ídem | Estable | ARM64 | MIT |
| **Vortek** (experimental) | Driver Vulkan alternativo para Adreno 8xx | fork de la comunidad | Experimental | ARM64 | MIT |
| **Adrenotools** | Cargador de drivers Vulkan custom sin root | https://github.com/ArtifexG/adrenotools | Estable | ARM64 (NDK) | Apache-2.0 |

---

## 2. Dependencias para el pipeline de audio

| Componente | Rol | Notas |
|---|---|---|
| `android_alsa` (plugin `android_aserver`) | Plugin ALSA PCM que envía audio por sockets a Android | Patrón del proyecto Winlator |
| **Oboe** / **AAudio** | API de reproducción de bajo nivel en Android | Librería NDK (Google) |
| `asound.conf` / `android_aserver.conf` | Config ALSA del contenedor (`pcm.!default`) | A incluir en RootFS |

---

## 3. Dependencias de la app Android (SDK / librerías JVM)

| Librería | Uso | Versión sugerida |
|---|---|---|
| Jetpack Compose | UI | BOM estable de Android Studio |
| Hilt (Dagger) | Inyección de dependencias | 2.5x+ |
| Room | Persistencia de contenedores/atajos | 2.6+ |
| DataStore | Preferencias y ajustes | 1.x |
| Kotlinx.Serialization / Moshi | JSON de config (container.json, index) | 1.6+ |
| Gson (alternativa) | JSON (componentes) | 2.10+ |
| OkHttp | Descarga de componentes `.tzst` del repositorio | 4.12+ |
| XZ / Tar | Extracción de `.tzst` | commons-compress |
| AndroidX Core / Activity / Lifecycle | Base | BOM |
| NDK / CMake | Compilación de piezas nativas (X server, drivers, AServer) | NDK r26+ |
| Oboe | Audio (proceso AServer) | 1.9+ |
| XZ / Tar (java) | Extracción de `.tzst` de componentes | librería estándar o commons-compress |

---

## 4. Cadena de build de los componentes (out-of-tree)

Se recomienda compilar los binarios en **CI multiplataforma** (GitHub Actions /
container de ubuntu ARM64 cross o máquinas reales) con:

| Componente | Toolchain / flags clave |
|---|---|
| RootFS | `debootstrap --arch=arm64 focal` + recorte de paquetes |
| Box64 | CMake, `-DARM_DYNAREC=ON`, opciones `WOW64` |
| Wine WoW64 | `./configure --enable-archs=i386,x86_64` + mingw-w64 para PE + cross compile |
| DXVK | `meson build --cross-file` para `aarch64-linux-gnu` (o Android toolchain) + `--release` |
| VKD3D-Proton | ídem DXVK |
| Mesa Turnip | Meson: `-Dplatforms=android`, `-Dgallium-drivers=freedreno`, `-Dfreedreno_kmds=kgsl`, `-Dvulkan-drivers=tn` |
| X server embebido | Program fork de Xvfb/Xephyr compilado con NDK toolchain |

> Nota: los binarios de estos componentes **NO** se compilan dentro de la aplicación
> móvil; se pre-compilan y se distribuyen como `.tzst` versionados.

---

## 5. Requisitos del dispositivo (objetivo) 

| Recurso | Mínimo |
|---|---|
| SO | Android 9.0+ (API 28) |
| CPU | ARM64 (aarch64); Snapdragon 460+ recomendado |
| GPU | Adreno 610+ (ideal), Mali/Immortalis con fallback Zink/VirGL |
| API gráfica | Vulkan 1.1+ de sistema; Vulkan 1.3 recomendado |
| RAM | 3 GB+ (más con juego) |
| Almacenamiento | 2 GB libres + espacio de RootFS y juegos |
| Root | No requerido |

---

## 6. Matriz de compatibilidad de GPU (Adreno)

| Familia | Ejemplos SoC | Driver gráfico | Estado |
|---|---|---|---|
| Adreno 6xx | SD 865, 870, 888 | Turnip (Mesa v24-v26) | Maduro |
| Adreno 7xx | SD 8 Gen 1/2/3 | Turnip (Mesa v26+) | Maduro |
| Adreno 8xx | SD 8 Elite (830/835) | Turnip v26.x+ / serie A8XX o **Vortek** experimental | Estable desde mediados 2026 |
| Mali / Immortalis | MediaTek / Exynos | Zink o VirGL (sin Turnip) | Fallback |

---

## 6. Overrides / ajustes por contenedor (sugeridos)

- **Box64**: presets performance/stability; `BOX64_DYNAREC_*`; `BOX64_MMAP32`.
- **DXVK**: `DXVK_LOG_LEVEL`, `DXVK_STATE_CACHE_PATH`, `DXVK_HUD`.
- **VKD3D**: `VKD3D_FEATURE_LEVEL`, `VKD3D_CONFIG`.
- **Mesa**: `MESA_VK_WSI_PRESENT_MODE`, `MESA_EXTENSION_MAX_YEAR`, `TU_DEBUG`.
- **Wine**: `WINEPREFIX`, `WINEDEBUG`, `WINEARCH=win64`.

---

## 7. Proyectos de referencia (para reutilizar patrones)

| Proyecto | URL | Para copiar de referencia |
|---|---|---|
| Winlator (brunodev85) | https://github.com/brunodev85/winlator | Arquitectura de capas, componentes, X server, ALSA/input/UI |
| WineBox64 | https://github.com/winebox64/winlator | Estabilidad de Box64/glibc rootfs |
| GameNative | https://github.com/utkarshdalal/GameNative | Ejecución y variantes bionic, perfiles por juego |
| proot-me | https://github.com/proot-me/proot | Middleware de system calls |
| ptitSeb/box64 | https://github.com/ptitSeb/box64 | Dynarec, WoW64, presets |
| doitsujin/dxvk | https://github.com/doitsujin/dxvk | D3D11→Vulkan, state/dirty |
| HansKristian-Work/vkd3d-proton | https://github.com/HansKristian-Work/vkd3d-proton | D3D12→Vulkan, timeline semaphores |
| mesa | https://gitlab.freedesktop.org/mesa/mesa | Turnip/Zink/VirGL, Freedreno |
| wineandroid | https://gitlab.winehq.org | Modelo de procesos separados |
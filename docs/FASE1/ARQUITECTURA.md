# ARQUITECTURA — PC Runtime para Android (Fase 1)

> Documento de arquitectura de referencia. Fase 1: Investigación y Arquitectura.
> Última actualización: 2026-08-06.

---

## 1. Contexto y objetivo

La aplicación **PC Runtime para Android** debe ejecutar juegos de Windows (`.exe`,
binarios PE de 32 y 64 bits) en dispositivos Android **ARM64** sin necesidad de *root*.

Para lograrlo se combinan proyectos de código abierto ya maduros, cada uno resolviendo
una pieza concreta de la cadena de ejecución:

| Pieza | Problema que resuelve | Componente |
|---|---|---|
| API de Windows | El `.exe` llama a `kernel32`, `user32`, `d3d11`, etc. | **Wine** |
| CPU x86/x64 | El `.exe` es código x86/x86_64, el SoC es ARM64 | **Box64 / Box86** |
| Gráficos DirectX | El juego usa D3D9/10/11/12, el SoC habla Vulkan | **DXVK**, **VKD3D-Proton**, **WineD3D** |
| Driver gráfico | Vulkan necesita un driver accesible en el dispositivo | **Mesa (Turnip / Zink / VirGL)** |

Ninguno de estos componentes funciona "solo" en Android. La innovación del dominio
(confirmada por proyectos como **Winlator**, **WineBox64**, **GameNative**, **GameHub**,
**MiceWine** y el nuevo **wineandroid** de WineHQ) consiste en:

1. Alojar un **Linux userspace mínimo** dentro del espacio privado de la aplicación.
2. Ejecutar Wine bajo un **trazador de llamadas al sistema en modo usuario** (PRoot),
   sin root y sin modificar el sistema.
3. Traducir la CPU con Box64 y redirigir el pipeline gráfico a Vulkan vía DXVK/VKD3D
   sobre el driver **Turnip** de Mesa.
4. Puentear **display, audio, entrada, red y almacenamiento** hacia el framework de
   Android.

Este documento describe esos sistemas, cómo se integran, y define la arquitectura
objetivo de la aplicación. Los entregables complementarios son:

- `DEPENDENCIAS.md` — lista completa de dependencias (versiones, ABIs, licencias, build).
- `DIAGRAMA.md` — diagramas Mermaid del sistema completo.

---

## 2. Visión de capas

La aplicación adopta una **arquitectura multi-capa** con interfaces claras entre cada
nivel, de forma que cada componente (Wine, Box64, DXVK, Mesa) sea **actualizable de
forma independiente**, como hace Winlator con su sistema de componentes versionados.

```
┌──────────────────────────────────────────────────────────────────────┐
│  CAPA APLICACIÓN (Android App — Kotlin / Jetpack Compose)            │
│  UI (contenedores, atajos, configuración, controles)                 │
│  Gestor de ejecución (lanzador) · Instalador de componentes          │
├──────────────────────────────────────────────────────────────────────┤
│  CAPA DE INTEGRACIÓN ANDROID (sin root)                              │
│  PRoot + RootFS (glibc) · X Server embebido · AServer (audio)        │
│  Entrada (toque → X11/XInput/gamepad) · Storage · Red                │
├──────────────────────────────────────────────────────────────────────┤
│  CAPA DE EMULACIÓN (Linux userland)                                  │
│  Wine (modo WoW64, 32+64 bits) · Box64 (dynarec) · wineserver        │
│  DXVK / VKD3D-Proton / WineD3D / D8VK (DLL overrides)                │
├──────────────────────────────────────────────────────────────────────┤
│  CAPA GRÁFICA — Mesa 3D                                              │
│  Turnip (Vulkan, Adreno) · Zink (GL→Vulkan) · VirGL (fallback)       │
├──────────────────────────────────────────────────────────────────────┤
│  SISTEMA ANDROID / HARDWARE                                          │
│  KMD (KGSL / KMS) · Driver Vulkan de sistema · GPU (Adreno/Mali)     │
└──────────────────────────────────────────────────────────────────────┘
```

---

## 3. Estudio de los componentes

### 3.1 Wine

**Qué es.** *Wine Is Not an Emulator*: una capa de compatibilidad que implementa la
API de Windows (Win32, COM, DirectX) en POSIX. No emula la CPU; de ahí la necesidad
de Box64.

**Arquitectura interna** (esquema simplificado):

```
   Juego Windows (.exe)  [x86/x86_64]
        │  llamadas a la API de Windows
        ▼
   DLL de Wine (kernel32, user32, gdi32, d3d*, ...)
        │  traducción a primitivas POSIX
        ▼
   Implementación Unix nativa (unixlibs, ioctl)
        ▼
   wineserver (procesos, IPC, sincronización, registry)
        ▼
   Sistema operativo host (Android/Linux)
```

Puntos clave para este proyecto:

- **wineserver** es el proceso maestro: creación de procesos, mutex/eventos de
  sincronización, y gestión del `prefix` (registro y unidad virtual `C:`).
- **Prefix de Wine**: árbol de directorios con `drive_c`, `system.reg`, `user.reg`,
  `software.reg`. Cada juego se instala en su **propio prefix** — equivale al
  concepto de "contenedor" de nuestra app.
- **DLL overrides**: mediante `HKLM\Software\Wine\DllOverrides` las DLL de DirectX
  se sustituyen por DXVK / VKD3D-Proton a nivel de prefix, sin tocar el juego.
- **Modo WoW64 (crítico)**: los builds `--enable-archs=i386,x86_64` (Wine 9+, "new
  WoW64") ejecutan aplicaciones de **32 y 64 bits** con un **único binario Wine** y
  **sin necesitar una userspace de 32 bits** ni Box86. Simplifica enormemente el
  contenedor: un Wine de 64 bits + un único Box64. Es el enfoque recomendado.
- **Wine en Android moderno**: el driver `wineandroid.drv` estaba integrado en el
  proceso JVM; los parches de 2026 migran a un **modelo de procesos separados**
  (UI/Java y Wine en procesos distintos, IPC por sockets), porque Android 10+
  aplica `seccomp` y restringe syscalls dentro del proceso de la actividad. Los
  proyectos exitosos ya usan este patrón. Lo seguiremos.
- **WineD3D**: el renderizador propio (D3D → OpenGL). Funciona pero con rendimiento
  pobre en 32 bits bajo WoW64; por eso el pipeline gráfico principal es **DXVK**.

### 3.2 Box64

**Qué es**: traducción dinámica de binarios **x86_64 → ARM64** (también RISC-V64 y
LoongArch64). Hermano mayor de Box86 (x86 → ARM32). El motor principal es el
**dynarec** (recompilador dinámico).

**Funcionamiento interno del dynarec** (pipeline de compilación JIT en 4 pasos):

```
  Interpreter de arranque → FillBlock64() [compila un "bloque" de código x86]
     ├─ Pass 0 (native_pass0): decodificación de instrucciones, conteo,
     │     metadatos de flujo (saltos), barreras, liveness, uso de flags.
     ├─ Pass intermedio: predecesores, propagación de flags (Kildall),
     │     análisis de registros YMM/AVX (ymm0_in/out, purge).
     ├─ Pass 1: asignación de registros (NEON 32×128-bit, x87, SIMD).
     ├─ Pass 2: tamaño exacto de cada instrucción nativa + offsets de saltos.
     ├─ Pass 2.5: asignación de memoria ejecutable (memalign + mprotect).
     └─ Pass 3: emisión del código nativo + jump tables.
  Resultado: dynablock (mapa x64_addr → addr nativa) + encadenado de bloques
```

Características relevantes para nuestra arquitectura:

- **Puentes nativos ("bridges")**: Box64 carga **bibliotecas nativas ARM64** cuando
  las reconoce (glibc, el loader de Vulkan…). El código de esas librerías corre a
  velocidad casi nativa; solo el código x86 del juego se recompila. Wine, DXVK, Mesa
  y el loader Vulkan se ejecutan como ARM64 nativos bajo Box64.
- **Wrappers**: las transiciones entre mundo emulado y nativo (llamadas entre DLLs
  x86 y librerías ARM64) pasan por capas de conversión de ABI — la parte más delicada.
- **WoW64**: Box64 puede recompilar **código de 32 bits dentro de procesos de 64
  bits** (opción `WOW64` de compilación), lo que hace funcionar el new-WoW64 de Wine
  con un solo traductor.
- **Variables de entorno**: `BOX64_DYNAREC_*`, `BOX64_LOG`, `BOX64_MMAP32=1`
  (mapear direcciones de 32 bits, recomendado para Wine WoW64), `BOX64_EMULATED_LIBS`,
  y presets "stability/performance" (útiles para juegos de Unity u otros motores).
- **Flags perezosos**: los flags de la CPU x86 no se calculan siempre; se calculan
  "lazy" solo cuando una instrucción posterior los necesita. Ahorro notable de CPU.

### 3.3 DXVK (DirectX → Vulkan)

**Qué es**: implementación de `d3d9.dll`, `d3d10.dll`, `d3d11.dll` y `dxgi.dll`
como DLL de Windows sobre **Vulkan**. Se instalan como overrides en el prefix de
Wine: el juego llama a esas DLLs y en realidad llega a Vulkan.

```
Juego → d3d11.dll (D3D11Device / D3D11Context: estado completo de la pipeline)
            │  state tracking + command stream (CS thread)
            ▼
        DXVK core (DxvkDevice, DxvkContext, memoria, pipelines)
            │  vkCmd*/vkQueueSubmit
            ▼
        Vulkan → Mesa Turnip → Adreno
```

Claves de diseño interno (para entender y depurar):

- **D3D11Context / D3D11Device**: implementan las interfaces COM. Almacenan el
  estado de la pipeline (input assembly, output merger, rasterizer, shaders
  VS/HS/DS/GS/PS/CS, CBV/SRV/UAV/samplers).
- **Dirty-state + lazy binding**: solo se reemite el estado que cambió antes de cada
  draw; los bindings que ningún shader usa se difieren → menos invalidaciones de
  descriptor sets.
- **Command stream (CS thread)**: modelo productor/consumidor; un hilo propio
  consume los comandos grabados y ejecuta `vkCmd*` en `DxvkContext`, luego
  `vkQueueSubmit` con timeline semaphores.
- **Gestión de memoria**: `DxvkMemoryAllocator` con niveles (VRAM/host),
  `DxvkStagingBuffer` para uploads pequeños y análisis de hazards (SRV↔RTV/UAV
  overlap) antes de aplicar bindings.
- **Optimizaciones**: batching de draws indirectas (`VkDrawIndirect`), caché de
  pipelines (PSO) y de shaders.
- **Shaders**: DXBC → SPIR-V mediante el compilador interno de DXVK.
- **Requisitos**: Vulkan 1.3 + descriptor indexing; **Turnip los cubre**.

### 3.4 VKD3D-Proton (Direct3D 12 → Vulkan)

- Implementa `d3d12.dll` (API pública) y `d3d12core.dll` (lógica interna), como DLL
  nativas de Windows instalables en el prefix.
- Traducción en tiempo de grabación: `ID3D12GraphicsCommandList` → `vkCmd*` directos;
  recursos D3D12 → `VkBuffer`/`VkImage`; root signatures → `VkPipelineLayout`.
- **Barriers**: las transiciones de estado D3D12 se agrupan en lotes y se emiten con
  `vkCmdPipelineBarrier2`.
- **Sincronización**: los `ID3D12Fence` se implementan con **timeline semaphores** de
  Vulkan + un hilo trabajador que espera la GPU sin bloquear a la aplicación.
- **DXGI**: no lo incluye; lo aporta **DXVK ≥ 2.1** (implementación compartida).
- **DXIL → SPIR-V** mediante el compilador DXIL propio.
- Requiere Vulkan 1.3 + descriptor indexing (UpdateAfterBind), `EXT_robustness2`,
  `KHR_push_descriptor` — disponibles en Turnip y en drivers de sistema recientes.

### 3.5 Mesa y Turnip (capa del driver)

Mesa provee implementaciones de **Vulkan** y **OpenGL** para múltiples GPUs. En
nuestro dominio usamos tres "drivers":

| Driver | Qué hace | Uso en nuestra app |
|---|---|---|
| **Turnip** | Implementación **Vulkan** nativa para GPUs **Adreno** (Qualcomm), parte de Mesa/Freedreno. | Driver recomendado y por defecto en SoCs Snapdragon con Adreno 6xx/7xx/8xx. Rendimiento máximo para DXVK/VKD3D. |
| **Zink** | Implementación de **OpenGL sobre Vulkan**. | Útil en GPUs no-Adreno (Mali/Immortalis…) si el sistema tiene driver Vulkan. |
| **VirGL** | Renderizador "virtual" (Virtio-GPU) sobre **OpenGL ES** del sistema. | Plan B universal (solo requiere GLES 3.x). Más compatible pero más lento. |

Detalles que afectan de lleno al diseño:

- **Turnip solo funciona en Adreno**: en Mali el fallback es Zink o VirGL; la app
  detectará la GPU (`isAdreno6xx()` y equivalentes) para elegir el driver.
- **KGSL**: driver del kernel de Qualcomm que Turnip puede usar (además de DRM/KMS).
  Esto permite ejecutar Turnip en **cualquier dispositivo Adreno**, con o sin root.
- **Carga de driver custom sin root**: librería **Adrenotools** (o `LD_LIBRARY_PATH`
  dentro del contenedor) para inyectar el `libvulkan` de Mesa en el entorno de PRoot.
- **Estado de soporte por generación (2026)**: Adreno 6xx/7xx maduro; **Adreno 8xx
  (Snapdragon 8 Elite, Adreno 830)** rompió el ecosistema en 2025 y fue resuelto en
  **mediados de 2026** por los releases Turnip v26.x / serie A8XX. El driver
  experimental **Vortek** cubría Gen8 antes de ese soporte.
- **Variables de entorno de Mesa** a exponer en la UI (ajustes por contenedor):
  `MESA_VK_WSI_PRESENT_MODE`, `MESA_EXTENSION_MAX_YEAR` (glitches de juegos viejos),
  `MESA_GL_VERSION_OVERRIDE`, `TU_DEBUG`, entre otras.

---

## 4. Integración con Android (sin root)

Android aplica sandbox: **no podemos** instalar nada en `/system` ni crear `chroot`
con root. Técnicas que usará la app (patrón validado por Winlator):

### 4.1 Containización — PRoot

- **PRoot** reinterpreta syscalls de archivos (`open`, `stat`, `exec`) vía `ptrace`
  y virtualiza la raíz: es un `chroot` en userspace. Un **RootFS mínimo** (base
  Ubuntu 20.04 custom + dependencias de Wine/Box64) se despliega en el directorio
  privado de la app (`Android/data/<pkg>/`).
- Binds típicos: `/storage/emulated/0` → `/sdcard`, `/proc`, `/dev`.
- Sin aislamiento del kernel (no hay namespaces reales): pequeño overhead en
  syscalls, a cambio de funcionar en cualquier dispositivo sin root.

> **Alternativa futura (bionic)**: variante que ejecuta Wine/Box64 directamente
> sobre la libc bionic de Android sin PRoot (sin RootFS glibc). Más rápido y ligero,
> pero exige binarios bionic y más mantenimiento. La mantenemos como variante;
> **GLIBC + PRoot será el modo por defecto** por compatibilidad.

### 4.2 Visualización (display)

- Wine espera un **servidor de display**. La opción pragmática (la de Winlator) es
  implementar un **servidor X11 ligero** en el propio proceso Android (puerto del
  proyecto Winlator, basado en Xvfb/Xephyr), que:
  - Recibe las peticiones de dibujo de las aplicaciones Windows (X core + blits).
  - Renderiza las ventanas en un `SurfaceView` de Android.
  - Gestiona el ciclo de vida de ventanas (map/unmap) para detectar la salida del juego.
- Ruta futura (opcional): **winevulkan + WSI directo** a un `Surface` Android para
  salida nativa sin X11 (requiere driver wineandroid maduro). Lo dejamos como
  evolución natural de la arquitectura.

### 4.3 Audio (ALSA → Android)

- Los juegos usan DirectSound/WASAPI → Wine → ALSA/Pulse.
- Patrón **android_aserver**: un plugin ALSA (`libasound_module_pcm_android_aserver.so`)
  dentro del RootFS que envía flujos PCM por **sockets Unix** a un **proceso
  Java/Kotlin (AServer)** que reproduce con **Oboe/AAudio** (`AudioTrack`).
- Dos modos: transferencia por socket o por **memoria compartida** (fd vía
  `SCM_RIGHTS` + `mmap`) para menor uso de CPU.
- Config: `asound.conf` del RootFS define `pcm.!default = android_aserver`, de modo
  que todo el audio de Wine se enruta automáticamente.

### 4.4 Entrada (toque → teclado/ratón/gamepad)

- La capa de UI dibuja el **overlay de controles** (sticks, botones, D-pad).
- Cada interacción se convierte en eventos **XInput** (gamepad) o **X11** (teclado/
  ratón) dirigidos al servidor X y al proceso Wine.
- Perfiles de control exportables/importables (formato `.icp` de Winlator como
  referencia de compatibilidad).
- Soporte de **gamepad físico** (USB/BT) mapeado a XInput — lo más compatible con
  juegos de PC.

### 4.5 Almacenamiento y red

- El `C:` virtual vive dentro del contenedor; se exponen carpetas del almacenamiento
  del usuario (p. ej. `Downloads`) mediante binds de PRoot (respetando Scoped Storage).
- La red del dispositivo funciona sin cambios (mismo kernel y drivers) → juegos
  online sin configuración adicional.

---

## 5. Arquitectura propuesta de la aplicación Android

Módulos Gradle propuestos (favorecen extensibilidad y separación de
responsabilidades):

```
:app                 → Activities/Compose + inyección de dependencias (Hilt)
:core:components     → Modelo de componentes instalables (index.json, .tzst, extracción)
:core:models         → Dominio (Container, Shortcut, Setting, Perfil)
:data:               → Persistencia (Room/DataStore, JSON)
:engine:runtime      → Lanzador de procesos Wine/Box64, gestión de env vars
:engine:proot        → Binarios PRoot + bridge de ejecución
:engine:xserver      → Servidor X11 embebido (NDK)
:engine:audio        → Proceso AServer (Oboe/AAudio)
:engine:input        → Overlay de controles, perfiles, gamepad
:engine:gfx          → Selección/inyección de driver (Adrenotools, Turnip/Zink/VirGL)
:buildtools          → Scripts de construcción de componentes (Wine, Box64, DXVK, Mesa)
```

Decisión de diseño: **el APK no incluye todo**. RootFS + componentes se descargan
como archivos comprimidos `.tzst` desde un repositorio versionado y se extraen bajo
demanda (patrón "Installable Components" de Winlator: `index.txt` por componente).

---

## 6. Flujo de ejecución típico

```mermaid
sequenceDiagram
    participant U as Usuario
    participant UI as App (Compose)
    participant GC as Gestor de componentes
    participant RO as RootFS + PRoot
    participant WI as Wine (WoW64)
    participant BX as Box64
    participant DX as DXVK / VKD3D-Proton
    participant TU as Mesa (Turnip)
    participant HW as GPU Adreno

    U->>UI: Lanza un atajo
    UI->>GC: Resuelve versiones (Wine, Box64, DXVK, Turnip)
    GC->>RO: Extrae/despliega rootfs + componentes
    RO->>WI: Inicia entorno (X server + audio + env vars)
    WI->>BX: Wine (x86_64) traducido a ARM64
    BX->>BX: JIT de bloques (dynarec)
    loop Mientras el juego corre
        Juego->>DX: Llamadas D3D9/10/11/12
        DX->>TU: Comandos Vulkan (vkQueueSubmit)
        TU->>HW: Ejecución en Adreno (KGSL)
        TU->>UI: Presentación → SurfaceView
        WI->>UI: Audio → ALSA → AServer → Oboe
        UI->>WI: Toques → XInput / X11 events
    end
```

---

## 7. Decisiones de arquitectura (ADR resumido)

| # | Decisión | Justificación |
|---|---|---|
| ADR-1 | Ejecución vía **PRoot + RootFS (glibc)** como modo por defecto | Validado por Winlator y forks; sin root; máxima compatibilidad Wine/Box64/DXVK |
| ADR-2 | **Wine en modo WoW64** (`--enable-archs=i386,x86_64`) + **Box64 solo** | Cubre 32 y 64 bits sin userspace 32 ni Box86; reduce tamaño y mantenimiento |
| ADR-3 | Pipeline gráfico por defecto: **DXVK** (D3D9/10/11) + **VKD3D-Proton** (D3D12) sobre **Turnip** | Rendimiento directo en Adreno; Vulkan 1.3 cubierto por Turnip |
| ADR-4 | **Display X11 embebido** (servidor X propio) sobre SurfaceView | Ruta probada por Winlator; permite DXVK/VKD3D y juegos GL |
| ADR-5 | **Audio ALSA → AAudio** (plugin + proceso AServer) | Cobertura total de DirectSound/WASAPI con latencia aceptable |
| ADR-6 | **Componentes versionados `.tzst`** descargables | Actualización sin republicar la app; permite elegir DXVK/Turnip por juego |
| ADR-7 | Detección de GPU → **Turnip**, fallback **Zink/VirGL** | Cobertura amplia de hardware (Adreno y resto) |
| ADR-8 | **Proceso Wine separado** del proceso de UI (IPC por sockets) | Restricciones seccomp de Android 10+; alineado con wineandroid 2026 |

---

## 8. Limitaciones técnicas y riesgos

- **Rendimiento de CPU**: la traducción JIT de Box64 añade overhead; peor en juegos
  muy pesados single-thread. Se mitiga con presets (performance/stability) y
  `BOX64_DYNAREC_*`.
- **Vulkan en Adreno vs. escritorio**: faltan extensiones o conformidad parcial;
  algunos juegos DX12 no arrancan → fallback a WineD3D o perfil por juego.
- **Adreno 8xx (Gen8)**: requiere Turnip reciente (v26.x+) o Vortek; la app debe
  permitir drivers custom por usuario.
- **Almacenamiento**: rootfs + componentes ocupan varios GB. Se requiere gestión de
  caché y comprobación de espacio antes de descargar.
- **Juegos con DRM**: Denuvo y protecciones similares no funcionarán bajo emulación.
- **Juegos antiguos (DirectDraw)**: podrían necesitar wrappers adicionales
  (D8VK, CNC-DDraw) — soporte opcional.
- **Cambios futuros de Android**: la plataforma puede endurecer restricciones. El
  modelo de procesos separados y PRoot mitigan el riesgo, pero es un riesgo real.

---

## 9. Próximos pasos (para Fase 2)

1. Prototipo técnico: rootfs + PRoot + Wine (WoW64) + Box64 ejecutando un `.exe`
   trivial desde adb.
2. Verificar el pipeline D3D11 → Vulkan → Turnip con un juego de prueba y logs
   (`DXVK_LOG_LEVEL=info`).
3. Integrar el servidor X11 embebido y el bucle de presentación.
4. Audio: plugin ALSA + proceso AServer.
5. Overlay de controles y perfiles de entrada.
6. Diseño del repositorio de componentes (servidor de releases de builds).

Este documento es la base técnica; la Fase 2 se centrará en el primer ejecutable
funcional y en validar cada punto de integración.

# DIAGRAMA DEL SISTEMA — PC Runtime para Android (Fase 1)

> Diagramas Mermaid del sistema completo. Renderizan en GitHub / VS Code / Typora.

---

## 1. Vision general por capas

```mermaid
flowchart TB
    subgraph APP["CAPA APLICACION - Android (Kotlin + Compose)"]
        UI["UI: contenedores, atajos, ajustes, overlay de controles"]
        RUN["Gestor de ejecucion (lanzador)"]
        CTS["Instalador de componentes (index.json + .tzst)"]
    end

    subgraph INT["CAPA DE INTEGRACION ANDROID (sin root)"]
        PROOT["PRoot + RootFS glibc (containizacion userspace)"]
        XSRV["Servidor X embebido (SurfaceView)"]
        ASRV["AServer de audio (Oboe/AAudio)"]
        INP["Entrada: toque/gamepad hacia X11/XInput"]
        STG["Almacenamiento (Scoped Storage)"]
    end

    subgraph EMU["CAPA DE EMULACION (Linux userland)"]
        WINE["Wine (Wow64, 32 y 64 bits)"]
        BOX["Box64 - dynarec x86-64 a ARM64"]
        WS["wineserver"]
        DXW["DXVK / VKD3D-Proton / WineD3D (DLL overrides)"]
    end

    subgraph GFX["CAPA GRAFICA - Mesa 3D"]
        TURN["Turnip (Vulkan) - Adreno"]
        ZINK["Zink (OpenGL sobre Vulkan)"]
        VIRGL["VirGL (virtio sobre OpenGL ES)"]
    end

    subgraph SH["SISTEMA ANDROID / HARDWARE"]
        KMD["KMD (KGSL / MSM)"]
        VKSYS["Vulkan propietario de sistema"]
        GPU["GPU Adreno / Mali / Immortalis"]
        AUD["Salida de audio Android"]
        LCD["Pantalla / Surface"]
    end

    UI --> RUN
    RUN --> CTS
    CTS --> INT
    INT --> EMU
    EMU --> GFX
    GFX --> SH
    INP --> XSRV
    UI <--> XSRV
    UI <--> ASRV
    UI <--> INP
    UI <--> STG
    ASRV --> AUD
    XSRV --> LCD
    TURN --> KMD
    KMD --> GPU
    ZINK -.-> VKSYS
    VIRGL -.-> VKSYS
    VKSYS --> GPU
```

---

## 2. Pipeline de ejecucion de un juego

```mermaid
flowchart LR
    J["Juego .exe (x86/x86-64)"] --> W["Wine (modo WoW64)"]
    W -->|"d3d9/10/11"| D1["DXVK - Vulkan"]
    W -->|"d3d12"| D2["VKD3D-Proton - Vulkan"]
    W -->|"D3D legacy"| D3["WineD3D - OpenGL"]
    D1 --> TU["Mesa Turnip (Vulkan para Adreno)"]
    D2 --> TU
    D3 --> ZK["Zink / VirGL"]
    TU --> HW["Adreno via KGSL"]
    ZK --> HW
    HW -->|presentacion| XS["X11 embebido - SurfaceView"]

    J -->|"DirectSound/WASAPI"| A1["ALSA + plugin android_aserver"]
    A1 --> A2["AServer (Oboe/AAudio)"]
    A2 --> A3["Salida de audio"]

    J -->|"Input"| I1["XInput / X11"]
    I1 --> I2["Entrada (UI / gamepad)"]
```

---

## 3. Arquitectura de la app Android (modulos Gradle)

```mermaid
flowchart TB
    A["app - UI Compose + Hilt"] --> B["core:components (cat&#225;logo + .tzst)"]
    A --> C["core:models (Container/Shortcut/Setting)"]
    A --> D["data (Room/DataStore/JSON)"]
    A --> E["engine:runtime (lanzador Wine/Box64)"]
    E --> F["engine:proot (PRoot + bridge)"]
    E --> G["engine:xserver (X11 embebido)"]
    E --> H["engine:audio (proceso AServer)"]
    E --> I["engine:input (overlay/gamepad/perfiles)"]
    E --> J["engine:gfx (Turnip/Zink/VirGL, AdrenoTools)"]
    J --> K["buildtools (scripts CI de componentes)"]
```

---

## 4. Secuencia de arranque y ejecucion

```mermaid
sequenceDiagram
    participant U as Usuario
    participant A as App (UI)
    participant CM as Gestor de componentes
    participant RO as PRoot + RootFS
    participant XS as X Server
    participant WI as Wine (WoW64)
    participant BX as Box64
    participant DX as DXVK/VKD3D
    participant TU as Mesa (Turnip)
    participant HW as GPU

    U->>A: lanza un atajo (contenedor + ejecutable)
    A->>CM: resuelve y despliega (wine, box64, dxvk, turnip)
    CM->>RO: monta rootfs y prefix
    RO->>XS: inicia el servidor X
    CM->>RO: escribe overrides de DLL y variables de entorno
    RO->>WI: ejecuta wine juego.exe
    WI->>BX: Wine (x86-64) traducido a ARM64
    BX->>BX: dynarec: compila bloques de codigo x86-64
    loop mientras el juego corre
        J-->>DX: d3d11 / d3d12
        DX->>TU: comandos Vulkan (vkQueueSubmit)
        TU->>HW: render (KGSL)
        HW->>XS: frames - SurfaceView
        WI->>A: audio (ALSA - AServer - Oboe)
        A->>WI: toques y gamepad (X11 / XInput)
    end
    WI->>A: el juego termina
    A->>RO: cierre y limpieza del contendor
```

---

## 5. Pipeline D3D11 - Vulkan - Adreno (detalle)

```mermaid
flowchart TB
    G["Juego D3D11"] --> C["D3D11Context: estado completo, dirty flags, lazy binding"]
    C -->|command stream (CS thread)| V["DxvkContext - GPU state cache"]
    V --> P["Pipeline: DXBC a SPIR-V, PSO cache"]
    V --> M["Memory allocator: VkBuffer/VkImage, hazards"]
    V --> Q["CommandBuffer + vkQueueSubmit (timeline semaphores)"]
    Q --> T["Turnip queue"]
    T --> KG["KGSL submit"]
    KG --> PU["Adreno GPU"]
```

---

## 6. Diagrama de despliegue de ficheros

```text
Android/data/<paquete>/data/
├── containers/
│   ├── <nombre>/                       # un contenedor por juego
│   │   ├── prefix.wine/                # prefix de Wine (drive_c, registro)
│   │   └── container.toml              # env vars, dxvk, driver, box64
├── components/                         # componentes versionados
│   ├── index.json                      # catalogo
│   ├── wine-10.9.tzst
│   ├── box64-0.3.x.tzst
│   ├── dxvk-2.x.tzst
│   ├── vkd3d-proton.x.tzst
│   ├── mesa-turnip-26.x.tzst
│   └── rootfs-arm64.tzst
└── cache/
```
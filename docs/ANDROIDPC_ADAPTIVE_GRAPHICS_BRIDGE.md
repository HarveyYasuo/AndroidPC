# AndroidPC — Adaptive Graphics Bridge (AGB)

Documento de seguimiento de la infraestructura gráfica adaptativa. Se actualiza en cada
hito; si algo no está probado en hardware físico, se dice explícitamente.

- **Rama**: `feature/androidpc-adaptive-graphics-bridge`
- **Base**: `feature/androidpc-liquid-glass-090` @ `797372b` (AndroidPC 0.9.0 / versionCode 25)
- **Dispositivo de validación**: Samsung Galaxy A50 (SM-A505F, Exynos 9610, Mali-G72 MP3,
  Android 14 / API 34), conexión ADB inalámbrica.

---

## 1. Estado por fase

| Fase | Estado | Notas |
|---|---|---|
| 1. Perfilador universal de capacidades | **implementado, probado en dispositivo** | Ver §2 y §5 |
| 2. Perfilador adaptativo + invalidación | **implementado (persistencia + huella)** | Reutilización entre dispositivos queda para la fase ARE |
| 3. Puente glibc–Bionic (ICD invitado) | **no iniciado** | Requiere transporte + host nativo; siguiente objetivo |
| 4. Presentación optimizada (AHB/WSI) | **no iniciado** | Bloqueada por la fase 3 |
| 5. Selector inteligente de motores | **parcial** | Rutas evaluadas de forma determinista; falta elegir versión DXVK/VKD3D |
| 6. Optimizaciones adaptativas | **no iniciado** | Depende de una ruta AGB funcional |
| 7. Integración con ARE Genesis | **no iniciado** | El perfil ya es persistente y apto para ARE |
| 8. UI "Motor gráfico adaptativo" | **implementado** | Ajustes → Motor gráfico adaptativo |

---

## 2. Componentes implementados

### Nativo (Bionic, `libandroidpc_gpu_probe.so`)
- `app/src/main/cpp/androidpc_agb_probe.c` — sonda de capacidades AGB.
  - Instancia Vulkan con `VK_KHR_get_physical_device_properties2`, reintento en 1.0.
  - Selección de GPU física; descarta CPU/software (llvmpipe, lavapipe, SwiftShader, virgl).
  - Identidad: nombre, tipo, vendor/device ID, versión de API, versión de driver.
  - Extensión de dispositivo completa (hasta 256 nombres) y flags `cap.*` de
    memoria externa, semáforos/fences fd, swapchain, present id/wait y AHardwareBuffer.
  - `vkGetPhysicalDeviceFeatures2/Properties2` **resueltos por `vkGetInstanceProcAddr`** y
    encadenados **solo** según la versión real del dispositivo (1.1 / 1.2 / 1.3).
  - Features 1.0 relevantes, Vulkan11 (16 bits, multiview), Vulkan12 (FP16, INT8,
    descriptor indexing, timeline semaphores, buffer device address, VMM, scalar layout) y
    Vulkan13 (dynamic rendering, synchronization2, compute full subgroups, maintenance4).
  - `uuid.device/driver/pipelineCache`, subgrupos, límites, colas, heaps/tipos de memoria.
  - Formatos: BC1/BC3/BC5/BC7, ASTC 4x4/8x8, ETC2, RT float/half, D24S8, D32S8.
  - Propiedades reales de AHardwareBuffer (handles compatibles, importable/exportable) y
    semáforo opaco por fd, consultadas solo si la extensión existe.
  - Salida acotada (24 KB) con marca `truncated=1`.
- `app/src/main/cpp/androidpc_gpu_probe.c` — sonda existente (creación de dispositivo
  lógico) sin cambios.
- `CMakeLists.txt` — ambas fuentes en la misma biblioteca; sin ICD propio ni rutas `/dev`.

### Kotlin (`data/graphics`)
- `GpuCapabilityProfile.kt` — modelo serializable + `GpuVendor`, `GpuArchitectureFamily`
  (heurística **complementaria**, nunca sustituto de las capacidades), `CapabilityState`.
- `GpuCapabilityParser.kt` — parser puro y tolerante: documento inválido ⇒ perfil no
  `PROFILED`, nunca un perfil a medias.
- `GraphicsCapabilityStore.kt` — persistencia JSON en `filesDir/graphics/`, huella de
  invalidación (driver, API, vendor/device, Android, build, runtime, backend, versión del
  perfilador) y snapshot "estable".
- `AdaptiveGraphicsRouter.kt` — plan determinista de rutas con bloqueos explícitos.
- `AdaptiveGraphicsRepository.kt` — calibración bajo demanda, caché validada, selección
  recordada por huella.
- `AgbVulkanProfiler.kt` — puente JNI.

### UI
- `ui/graphics/AdaptiveGraphicsScreen.kt` + `AdaptiveGraphicsViewModel.kt` integrados en
  Ajustes → **Motor gráfico adaptativo**: GPU, arquitectura, driver, Vulkan, capacidades
  declaradas, memoria local, rutas con estado, y acciones *Calibrar*, *Automático*,
  *Probar aceleración*, *Restaurar*.

---

## 3. Decisiones de diseño

- **Soporte anunciado ≠ funcionamiento demostrado.** El perfil solo recoge lo que el driver
  declara; la UI lo etiqueta como "declarada" y la prueba explícita como "confirmada".
- **AGB nunca se auto-recomienda** mientras el transporte invitado no exista; se muestra
  como experimental con sus requisitos cumplidos o sus bloqueos concretos.
- **Sin fallback por CPU**: la sonda descarta dispositivos CPU/software y ninguna ruta los
  propone.
- **Invalidación por huella**: cambiar driver, build de Android, runtime o backend invalida
  el perfil y la UI pide recalibrar.
- **Coste**: la calibración es bajo demanda (un `vkCreateInstance` + enumeración), nunca en
  cada arranque.

---

## 3 bis. Hito 2: host Bionic, transporte e ICD invitado

El host vive en el proceso de la app (`libandroidpc.so`, Bionic) y es el único que habla con
`libvulkan.so` del sistema. El invitado (glibc) no toca el driver: envía órdenes Vulkan por
socket y recibe los píxeles.

### Transporte

- **Socket UNIX** (`<filesDir>/agb/host.sock`) con **paso de descriptores** (`SCM_RIGHTS`) y
  **memoria compartida** de 4 MiB (`memfd_create`): 2 MiB de subida y 2 MiB de lectura.
- **Segundo listener abstracto** `@androidpc.agb`, sin ruta en el sistema de archivos: los
  procesos hijos de la app (mismo UID) y el propio test lo alcanzan sin depender de permisos
  DAC del directorio privado.
- Protocolo `AGB1` de petición/respuesta fija (`agb_protocol.h`), 37 operaciones (objetos,
  comandos, fences, copia imagen→buffer, barreras, lectura/escritura de memoria).

### Host (`app/src/main/cpp/agb/agb_host.c`)

- Crea `VkInstance`/`VkDevice` sobre el driver del sistema y mantiene una tabla de objetos.
- `vkCmdCopyImageToBuffer` exige en Mali una **barrera explícita**
  `COLOR_ATTACHMENT_OUTPUT → TRANSFER`; se añadió `AGB_OP_CMD_IMAGE_BARRIER`.
- Memoria no coherente: `vkFlushMappedMemoryRanges`/`vkInvalidateMappedMemoryRanges` en cada
  subida y lectura (en el A50 todos los tipos host-visibles son coherentes, pero la ruta
  general no lo asume).

### ICD invitado (`agb_guest_icd.c`, aarch64-linux-gnu)

- Subconjunto documentado: instancia/dispositivo, buffers, imágenes, memoria, shaders,
  render passes clásicos, image views, framebuffers, pipelines sin descriptores,
  command pools/buffers, draws, copia imagen→buffer, fences y barreras de imagen.
- `vkMapMemory` **descarga** la copia del host y `vkUnmapMemory` la **sube**: el invitado
  trabaja sobre una sombra local y el readback es real.
- Compilación sin sysroot glibc: `guest_include/` (cabeceras mínimas), cabeceras Vulkan del
  NDK, `-nostdlib`, `guest_start.S` como punto de entrada y enlace contra los `.so` de glibc y
  `libvulkan.so.1` del lado Linux (`build_guest.py`).
- El loader de Linux **rechaza un ICD que no exponga toda la tabla 1.0**: los entry points no
  implementados se resuelven a un stub que no hace nada y devuelve `VK_SUCCESS`, avisando por
  `stderr` la primera vez. Lo que funciona es exactamente el subconjunto de la tabla.
- Los handles *dispatchable* que devuelve el ICD (dispositivo, cola, command buffers) llevan
  8 bytes de reserva al principio: el loader escribe ahí su propio puntero y el estado del
  ICD empieza después.
- `-Wl,-Bsymbolic`: sin él, las referencias internas se enlazan con los símbolos homónimos del
  loader y este descarta el ICD por "infinite recursion".

---

## 4. Commits

| Commit | Contenido |
|---|---|
| `ff00981` | Perfilador AGB nativo + parser + persistencia + router + UI + tests + evidencia física |
| `6990132` | Documentación del primer hito |
| `8faea8f` | Host Bionic, transporte por socket/SCM_RIGHTS y primer frame real desde el invitado Bionic |

---

## 5. Evidencia física

**Galaxy A50 (SM-A505F) · Android 14 / API 34 · Mali-G72 MP3**, app debug instalada por ADB.
Detalle completo y capturas en [`docs/agb/README.md`](agb/README.md).

```
[AGB] perfil PROFILED: Mali-G72 Vulkan 1.1.213 ext=89 feat=45 bytes=7307
[AGB] prueba nativa: HARDWARE|name=Mali-G72|type=1|api=1.1.213|vendor=5045|device=1646329872|queue=0
```

- `vendorID = 0x13B5` (ARM), `driverVersion = 0x09801000`, heap local de 3,47 GiB,
  subgroup 4, una familia de colas gráficas.
- `VK_ANDROID_external_memory_android_hardware_buffer` **importable**, más
  `VK_KHR_external_memory_fd`, `_semaphore_fd`, `_fence_fd` y `VK_EXT_external_memory_dma_buf`.
- Sin `dynamicRendering`, `descriptorIndexing` ni `shaderFloat16` (driver Vulkan 1.1).
- Rutas propuestas: **AGB experimental** (requisitos cumplidos), **PanVK-kbase candidata**
  (recomendada, Mali Bifrost, ASTC nativo), **Turnip bloqueada** (no es Adreno) y
  **Vulkan del sistema + Xvfb** como base estable.
- La prueba explícita confirmó la creación de un dispositivo lógico físico (`HARDWARE`).

Capturas: `docs/agb/galaxy-a50-perfil.png`, `docs/agb/galaxy-a50-rutas-y-prueba.png`.

### Hito 2 · triángulo real desde el invitado glibc

Autoprueba Bionic (host + transporte, dentro de la app):

```
AGB|device=Mali-G72|vendor=0x000013B5|deviceId=0x62210010|api=1.1|frame=128x128|center=0x657184FF|nonbg=2948|colors=205|ppm=.../triangle-bionic.ppm|result=ok
```

Invitado glibc cargado por el **loader de Vulkan de Linux** (`libvulkan.so.1` de Ubuntu) con
el ICD `libagb_icd.so` (`VK_ICD_FILENAMES=.../agb_icd.json`), ejecutado con el UID de la app:

```
[agb-demo] starting (socket=@androidpc.agb)
[agb-demo] device=Mali-G72 api=1.1.0 vendor=0x13B5 device=0x62210010 driver=0x09801000
[agb-demo] frame 160x160 nonbg=4604 avg=30,32,41 center=0x667184
[agb-demo] OK ppm=/data/user/0/com.harvey.androidpc.debug/files/agb/triangle-glibc.ppm
```

- `nonbg=4604` píxeles de triángulo, `4605` colores distintos (Gouraud), fondo `0x0d0f1a`
  (el color de clear) y centro `0x667184` — el mismo triángulo que la autoprueba Bionic, ahora
  generado por un binario glibc contra el ICD.
- Imagen: `docs/agb/triangle-glibc.png` (PPM original escalado ×4).
- El invitado **no** usa SwiftShader/lavapipe/llvmpipe: todo píxel sale del driver Mali del
  sistema a través del host.

---

## 6. Limitaciones reales conocidas

- El perfil describe la GPU **de Android**; no demuestra por sí solo que Wine/DXVK la vean
  (el hito 2 ya lo demuestra para un binario Vulkan nativo del invitado).
- La clasificación por familia (Midgard/Bifrost/Valhall…) es heurística por nombre.
- PanVK/Turnip se proponen como **candidatas** según vendor/arquitectura; la verificación
  sigue siendo la prueba de invitado ya existente (`HardwareGpuPolicy`).
- No hay selector de versión DXVK/VKD3D todavía (fase 5).
- El nombre del runtime en la huella usa la versión de la app; se sustituirá por la versión
  real del motor cuando exista el selector.
- **El ICD invitado es un subconjunto**: sin descriptores, sin push constants, sin samplers,
  un solo attachment de color, un subpass, un command buffer por submit y una barrera de
  imagen por llamada. DXVK necesitará descriptors y bindings múltiples.
- **Limitaciones del transporte**: 2 MiB por subida/lectura (troceado en el ICD) y un cliente
  a la vez; el host reutiliza el `VkDevice` entre clientes.
- **PRoot**: el invitado se ha ejecutado con el UID/dominio de la app (`run-as`), que es la
  misma identidad con la que la app lanza sus procesos hijos. El bundle PRoot probado en
  `/data/local/tmp` no consigue ejecutar ni un binario del sistema (`execve` ENOENT/EACCES y
  fallo al preparar su directorio temporal) incluso como usuario `shell`, así que queda
  pendiente validarlo con el bundle del runtime de la app, que es quien lo arranca en
  producción.

## 7. Siguiente objetivo técnico

1. Lanzar el invitado **desde el proceso de la app** (`ProcessBuilder` + PRoot del runtime) y
   repetir el frame, para cubrir también la ruta PRoot.
2. Ampliar el ICD a **descriptor sets, push constants y samplers** (lo que exige DXVK).
3. Presentación real: swapchain del host sobre la `Surface` de Compose en vez de PPM.
4. Con eso, prueba D3D11 con Wine + Box64 + DXVK sobre el puente.

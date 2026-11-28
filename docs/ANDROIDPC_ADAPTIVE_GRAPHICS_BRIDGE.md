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
| 3. Puente glibc-Bionic (ICD invitado) | **funcional (subconjunto)** | Host Bionic + transporte AGB1 + ICD glibc; frame real en el A50, dentro del PRoot real, desde un cliente x86_64 bajo Box64 y **con presentación real en X11** (§3 bis, §3 ter, §3 quater, §3 quinquies, §5) |
| 4. Presentación optimizada (AHB/WSI) | **funcional por readback + X11** | `VK_KHR_xlib_surface` + `VK_KHR_swapchain` reales sobre la ventana de Xvfb; falta el camino AHB/zero-copy hacia la Surface de Compose |
| 5. Selector inteligente de motores | **parcial** | Rutas evaluadas de forma determinista; faltan perfiles por juego y la versión DXVK 1.10.x en el catálogo |
| 6. Optimizaciones adaptativas | **no iniciado** | Depende de una ruta AGB funcional con DXVK |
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

## 3 ter. Hito 3: runtime real de AndroidPC y seguridad del socket

### Kit instalado con el instalador de la propia app

En el A50 no había nada bajo `files/runtime`; se instaló con las tarjetas de
*Ajustes → Motores y descargas* (mismo `RuntimeKitInstaller` que usa la app, sin tocar
los assets de PanVK):

| Pieza | Versión | Marcador |
|---|---|---|
| RootFS Ubuntu base arm64 | `24.04.4-p2` | `files/runtime/rootfs.version` |
| PRoot (Termux) | `5.1.107.89` | `files/runtime/proot.version` |
| Box64 de Winlator | `0.4.4-p1` | `files/runtime/box64-winlator.version` |
| Runtime de Winlator (rootfs + Wine) | `11.2-p6` | `files/runtime/wl-rootfs.version` |
| Wine 10.10 para Android | `10.10-35-p3` | `files/runtime/wine-android.version` |

El paquete de Wine se descargó en el PC (mismo artefacto y SHA-256 del catálogo) y se
extrajo en `files/runtime/rootfs/opt/wine` con `tar` como UID de la app, replicando
`installWineAndroid` (que solo hace `extract` + `markExecutable` + marcador).

### PRoot real, no el bundle externo

`Preparar RootFS (amd64 + wine64)` terminó con **«Instalación terminada / Todo listo»**:
`apt-get` real dentro del PRoot que arranca `WineManager.prootBase` (`-0 -p -l -r rootfs`,
`PROOT_TMP_DIR` en caché, bind de `/proc`, `/sys`, `/dev`, `/tmp`). Añadió multiarch
`amd64`, `libc6:amd64`, `libvulkan1:amd64`, X11, `libgl1` y Mesa. Ese mismo PRoot es el
que ejecuta ahora el invitado AGB.

### Triángulo dentro del PRoot real

`scripts/qa/agb-proot-demo.sh` (invitado glibc del rootfs, `libvulkan.so.1` de Ubuntu,
ICD AGB del puente, socket abstracto, UID de la app):

```
[agb-demo] starting (socket=@androidpc.agb)
[agb-demo] device=Mali-G72 api=1.1.0 vendor=0x13B5 device=0x62210010 driver=0x09801000
[agb-demo] frame 160x160 nonbg=4604 avg=30,32,41 center=0x667184
[agb-demo] OK ppm=/opt/agb/triangle-proot.ppm
```

El mismo frame que el invitado directo, ahora con el **loader y glibc del RootFS** y el
binario `/opt/agb/guest/agb_demo` ejecutado por `files/runtime/proot-dist/root/bin/proot`.
El PPM resultante (76.815 bytes) conserva el fondo de clear y el centro `0x667184`.

### Seguridad del transporte

- **SO_PEERCRED**: el hilo aceptador comprueba que `cred.uid == getuid()` (el UID de la
  app). Un proceso de otro UID —incluido `shell`— se cierra antes de tocar Vulkan. Los
  procesos hijos de la app (`ProcessBuilder`, `run-as`) comparten ese UID y siguen
  funcionando: la prueba dentro de PRoot pasa con la comprobación activa.
- **Validación de mensajes**: `op < AGB_OP_LAST`, `len <= AGB_MAX_PAYLOAD` (64 KiB) y
  lectura exacta; cualquier desviación cierra la sesión con `AGB_ERR_PROTOCOL`.
- **Carga útil ampliada a 64 KiB** (antes 4 KiB) con un único búfer estático: la necesita
  la creación de pipelines/render passes y las escrituras de descriptores de DXVK.
- Al desconectar se destruyen todos los objetos del cliente, se libera el `memfd`/mapeo y
  se conserva el `VkDevice` para el siguiente invitado.

### Hallazgo que condiciona DXVK (corregido en este hito)

El Wine 10.10 del kit es **x86_64 únicamente** (`bin/wine`, `lib/wine/x86_64-unix`,
`lib/wine/x86_64-windows`), pero Box64 **sustituye `libvulkan.so.1` por la versión nativa
aarch64** del rootfs (`Using native(wrapped) libvulkan.so.1`). El loader que atiende a Wine
es, por tanto, el loader ARM64, y sus ICD deben ser aarch64.

Comprobación real: un cliente Vulkan x86_64 compilado sin Bionic (`agb_demo` x86_64) cargado
con `box64` y `VK_ICD_FILENAMES` apuntando al ICD AGB aarch64 renderiza el triángulo
(`[agb-demo] OK`), mientras que apuntando al ICD x86_64 el loader nativo no puede hacer
`dlopen` de él (`cannot open shared object file`). El ICD x86_64 sigue compilándose
(`build_guest.py --target x86_64-linux-gnu`) y funciona bajo `dlopen` desde un proceso
x86_64 normal (`[probe] ok ... symbol=...`), pero no es la ruta que usa Wine.

Consecuencia práctica: **no hace falta un ICD x86_64 para DXVK**; hace falta WSI
(swapchain y `vkCreate*SurfaceKHR`), que sigue sin implementarse.

## 3 quater. Hito 3 (continuación): subconjunto DXVK y ruta x86_64

### ICD ampliado (ops 37–58)

Sobre el ICD del hito 2 se añadieron, con implementación real en el host Bionic:

- samplers y `VkDescriptorSetLayout`/`VkDescriptorPool`/`VkDescriptorSet`, escrituras de
  descriptores y `vkCmdBindDescriptorSets`;
- push constants;
- index buffers y draws indexados;
- estado dinámico: viewport, scissor, constantes de blend, bias de profundidad, máscaras de
  stencil, ancho de línea y límites de profundidad;
- copias buffer→buffer, buffer→imagen e imagen→imagen;
- semáforos, pipeline layouts y barreras de imagen con transición de layout reales, además de
  barreras de memoria de dispositivo;
- framebuffers multi-attachment y render passes con varios attachments.

Los entry points no implementados devuelven `VK_ERROR_FEATURE_NOT_PRESENT` con un aviso por
stderr (una sola vez); ya no hay stubs que devuelvan `VK_SUCCESS`. El ICD no anuncia
extensiones ni features que no implemente.

### Demo de texturas verificado en el A50

`guest_texture_demo.c` (glibc aarch64, dentro del PRoot real) usa UBO, sampler, descriptor
combined-image-sampler, push constants, draw indexado, copia buffer→imagen, transiciones de
layout y lectura final:

```
[agb-tex] sample0 at 42,42 = 128,0,0 (expect 128,0,0)
[agb-tex] sample1 at 85,42 = 0,255,0 (expect 0,255,0)
[agb-tex] sample2 at 42,85 = 0,0,128 (expect 0,0,128)
[agb-tex] sample3 at 85,85 = 128,255,128 (expect 128,255,128)
[agb-tex] nonbg=5852 samples=ok ppm=/opt/agb/texture-proot.ppm
[agb-tex] OK
```

Los SPIR-V de ambas escenas se compilan una vez con glslang 16.6.0 y se commitean como
`shaders/*.spv`; `spv_to_header.py` genera `agb_shaders.h`. Se abandonó el ensamblado manual
de SPIR-V: Mali rechazaba los módulos con `VK_ERROR_INITIALIZATION_FAILED`.

### Wine y primer intento DXVK

- Prefijo Wine 10.10 creado con el propio kit (`files/agb/prefix64`, `wineboot -i` bajo
  Box64 + Xvfb): el prefijo existe y Wine arranca (`wine-10.10`).
- DXVK 1.10.3 (`d3d11.dll`, `dxgi.dll`, …) instalado en el prefijo con overrides `native`.
- Primer intento real con `dxvk-smoke.exe`: DXVK arranca dentro de Wine/Box64 y consulta las
  extensiones del ICD AGB a través del loader nativo:

  ```
  info:  Game: dxvk-smoke.exe
  info:  DXVK: v1.10.3
  info:  Required Vulkan extension VK_KHR_surface not supported
  err:   DxvkInstance: Failed to create instance
  err:   D3D11CreateDevice: Failed to create a DXGI factory
  D3D11_FAIL step=D3D11CreateDeviceAndSwapChain hr=0x80004005
  ```

  El bloqueo ya no es el ICD ni la arquitectura: es la WSI (`VK_KHR_surface` +
  swapchain), exactamente lo que falta por implementar.

---

## 3 quinquies. Hito 3 (cierre): WSI real y límite del driver Mali

### Swapchain sobre X11 (ops 59-63)

- `VK_KHR_xlib_surface` + `VK_KHR_swapchain` implementados en el ICD aarch64 (el x86_64
  sigue siendo solo una sonda de `dlopen`). El invitado abre su propio `Display` con el
  `libX11.so.6` del RootFS; la ventana la crea la app (Wine) o la demo.
- `vkCreateSwapchainKHR` crea imágenes **host** reales (`B8G8R8A8_UNORM`/`_SRGB`) más un
  búfer de lectura y un command buffer propio. `vkQueuePresentKHR` serializa la cola
  (`vkQueueWaitIdle`), transiciona a `TRANSFER_SRC`, copia imagen→búfer, vuelve a
  `COLOR_ATTACHMENT_OPTIMAL`, espera un fence y hace `agb_download` + `XPutImage` en la
  ventana. `PRESENT_SRC_KHR` se mapea a `COLOR_ATTACHMENT_OPTIMAL` porque aquí una imagen
  presentada es una imagen normal que se copia a X11: así toda barrera que envíe la
  aplicación (DXVK incluido) sigue siendo legal en el host.
- `vkAcquireNextImageKHR` reparte imágenes en round-robin y **señala** el semáforo/fence del
  llamante con un submit vacío real (`AGB_OP_SEMAPHORE_SIGNAL`): el orden de la cola hace que
  la señal llegue después del frame anterior, como exige la especificación.
- Nuevos ops de soporte: `AGB_OP_CMD_RESET` (59), `AGB_OP_CMDPOOL_RESET` (60),
  `AGB_OP_SEMAPHORE_SIGNAL` (61), `AGB_OP_PHYSICAL_FEATURES` (62),
  `AGB_OP_PHYSICAL_LIMITS` (63), `AGB_OP_FORMAT_PROPERTIES` (64) e
  `AGB_OP_IMAGE_FORMAT_PROPERTIES` (65). El dispositivo host ahora **habilita todas las
  features que el driver declara**, y el invitado informa de las features, límites y formatos
  reales en lugar de constantes inventadas.

### Evidencia física de Present

`scripts/qa/agb-wsi-demo.sh` (Xvfb + PRoot, `agb_swapchain_demo`): tres frames con clear
distinto, presentados y **leídos de vuelta de la ventana X11** con `XGetImage`:

```
[agb-wsi] present supported=1
[agb-wsi] caps images=2..4 extent=160x160
[agb-wsi] format=44 colourSpace=0
[agb-wsi] swapchain 160x160 images=3
[agb-wsi] frame 0 index=0 window pixel bgr=51,178,26 expected=51,179,26
[agb-wsi] frame 1 index=1 window pixel bgr=140,51,204 expected=140,51,204
[agb-wsi] frame 2 index=2 window pixel bgr=230,64,38 expected=230,64,38
[agb-wsi] OK
```

El píxel leído es el que la app muestra en su SurfaceView: no hay PPM intermedio ni captura
del host. Artefacto: `files/agb/swapchain-demo.ppm` (escrito por la demo).

### DXVK: hasta dónde llega y por qué se detiene

Con la WSI en su sitio, `dxvk-smoke.exe` ya crea instancia, adaptador y dispositivo:

```
info:  Mali-G72:
info:    Driver: 38.1.0
info:    Vulkan: 1.1.0
info:    Memory Heap[0]: Size: 3557 MiB
info:  D3D11CoreCreateDevice: Probing D3D_FEATURE_LEVEL_11_0
err:   D3D11CoreCreateDevice: Requested feature level not supported
D3D11_FAIL step=D3D11CreateDeviceAndSwapChain hr=0x80070057
```

El motivo no está en el puente: son features **obligatorias para DXVK 1.10.3 en cualquier
feature level** (las fuerza `GetDeviceFeatures()` incluso para 9_1) que el driver propietario
de Mali-G72 no expone:

| Feature de Vulkan | Mali-G72 (driver 0x09801000) | DXVK 1.10.3 |
|---|---|---|
| `textureCompressionBC` | 0 | forzada |
| `depthClamp` | 0 | forzada |
| `fillModeNonSolid` | 0 | forzada |
| `shaderClipDistance` / `shaderCullDistance` | 0 / 0 | forzadas |
| `multiViewport` (9_3+) | 0 | forzada |
| `dualSrcBlend` (10_1+) | 0 | forzada |
| `logicOp` (11_1) | 0 | opcional |

Además, a partir de 10_0 DXVK fuerza `VK_EXT_transform_feedback` y
`VK_EXT_host_query_reset`, que Mali sí tiene, y usa `shaderDrawParameters`
(`VK_KHR_shader_draw_parameters`), también presente. El bloqueo es por tanto de
**capacidades del driver**, no del ICD: sin compresión BC ni dual-source blend no hay D3D11
que emular, y DXVK lo rechaza de forma explícita en vez de renderizar mal.

Consecuencia para la ruta AGB: DXVK sobre el driver Mali propietario no es viable. La ruta
correcta es mantener el mismo transporte e ICD y poner **PanVK/Turnip** debajo (la app ya lo
propone como candidata recomendada para Bifrost), o un traductor D3D que no exija BC
(transcodificación BC→ASTC), que no es DXVK.

---

## 3 sexies. Hito 4: registro ACV y texturas BC virtuales

### Registro de capacidades virtuales (ACV)

`agb_caps.c` construye un registro con el estado **real** de cada capacidad: `NATIVE` cuando el
driver la expone, `EMULATED_VERIFIED` solo cuando existe un módulo que la reproduce y ha pasado
su autoprueba, `UNSUPPORTED` en el resto. El invitado lo recibe con `AGB_OP_ACV_REPORT` (66) al
crear la instancia y **solo** enciende `textureCompressionBC` en las features anunciadas si el
host reporta los siete formatos BC verificados; el `VkDevice` físico nunca recibe una feature
que Mali no tenga. El log del host deja la tabla a la vista (`acv:`), incluida la lista de
features nativas y de extensiones del host.

### Decodificación BC en el host

`agb_bc.c` + `bcdec.h` (iOrange, Unlicense) decodifican BC1/BC2/BC3/BC4/BC5/BC6H/BC7 en el
host Bionic (aarch64, NEON disponible) durante `vkCmdCopyBufferToImage`, que es como DXVK sube
las texturas (staging host-visible). La imagen real que ve Mali usa el formato sustituto más
estrecho que el driver acepta, elegido con `vkGetPhysicalDeviceFormatProperties`:

| BC virtual | Sustituto en Mali-G72 | `VkFormat` destino |
|---|---|---|
| BC1/BC2/BC3/BC7 | RGBA8 (o sRGB) | 37 / 43 |
| BC4 | R8 (fallback RGBA8) | 9 |
| BC5 | R8G8 (fallback RGBA8) | 16 |
| BC6H | RGBA16F (HDR conservado) | 97 |

El invitado conserva el formato BC: no cambia el tipo de imagen muestreada (el tipo Vulkan no
lleva formato), así que ni el SPIR-V ni los descriptores necesitan traducción. Los formatos BC
virtuales responden con las capacidades del sustituto **solo** para sampled/transfer y
filtro lineal; se rechazan como color attachment, depth o storage.

### Evidencia física (Galaxy A50)

Autoprueba del host (decodificador, antes de anunciar nada):

```
bc plans: bc1=1 bc2=1 bc3=1 bc4=1 bc5=1 bc6h=1 bc7=1 verified=0x7F
acv: bc_formats=7/7 virtual_features=0x1 native_ext=0xF
```

Demo glibc `agb_bc_demo` dentro del PRoot real: siete texturas de 16x16 con tres mips, bloques
reales subidos y mip 0/mip 1 muestreados por vistas separadas:

```
[agb-bc] device=Mali-G72 textureCompressionBC=1
[agb-bc] bc1 mip0 sample=255,0,0 expect=255,0,0
[agb-bc] bc2 mip0 sample=255,0,0 expect=255,0,0
[agb-bc] bc3 mip0 sample=255,0,0 expect=255,0,0
[agb-bc] bc4 mip0 sample=255,0,0 expect=255,255,255 mask=0x1
[agb-bc] bc5 mip0 sample=255,0,0 expect=255,0,0 mask=0x3
[agb-bc] bc7 mip0 sample=255,255,255 expect=255,255,255
[agb-bc] bc6h mip0 sample=0,0,0 expect=0,0,0
[agb-bc] result=ok failures=0
```

En el host, cada copia deja el mapeo y el tamaño real decodificado:

```
create-image 16x16 fmt=137->37 mips=3 usage=0x6 tiling=0
bc-decode fmt=137->37 mip=0 16x16 src=256 bytes
create-image 16x16 fmt=139->9  mips=3
bc-decode fmt=139->9  mip=1 8x8 src=32 bytes
create-image 16x16 fmt=141->16 mips=3
create-image 16x16 fmt=143->97 mips=3
```

### Límites de esta primera versión BC

- Solo `arrayLayers == 1` (el invitado rechaza arrays BC; DXVK que cree array textures BC
  seguirá fallando, documentado).
- El buffer origen debe ser host-visible: si no, la copia BC devuelve `AGB_ERR_UNSUPPORTED` en
  vez de inventar datos.
- El staging de cada copia se libera en `vkQueueWaitIdle`/`vkDeviceWaitIdle`/cierre; un cliente
  que nunca llegue a idle acumula memoria hasta desconectar.
- `verified` es la intersección de planes reales y autoprueba: si faltara un formato, **no** se
  anuncia `textureCompressionBC` global (la feature de Vulkan es todo o nada).
- El smoke DXVK avanza ahora hasta `D3D11CoreCreateDevice: Probing D3D_FEATURE_LEVEL_11_0` y
  sigue rechazando el nivel por las features de rasterizado/SPIR-V que Mali no tiene
  (`depthClamp`, `fillModeNonSolid`, `shaderClipDistance`/`shaderCullDistance`,
  `multiViewport`, `dualSrcBlend`). BC ya no es el bloqueo.

---

## 3 septies. Hito 4: costes reales medidos

La instrumentación cuenta, por sesión de cliente, peticiones y bytes de socket, bytes de memoria
compartida, llamadas por operación, bloques/bytes/tiempo de decodificación BC y memoria de
staging viva; el invitado mide además el coste de presentar (espera de cola, copia GPU,
`agb_download` y `XPutImage`). El resumen se emite al desconectar el invitado y al destruir la
swapchain. No se declara ninguna mejora sin estas cifras.

Triángulo Bionic 128x128 (autoprueba de la app):

```
stats: req=50 sock_in=2856 sock_out=3520 shm_in=60 shm_out=65536
stats ops: image=1 shader=2 pipe=1 draw=1 submit=1 waitfence=1 qidle=0 didle=0 write=1 read=1 b2i=0
```

WSI real, 3 frames de 160x160 presentados en X11:

```
stats: req=103 sock_in=6584 sock_out=7884 shm_in=0 shm_out=307200
stats ops: image=3 shader=0 pipe=0 draw=0 submit=6 waitfence=6 qidle=3 didle=1 write=0 read=3 b2i=0
[agb-wsi] present stats: frames=3 bytes=307200 wait_ms=0 blit_ms=6 download_ms=1 xput_ms=1
```

`shm_out=307200` son exactamente 3 × 160×160×4: cada frame cuesta una lectura completa, sin
trucos de compresión. La copia GPU + fence domina (~2 ms por frame de 160x160 en este equipo);
`agb_download` y `XPutImage` suman ~0,7 ms por frame. Es el coste del present actual, que se
conserva como referencia.

Demo BC (7 texturas 16x16 con 3 mips, subida y muestreo de mip 0/1):

```
stats: req=517 sock_in=38232 sock_out=31080 shm_in=919584 shm_out=919584
stats ops: image=8 shader=2 pipe=1 draw=14 submit=14 waitfence=14 qidle=0 didle=1 write=23 read=23 b2i=42
stats bc: blocks=294 src=4032 dst=18144 us=998 staging_live=0 staging_peak_bufs=42 staging_bytes=18144
```

294 bloques BC (4.032 B comprimidos) se expanden a 18.144 B en **998 µs** en total, con 42
staging buffers vivos en el pico y liberados en `vkDeviceWaitIdle`. A este tamaño el decodificador
no es el cuello de botella; el coste real de DXVK vendrá de texturas mayores y de cuántas copias
lleguen antes de un idle, que es justo lo que el contador `staging_peak_bufs` vigila.

---

## 4. Commits

| Commit | Contenido |
|---|---|
| `ff00981` | Perfilador AGB nativo + parser + persistencia + router + UI + tests + evidencia física |
| `6990132` | Documentación del primer hito |
| `8faea8f` | Host Bionic, transporte por socket/SCM_RIGHTS y primer frame real desde el invitado Bionic |
| `46fdc7f` | ICD invitado glibc, loader de Vulkan de Linux y primer frame desde Linux |
| `5d3c8a2` | Kit de runtime real, PRoot verificado, SO_PEERCRED y carga útil de 64 KiB |
| `7b54d0b` | Subconjunto DXVK del ICD (descriptores, samplers, push constants, barreras), demo de texturas, cliente x86_64 bajo Box64 y primer intento DXVK hasta `VK_KHR_surface` |
| `77583ac` | WSI Xlib + swapchain reales (create/acquire/present/destroy), ops 59-65, features/límites/formatos reales del driver, demo de presentación verificado con `XGetImage` y límite de DXVK en Mali documentado |
| `5b1c10a` | Registro ACV con estados reales, decodificación BC1-BC7 en el host, formatos sustitutos por capacidad del driver, mips/vistas y demo BC verificado en el A50 |
| `3401406` | Instrumentación de costes reales: socket/shared memory, ops, bloques BC y staging, y tiempos de present (cola, blit, download, XPutImage) |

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

### Hito 3 — texturas, ruta x86_64 y DXVK hasta la WSI

Dentro del PRoot real, con el ICD ampliado (descriptores, sampler, push constants, draw
indexado, copia buffer→imagen, barreras con layout):

```
[agb-tex] sample0 at 42,42 = 128,0,0 (expect 128,0,0)
[agb-tex] sample1 at 85,42 = 0,255,0 (expect 0,255,0)
[agb-tex] sample2 at 42,85 = 0,0,128 (expect 0,0,128)
[agb-tex] sample3 at 85,85 = 128,255,128 (expect 128,255,128)
[agb-tex] nonbg=5852 samples=ok ppm=/opt/agb/texture-proot.ppm
[agb-tex] OK
```

Cliente Vulkan **x86_64** (glibc, sin Bionic) bajo Box64, con el loader nativo y el ICD AGB
aarch64:

```
[agb-demo] device=Mali-G72 api=1.1.0 vendor=0x13B5 driver=0x09801000
[agb-demo] frame 160x160 nonbg=4604 avg=30,32,41 center=0x667184
[agb-demo] OK ppm=/opt/agb/triangle-x64.ppm
```

Presentación real (X11, sin PPM intermedio; tres frames con colores distintos):

```
[agb-wsi] swapchain 160x160 images=3
[agb-wsi] frame 0 index=0 window pixel bgr=51,178,26 expected=51,179,26
[agb-wsi] frame 1 index=1 window pixel bgr=140,51,204 expected=140,51,204
[agb-wsi] frame 2 index=2 window pixel bgr=230,64,38 expected=230,64,38
[agb-wsi] OK
```

D3D11 (Wine 10.10 + DXVK 1.10.3 + Box64 + ICD AGB): DXVK crea instancia, adaptador y
dispositivo, y se detiene al comprobar las features obligatorias, que el driver Mali no
ofrece (§3 quinquies).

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
- **El ICD invitado sigue siendo un subconjunto y lo declara**: cubre descriptores,
  samplers, push constants, texturas, index buffers, estado dinámico, copias, barreras, reset
  de command buffers y WSI Xlib/swapchain; **no** implementa render passes con depth real,
  queries, draw indirecto, ni extensiones además de `VK_KHR_surface`/`VK_KHR_xlib_surface`/
  `VK_KHR_swapchain`. No anuncia nada que no implemente ni se presenta como conforme.
- **Present = readback + XPutImage**: cada frame cuesta una copia de la imagen a un búfer
  host-visible y un `agb_download` fragmentado; es correcto y visible, no es zero-copy. La
  ventana debe existir antes de crear la swapchain y no se recrea al cambiar de tamaño
  (`vkCreateSwapchainKHR` con `oldSwapchain` no encadena todavía).
- **DXVK no puede arrancar en Mali-G72 con el driver propietario**: faltan features que
  DXVK 1.10.3 exige incluso para 9_1 (`textureCompressionBC`, `depthClamp`,
  `fillModeNonSolid`, `shaderClipDistance`/`shaderCullDistance`, `multiViewport`,
  `dualSrcBlend`). El puente no las falsea; el smoke test D3D11 se detiene ahí con un error
  explícito (§3 quinquies).
- **Limitaciones del transporte**: 2 MiB por subida/lectura (troceado en el ICD), 64 KiB por
  mensaje y un cliente a la vez; el host reutiliza el `VkDevice` entre clientes.
- **PRoot**: verificado con el runtime de la app (`files/runtime`, RootFS + PRoot del kit).
  El bundle externo de `/data/local/tmp` se descarta: no ejecuta ni `/system/bin/sh`
  (`execve` ENOENT/EACCES) ni como `shell` ni como `run-as`.
- **Arquitectura de DXVK, resuelta**: Box64 sustituye `libvulkan.so.1` por el loader
  nativo aarch64, así que DXVK (x86_64) usa el ICD AGB aarch64; el ICD x86_64 existe y carga
  bajo `dlopen`, pero no es la ruta de Wine (`agb-demo-x64.sh` ya apunta al ICD aarch64).

## 7. Siguiente objetivo técnico

1. Poner **PanVK/Turnip** debajo del mismo transporte AGB (mismo ICD/ops): es la única vía
   para que DXVK encuentre las features que exige en Mali. La app ya lo propone como ruta
   recomendada para Bifrost.
1 bis. Si se quiere D3D11 con el driver propietario, hace falta un traductor que no exija
   compresión BC (BC→ASTC), que no es DXVK.
2. Completar la WSI: recreación de swapchain al redimensionar, varios swapchains por proceso,
   y presentación sin bloqueo (hoy `vkQueuePresentKHR` espera a la cola).
3. Presentación real en la Surface de Compose (AHB/zero-copy) queda como optimización
   posterior, no como requisito de este hito.

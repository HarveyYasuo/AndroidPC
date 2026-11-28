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

## 4. Commits

| Commit | Contenido |
|---|---|
| _(este hito)_ | Perfilador AGB nativo + parser + persistencia + router + UI + tests + evidencia física |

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

---

## 6. Limitaciones reales conocidas

- El perfil describe la GPU **de Android**; no demuestra que Wine/DXVK la vean.
- La clasificación por familia (Midgard/Bifrost/Valhall…) es heurística por nombre.
- PanVK/Turnip se proponen como **candidatas** según vendor/arquitectura; la verificación
  sigue siendo la prueba de invitado ya existente (`HardwareGpuPolicy`).
- No hay selector de versión DXVK/VKD3D todavía (fase 5).
- El nombre del runtime en la huella usa la versión de la app; se sustituirá por la versión
  real del motor cuando exista el selector.

## 7. Siguiente objetivo técnico

1. Cerrar la evidencia física del perfilador en el A50 (captura + logcat).
2. Diseñar el **host nativo Bionic** (`AGB Native Host`) con enumeración de GPU y creación de
   dispositivo, expuesto por socket UNIX + `memfd`/`ASharedMemory`.
3. Primer subconjunto del **ICD invitado** (instancia/dispositivo, buffer, imagen, pipeline,
   comandos, sincronización) y render de un triángulo verificable desde glibc.

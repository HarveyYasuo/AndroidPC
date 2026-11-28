# AGB — evidencia física

## Galaxy A50 (SM-A505F) · Android 14 (API 34) · Mali-G72 MP3

Capturas tomadas con la app debug (`com.harvey.androidpc.debug`) instalada por ADB:

| Archivo | Contenido |
|---|---|
| `galaxy-a50-perfil.png` | Perfil calibrado desde la UI: identidad, driver, capacidades y primeras rutas. |
| `galaxy-a50-rutas-y-prueba.png` | Rutas restantes (Turnip bloqueada con motivo, base Vulkan) y confirmación de aceleración. |

## Resultado del sondeo nativo (`AndroidPC-AGB`, logcat)

```
[AGB] perfil PROFILED: Mali-G72 Vulkan 1.1.213 ext=89 feat=45 bytes=7307
[AGB] prueba nativa: HARDWARE|name=Mali-G72|type=1|api=1.1.213|vendor=5045|device=1646329872|queue=0
```

- `status = PROFILED`, `deviceType = 1` (integrada), `vendorID = 0x13B5` (ARM).
- `deviceID = 0x62230010`, `driverVersion = 0x09801000`.
- **89 extensiones** de dispositivo enumeradas, **45 features** consultadas, documento de **7.307 bytes**.
- Heap único de **3.730.558.976 bytes** (3,47 GiB) con flag `DEVICE_LOCAL`; subgroup `size = 4`;
  una familia de colas gráficas (`flags = 0x07`, 1 cola).
- Formatos: ASTC LDR y ETC2 nativos (**sin BC**), RT `R16G16B16A16_SFLOAT`, `D24S8`/`D32S8`.

### Extensiones relevantes para el puente

```
VK_ANDROID_external_memory_android_hardware_buffer   (importable = true, dedicatedOnly = false)
VK_EXT_external_memory_dma_buf
VK_KHR_external_memory / _fd
VK_KHR_external_semaphore / _fd
VK_KHR_external_fence / _fd
VK_KHR_timeline_semaphore
VK_KHR_swapchain, VK_KHR_incremental_present, VK_KHR_shared_presentable_image
```

`ahb.compatibleHandles = 0x400` (solo `ANDROID_HARDWARE_BUFFER`), `ahb.features = 0x6`
(exportable + importable). **No hay `present_id` ni `present_wait`** en este driver.

### Features declaradas relevantes

`storageBuffer16BitAccess`, `uniformAndStorageBuffer16BitAccess`, `storageInputOutput16`,
`shaderInt16`, `multiview`, `samplerYcbcrConversion`, `variablePointers`,
`textureCompressionASTC_LDR`, `textureCompressionETC2`, `fragmentStoresAndAtomics`,
`shaderStorageImageReadWithoutFormat`, `shaderStorageImageWriteWithoutFormat`.

**No** aparecen `timelineSemaphore` como feature de dispositivo (solo la extensión), ni
`dynamicRendering`, ni `descriptorIndexing`, ni `shaderFloat16` (Vulkan 1.2/1.3 no
disponibles en este driver): la sonda no los inventa.

## Lectura para las siguientes fases

1. El driver Mali del A50 **sí** expone importación de `AHardwareBuffer` y semáforos/fences
   por fd: es un candidato real para el host Bionic del puente (fase 3).
2. Vulkan 1.1 sin `dynamicRendering` ni `descriptorIndexing` obliga a que el ICD invitado
   implemente render passes clásicos y descriptor sets clásicos.
3. Sin `VK_KHR_present_id/present_wait`, la sincronización de presentación deberá apoyarse en
   fences/semáforos y en el propio WSI del host.

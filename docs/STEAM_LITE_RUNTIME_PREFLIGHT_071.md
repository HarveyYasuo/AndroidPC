# Steam Lite 0.7.1 — diagnóstico PE, dependencias estáticas y dispositivo Android

## Alcance

La 0.7.1 añade únicamente un **diagnóstico previo de solo lectura** sobre una
instalación que haya sido revalidada en esta sesión. No instala, descarga ni
ejecuta Wine, Box64 o ejecutables Windows. No modifica la copia de Avakin Life
(AppID 3165680, depot 3165681) ni los comprobantes inmutables de 0.7.0.

## Inspección PE/DLL

Una vez que «Verificar instalación de depots, sin copiar» termine con estado
`existing_verified` o `assembled`, selecciona un ejecutable previamente
identificado y pulsa «Inspeccionar DLL y subsistema».

El parser Rust lee `MZ`, `PE\0\0`, cabecera COFF, tabla de secciones,
campo `Subsystem` y directorio de importaciones estándar. Resuelve RVAs
hacia offsets de secciones en archivo y enumera solo los nombres de DLL
descritos en `IMAGE_IMPORT_DESCRIPTOR`. Los límites son:

- Cabecera PE a offset máximo 4096; 96 secciones; cabecera opcional <=4096.
- Hasta 128 descriptores de importación; muestra hasta 48 nombres únicos.
- Nombre ASCII máximo 128 bytes; sin lectura de cadenas arbitrariamente largas.
- Lecturas pequeñas mediante `Read+Seek`; no mapea el archivo completo a RAM.
- `importsStatus=parsed` solo cuando aparece el descriptor final de cero.
  `incomplete`, `truncated` y `malformed` no se consideran listas exhaustivas.
- Requiere identidad exacta AppID/ejecutable de la última instalación
  revalidada *en memoria*. Tras reiniciar o cambiar de sesión, revalida la
  instalación antes de volver a inspeccionar.
- Se rechazan rutas fuera de la instalación privada y enlaces directos.

**Importante:** las DLL importadas no son necesariamente DLL faltantes. DLL
como `kernel32.dll` son componentes del entorno Windows. No se enumeran
cargas dinámicas mediante `LoadLibrary`, delay imports, plugins de Unity,
dependencias indirectas, anti-cheat, DRM, llamadas Win32 ni requisitos de
DirectX/Vulkan.

## Diagnóstico del dispositivo Android

La UI usa APIs Android públicas, sin root ni comandos del shell:

- ABI anunciadas mediante `Build.SUPPORTED_ABIS`.
- API Android y número de procesadores lógicos visibles.
- `ActivityManager.MemoryInfo.totalMem/availMem/lowMemory`: instantánea,
  no reserva disponible para el juego ni prueba de memoria estable.
- Versión OpenGL ES anunciada por `DeviceConfigurationInfo.reqGlEsVersion`.
- Versión Vulkan anunciada por el `PackageManager`, si el dispositivo
  declara la feature `FEATURE_VULKAN_HARDWARE_VERSION`. No verifica
  extensiones, drivers ni disponibilidad real de una superficie Vulkan.

El diagnóstico se etiqueta `wine_box64_not_integrated` incluso si otros
programas contienen componentes de compatibilidad. No se supone que Wine,
Box64 o un controlador gráfico específico funcionen en Android ARM64.

## Secuencia mínima de pruebas

1. Instala el APK de la rama 0.7.1 con el `libsteam_lite.so` ARM64 de
   **la misma revisión**, después de CI satisfactorio. Conserva la firma Debug
   y no desinstales AndroidPC.
2. Selecciona Avakin Life, consulta PICS y selecciona únicamente depot 3165681.
3. Pulsa **Verificar instalación de 1 depot, sin copiar**. Si no cambió,
   se espera `existing_verified`, 62 archivos, 345.800.173 bytes.
4. En `avakinLife.exe`, pulsa **Inspeccionar DLL y subsistema**.
   Comparte `status`, `subsystem`, `importsStatus` y los nombres de DLL.
5. Pulsa **Diagnosticar Android ARM64, RAM y APIs gráficas**.
   Comparte ABI, Android API, RAM anunciada y características gráficas.
6. No pulsemos «Crear copia de instalación»: la copia de 0.6.9 ya está
   verificada. No inicies Wine/Box64 ni descargues runtimes para esta fase.

## Compilación manual después de obtener un artefacto ARM64 válido

El artefacto `steam-lite-arm64-v0.7.1` es solo la biblioteca Rust. Compila
Kotlin/Compose desde la misma rama con Android SDK 37 y la firma Debug antigua.

```powershell
git fetch origin
git switch feature/steam-lite-runtime-preflight-071
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.1.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

El objetivo es recopilar evidencia para diseñar un runtime futuro, no
declarar que el juego ya es compatible.

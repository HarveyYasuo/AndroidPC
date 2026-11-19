# AndroidPC 0.8.0-rc6 — diagnóstico GPU verificable

**Objetivo:** distinguir un driver Vulkan fallido, OpenGL por software y una salida
incompleta de las herramientas, sin habilitar renderizado por CPU.

**Rama:** `feature/androidpc-gpu-diagnostics-086`; misma aplicación
`com.harvey.androidpc` con Steam Lite integrado; `versionCode=22`.

## ¿Por qué estaba bloqueado Avakin Life?

En el dispositivo de pruebas las utilidades ya están instaladas y se ejecutan.
La aplicación registró:

- `vulkaninfo: GPU no confirmada (código 1)`
- `glxinfo: GPU no confirmada (código 0)`

El código 0 de glxinfo **no** implica que el servidor X11 esté acelerado.
La salida original de ambas herramientas se perdía en el mensaje final y no
permitía conocer qué ICD falló ni qué GPU vio OpenGL.

## Cambios

- Sustituido `Icons.Filled.Help` obsoleto por
  `Icons.AutoMirrored.Filled.Help`, sin silenciar warnings de Kotlin.
- Los intentos Vulkan (ICD de motor o cargador del sistema) ahora imprimen
  `[GPU-DIAG]` con código de salida y hasta seis líneas relevantes del
  cargador/driver, sin volcados de miles de líneas.
- El intento `glxinfo -B` ahora registra `OpenGL renderer string` y
  `Accelerated: yes/no` cuando aparecen en la salida real.
- Se registra por separado `[GPU] Android EGL: ...` como **información del
  teléfono**, no como prueba de que Wine vea la misma GPU.
- Los mensajes del gestor de motores dejan claro que tener vulkaninfo y glxinfo
  instalados **no** garantiza aceleración gráfica.
- Cuando glxinfo muestra un renderizador software (llvmpipe/softpipe/etc.), el
  bloqueo lo indica expresamente. No se activa ningún fallback por CPU.

## Cómo diagnosticar en el dispositivo

1. Compilar e instalar esta candidata **sin desinstalar la app anterior**.
2. Intentar lanzar Avakin Life una sola vez.
3. En el registro del juego, buscar exclusivamente las líneas
   `[GPU] Android EGL`, `[GPU-DIAG]`, `[GPU] Bloqueado`.
4. Identificar:
   - Vulkan `exit=1` con `VK_ERROR_...`: el driver/cargador no ha pasado la prueba.
   - OpenGL renderer `llvmpipe` o `softpipe`: la ruta X11 no está acelerada.
   - `Accelerated: no`: el servidor GLX informa ausencia de aceleración.
   - No hay datos de salida: revisar ejecución de herramientas, permisos,
     montajes PRoot y driver ICD.
5. **No reinstalar los juegos, Wine ni los depots** para arreglar la ausencia
   de un driver GPU. No subir a producción un build que únicamente haya
   resuelto la disponibilidad de herramientas.

## Advertencia técnica

La detección de Android EGL puede indicar una GPU física incluso cuando el
guest PRoot/Wine no logra utilizarla. Xvfb y las bibliotecas de Mesa del rootfs
pueden exponer OpenGL por software. El paso pendiente es habilitar una ruta GPU
real compatible con la arquitectura/driver del móvil, y después confirmarla
con un sondeo de Vulkan/OpenGL dentro del mismo entorno que lanza el juego.

## Compilación

```powershell
git fetch origin
git switch --track origin/feature/androidpc-gpu-diagnostics-086

.\gradlew.bat :app:compileReleaseKotlin :app:testDebugUnitTest --no-daemon

.\scripts\build-androidpc-unified-release.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

Esta rama no ha sido compilada mediante Android SDK en el entorno remoto;
las pruebas de software requieren ejecución local y en dispositivo.
No se ha publicado a Play Console ni se han activado workflows de GitHub Actions.

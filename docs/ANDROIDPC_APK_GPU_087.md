# AndroidPC — iteraciones APK-only y diagnóstico de GPU Mali

**Objetivo:** no generar AAB durante diagnóstico; compilar solo el APK necesario para dispositivos.
**Rama:** `feature/androidpc-apk-gpu-path-087` (se basa en la candidata GPU `0.8.0-rc6`).
**App:** AndroidPC + Steam Lite integrada; `com.harvey.androidpc` para Release; `com.harvey.androidpc.debug` para Debug/Benchmark.

## Ruta de compilación local

En Windows PowerShell, desde la raíz del repositorio:

```powershell
git fetch origin
git switch --track origin/feature/androidpc-apk-gpu-path-087

# Primera vez, o solo cuando cambie el motor Rust:
.\scripts\build-androidpc-test-apk.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"

# Después, tras cada cambio solo de Kotlin/Compose:
.\scripts\build-androidpc-test-apk.ps1
```

El script compila por defecto **únicamente** `:app:assembleQa`; no invoca `bundleRelease`,
no crea AAB, no invoca `jarsigner` y **por defecto no ejecuta tests**.
La variante QA utiliza el mismo applicationId y firma local de Release, pero
no ejecuta minificación R8 ni reducción de recursos. También reutiliza el
Gradle Daemon en compilaciones consecutivas para evitar reinicios innecesarios
(se puede desactivar con `-NoDaemon`).
Su salida queda en `app/build/outputs/apk/qa/app-qa.apk`.
Comprueba que el APK contiene `lib/arm64-v8a/libsteam_lite.so` y SHA-256.

Para pruebas aún más rápidas sin la firma Release (paquete separado):
```powershell
.\scripts\build-androidpc-test-apk.ps1 -Variant Debug
```

QA evita R8 y permite probar el paquete real sin crear AAB.
Debug también omite minificación y permite usar firma de desarrollo, pero
instala el paquete `com.harvey.androidpc.debug` (separado, sin los datos de
`com.harvey.androidpc`). El flag `-RunTests` permite pruebas unitarias al
solicitarlas explícitamente. Para un APK optimizado de Release solo cuando
sea necesario, utilizar `-Variant Release`. No utilizar un APK con firma local para
actualizar una instalación Play si Play App Signing usó una clave distinta:
no desinstalar la aplicación para resolver conflictos de firma.

## Diagnóstico confirmado por el teléfono

- Android EGL: **Mali-G72**.
- Dentro de PRoot: `vulkaninfo --summary` termina con código **1**,
  `Failed to detect any valid GPUs in the current config`.
- Dentro de Xvfb: `glxinfo -B` termina con código **0** pero informa
  `Accelerated: no`, `OpenGL renderer: llvmpipe`.
- Por tanto **ninguna GPU física fue verificada dentro de Wine**.
  `direct rendering: Yes` no demuestra que el hardware esté siendo utilizado.

## Cambios de esta rama

- `findIcdInner()` no selecciona el controlador Mesa **Turnip** en
  teléfonos Mali, ya que está diseñado para Adreno.
- Desestima rutas ICD identificadas como software (p. ej. `lvp`) cuando
  busca una ruta explícita. La ausencia de ICD físico **no** habilita
  fallback.
- Ante un rechazo de GPU se agrega una línea **`[GPU-PATH]`**:
  familia del adaptador Android, visibilidad (no permisos) de
  `/dev/mali0`/`/dev/dri/renderD128` y nombres de JSON instalados en
  `/usr/share/vulkan/icd.d` dentro del RootFS.
- Siguen existiendo `[GPU-DIAG]` para errores Vulkan y el renderizador OpenGL.
  No se registra información privada, cookies, credenciales ni contenido
  de juegos.
- No modifica la configuración Xvfb, no instala un puente
  Bionic↔glibc, no sustituye los drivers del sistema, ni habilita software
  renderer.

## Próxima verificación

Con el APK instalado, intentar abrir el juego **una sola vez** y compartir:
`[GPU] Android EGL`, `[GPU-DIAG]`, `[GPU-PATH]`, `[GPU] Bloqueado`.

Si el contenedor no tiene acceso a un driver compatible con Mali-G72,
seguirán bloqueados los juegos. El siguiente paso técnico sería estudiar
un puente gráfico probado para ese SoC/ROM y las APIs que ofrece el kernel,
sin asumir que PanVK, VirGL ni controladores Bionic de Android funcionen
en cualquier dispositivo. No hay rendimiento o compatibilidad certificados
hasta ejecutar pruebas de GPU reales.

Esta rama no está compilada aquí en Android SDK ni desplegada a Play Console.

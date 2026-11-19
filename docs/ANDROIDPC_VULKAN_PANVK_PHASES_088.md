# AndroidPC 0.8.0-rc7 — Vulkan Android + PanVK glibc + control estricto de DXVK

**Rama:** `feature/androidpc-vulkan-panvk-stages-088`  
**Aplicación:** AndroidPC con Steam Lite integrado, sin apps separadas.  
**Modo de entrega:** exclusivamente APK QA, `versionCode=23`. **NO generar AAB para estas pruebas.**  
**Estado:** implementación de instrumentación/ruta experimental. Sin compilación Gradle ni prueba física remota verificadas.

## 0. Restricciones de seguridad

El Galaxy A50 (a50, Exynos 9610, Mali-G72) reportó:

- Android EGL: Mali-G72.
- `/dev/mali0` existe; no se detectaron nodos `/dev/dri/renderD*`.
- Android anuncia Vulkan 1.1 y el HAL `vulkan.universal9611.so` enlaza a `libGLES_mali.so`.
- Ubuntu/PRoot: `vulkaninfo --summary` no enumera GPU física (código 1).
- Xvfb/GLX: `glxinfo -B` informa `llvmpipe`, `Accelerated: no`.

**Un resultado positivo en Android NO autoriza arrancar juegos en Wine.**
El backend de Wine sigue bloqueando llvmpipe/lavapipe/SwiftShader.
No modificar `/vendor`, SELinux, nodos del kernel, prefijos Wine ni depots de Steam Lite.

## Fase 1 — Prueba Vulkan nativa de Android

- Biblioteca NDK ARM64 `libandroidpc_gpu_probe.so`, enlazada con el
  `libvulkan.so` del Android del dispositivo.
- Enumeración de `VkPhysicalDevice`, rechazo de dispositivo tipo CPU/virtual
  o nombre software y prueba de creación de `VkDevice` con cola gráfica.
- Resultado presentado en **Motores y descargas → Probar Vulkan nativo**.
- API y nombre de GPU corresponden al proceso Android, **no al Wine de Ubuntu**.
- CMake/NDK necesarios para compilar el nuevo JNI. Este coste es incremental
  y solo afecta a las compilaciones, no requiere AAB ni CI.

## Fase 2 — PanVK experimental sobre kbase

- **Motores y descargas → Importar PanVK glibc (prueba)** permite seleccionar
  un ELF ARM64 glibc crudo o un ZIP con una biblioteca `panfrost` correspondiente.
- La app valida arquitectura ELF `ET_DYN/AArch64`, presencia de la dependencia
  `libc.so.6`, tamaño máximo (100 MiB) y SHA-256. El archivo se copia dentro
  de `filesDir/engines/androidpc-panvk/<sha16>`; nunca se sobrescriben
  librerías del sistema. Estos requisitos **NO garantizan compatibilidad ni
  seguridad de un binario de terceros**.
- Los ZIP de **Android Bionic / AdrenoTools** (por ejemplo `meta.json` +
  `libvulkan_panfrost.so` compilado para Android) no sirven como ICD glibc
  de Ubuntu y deben rechazarse.
- La importación **NO carga ni habilita** el driver. Para probarlo el usuario
  debe confirmar por separado un aviso de riesgo de bloqueo del kernel/GPU.
- El test inicia únicamente `vulkaninfo --summary` dentro de PRoot con un
  manifiesto ICD aislado y rechaza código distinto de 0, dispositivo CPU o
  nombre que no sea Mali / controlador que no se identifique como PanVK.
- Si pasa, marca la biblioteca importada como candidata para sesiones Wine.
  **No se afirma que la presentación WSI X11, DXVK o juegos funcionen.**
  Puede desactivarse desde la misma pantalla sin desinstalar Wine.

### Referencias técnicas

- https://github.com/JimVulkan/mali-panvk — GPU Bifrost y kbase, compilaciones
  Bionic para emuladores/launchers; probado en G72 de otro dispositivo, NO en A50.
- https://github.com/zenithblue-oss/panvk-kbase-android — código kbase, opciones
  glibc y Bionic, empaquetado e integración experimental en frontends.
- https://github.com/zenithblue-oss/panvk-kbase-android/blob/main/docs/RUN-PC-GAMES-ON-MALI.md
  — la ruta Android Bionic requiere un wrapper WSI; la ruta glibc tiene un
  ICD separado, y **Wine + Box64/FEX no queda automáticamente verificado**.

**No se incluye ni descarga automáticamente ningún driver PanVK de terceros**
en esta rama. Para probar la fase 2 con hardware real se necesita un ELF
glibc ARM64 de PanVK compilado/obtenido de una fuente validada y confirmado
por el usuario. No instalar un ZIP Bionic de Winlator en el runtime Ubuntu.

## Fase 3 — Validación GPU dentro de Wine y DXVK

- El runtime ya contiene el filtro de GPU física mediante `vulkaninfo` y
  `glxinfo`; ninguna ruta por software puede iniciar el EXE.
- Tras una prueba PanVK explícita satisfactoria, `findIcdInner()` puede elegir
  el ICD glibc importado; `requireHardwareGpu()` repite el sondeo en cada
  lanzamiento y `DXVK_FILTER_DEVICE_NAME` fija el nombre de GPU verificado.
- Si el runtime solo ve llvmpipe o Vulkan sin GPU real, se bloquea el juego.
- **Pendiente de comprobación en hardware:** que el ICD glibc exponga las
  funciones Vulkan requeridas por DXVK y tenga integración Xlib/X11 WSI real
  con Xvfb. `vulkaninfo --summary` confirma enumeración, no presentación.
  No se habilita un fallback CPU para salvar ese problema.

## Compilación exclusivamente APK QA

```powershell
git fetch origin
git switch --track origin/feature/androidpc-vulkan-panvk-stages-088

# Si la biblioteca Steam Lite original YA está en jniLibs:
.\scripts\build-androidpc-test-apk.ps1

# Primera importación de Steam Lite, solo si falta libsteam_lite.so:
.\scripts\build-androidpc-test-apk.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

APK: `app/build/outputs/apk/qa/app-qa.apk`.

La script comprueba que el APK final incluye tanto `libsteam_lite.so`
como `libandroidpc_gpu_probe.so` (ARM64). No se ejecuta `bundleRelease`,
no se crea AAB ni se activa CI. Instalar NDK/CMake desde Android SDK Manager
puede ser necesario la primera vez que se compile la biblioteca JNI; después
Gradle puede reutilizar el resultado.

Para probar aislado sin tocar la aplicación Play, utilizar `-Variant Debug`.
El APK QA usa el identificador de app de producción pero firma de release
local: **puede no coincidir con la firma de Play App Signing**. Si Android
rechaza `adb install -r`, NO desinstalar ni borrar datos.

## Criterios de aceptación pendientes

- [ ] La build QA compila Kotlin + C/NDK en Windows sin errores.
- [ ] `Probar Vulkan nativo` devuelve nombre, tipo y versión de un
      `VkPhysicalDevice` en el Galaxy A50 (o un error real).
- [ ] Un PanVK glibc compatible se importa con SHA-256; ZIP Bionic se rechaza.
- [ ] El usuario confirma una prueba explícita. `vulkaninfo` debe enumerar
      Mali y reportar `panvk`, sin llvmpipe ni dispositivos CPU.
- [ ] Se prueba X11 WSI y las extensiones Vulkan requeridas por DXVK.
- [ ] Se realiza un ensayo de juego ligero; después Avakin Life, comparando
      arranque, FPS y fallos de Vulkan. No afirmarlo antes.
- [ ] El botón Desactivar PanVK restaura la selección anterior sin borrar datos.
- [ ] Firmas de APK y conservación de biblioteca Steam Lite comprobadas.

**Riesgo:** un controlador kbase experimental incompatible puede bloquear el
núcleo o reiniciar el teléfono. Nunca ejecutar el test sin que el usuario
acepte la advertencia y haya guardado su trabajo.

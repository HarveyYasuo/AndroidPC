# AndroidPC 0.8.0-rc4: GPU por hardware o lanzamiento bloqueado

**Estado: candidata en pruebas, NO publicada.** Se basa en Steam Lite integrado `0.8.0-rc3`.
Paquete: `com.harvey.androidpc`. `versionCode=20`, `versionName=0.8.0-rc4`.

## Política GPU obligatoria

- Se realiza una comprobación de **OpenGL ES en Android** mediante un contexto EGL efímero. Un renderer nulo, no identificable o explícitamente software impide el lanzamiento.
- **Antes de ejecutar wineboot o el EXE**, se comprueba el dispositivo que enumeran `vulkaninfo --summary` y/o `glxinfo -B` **dentro del contenedor PRoot/X11**. Si no hay un dispositivo Vulkan físico integrado/discreto o un OpenGL con `Accelerated: yes` y renderer no software, se cancela.
- En automático se prefiere Vulkan **si DXVK está instalado**. Sin DXVK se intenta OpenGL por hardware. Los perfiles explícitos Vulkan/DXVK y VKD3D requieren el motor correspondiente. OpenGL solo utiliza WineD3D builtin y evita overrides de DXVK.
- El software Vulkan (llvmpipe/lavapipe) y OpenGL (softpipe/swrast/SwiftShader) no es un fallback. Perfiles `Software` existentes no arrancan y esa opción se retira de la UI.
- En Vulkan, `DXVK_FILTER_DEVICE_NAME` restringe el adaptador al nombre detectado, utilizando exactamente el ICD que pasó el sondeo si se configuró uno. El arranque monitoriza las líneas de creación de dispositivo y mata el proceso si aparece un renderizador por CPU.
- El framebuffer visible se presenta por `GLXSurfaceView` usando GLES (por defecto para todos los juegos y el escritorio de prueba). No se permite elegir el canvas por CPU desde Ajustes durante las partidas.

## Consecuencias y limitaciones importantes

Esta versión **no instala automáticamente un bridge GPU compatible con cada móvil**. Instalar Vulkan/Mesa no convierte llvmpipe en GPU. Si el contenedor Wine ve exclusivamente llvmpipe (como en el registro de Avakin Life), **no lanzará el juego**; es el comportamiento solicitado. No hay confirmación todavía de que el driver móvil real esté expuesto correctamente al guest. Los controladores disponibles dependen del SoC, Android y del runtime instalado.

El programa `vulkaninfo` y `glxinfo` es obligatorio para verificar el contenedor. La instalación automática nueva de runtime agrega los paquetes Ubuntu `vulkan-tools` y `mesa-utils`. Los usuarios con runtime instalado antes de esta versión pueden carecer de dichas herramientas; **no desinstalar ni borrar el rootfs ni prefijos** como atajo. En ese caso, preparar las herramientas desde el gestor del runtime antes de usar esta versión en producción.

El camino de juego Bionic **sin PRoot está desactivado en rc4** porque todavía no se ha probado el dispositivo Vulkan real que utilizaría dicho entorno; podría ser más rápido, pero no cumple la política estricta sin un sondeo equivalente. Por tanto, no se asegura una mejora de velocidad. La presentación vía GLES sigue requiriendo transferir el framebuffer desde Xvfb a una textura: no se elimina toda la actividad de CPU.

## Cómo probar con PowerShell

```powershell
git fetch origin
git switch --track origin/feature/androidpc-hardware-gpu-only-084
.\gradlew.bat :app:compileDebugKotlin :app:compileReleaseKotlin :app:testDebugUnitTest --no-daemon

.\scripts\build-androidpc-unified-release.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

Si la rama ya existe localmente: `git switch feature/androidpc-hardware-gpu-only-084` y `git pull --ff-only origin feature/androidpc-hardware-gpu-only-084`.

## Pruebas que faltan antes de producción

- [ ] Compilar Debug y Release en un SDK compatible; pruebas JUnit completas.
- [ ] En el dispositivo cuyo registro indicaba `llvmpipe`, intentar abrir Avakin Life. Debe mostrarse **Juego bloqueado** sin lanzar su EXE.
- [ ] En un dispositivo con controlador acelerado disponible **dentro de Wine**, registrar `[GPU] VULKAN: <device>` o `[GPU] OPENGL: <device>` y comprobar su uso real durante la ejecución.
- [ ] Validar GPU en perfiles Auto, Vulkan, OpenGL, DXVK, VKD3D y la prohibición de Software, incluidos juegos Steam Lite.
- [ ] Medir latencias de startup y FPS tras introducir el sondeo (no hay datos cuantitativos aún).
- [ ] Comprobar el renderizador GLES de la presentación, los siete estilos de controles y la sincronización de imagen en horizontal.
- [ ] Comprobar el proceso de actualización desde Play Internal Testing sin borrar datos.
- [ ] Completar política de privacidad, verificación AAB y asunto de autorización con Valve.

**No se han ejecutado GitHub Actions ni se ha publicado nada.** Esta rama corrige política de renderizado; no incluye todavía la nueva sincronización offline de Steam Lite.

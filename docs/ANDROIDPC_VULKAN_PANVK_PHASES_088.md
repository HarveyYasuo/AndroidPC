# AndroidPC 0.8.0-rc7 — Vulkan Android + PanVK glibc + control estricto de DXVK

**Rama:** `feature/androidpc-vulkan-panvk-stages-088`  
**Aplicación:** AndroidPC con Steam Lite integrado, sin apps separadas.  
**Modo de entrega:** exclusivamente APK QA, `versionCode=23`. **NO generar AAB para estas pruebas.**  
**Estado de la ruta invitada:** el APK incluye PanVK como controlador predeterminado para la configuración validada del A50. El sondeo de controladores importados sigue disponible en QA.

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
- La app valida ELF64 little-endian `ET_DYN/AArch64` con los segmentos
  `PT_LOAD` y `PT_DYNAMIC`. Lee `DT_NEEDED` a través de `DT_STRTAB`, exige
  `libc.so.6` y rechaza dependencias Bionic, rutas absolutas, `RPATH/RUNPATH`
  y etiquetas de auditoría del cargador. También valida el tamaño máximo
  (100 MiB) y SHA-256. El archivo se copia dentro
  de `filesDir/engines/androidpc-panvk/<sha16>`; nunca se sobrescriben
  librerías del sistema. Estos requisitos **NO garantizan compatibilidad ni
  seguridad de un binario de terceros**.
- Los ZIP de **Android Bionic / AdrenoTools** (por ejemplo `meta.json` +
  `libvulkan_panfrost.so` compilado para Android) no sirven como ICD glibc
  de Ubuntu y deben rechazarse.
- El ZIP de diagnóstico puede incluir dependencias glibc ARM64 permitidas
  cuando el ICD las declara en `DT_NEEDED`. Se verifican junto con el ICD,
  y su ruta solo se pasa a los procesos de la prueba en PRoot.
- La importación **NO carga ni habilita** el driver. Para probarlo el usuario
  debe confirmar por separado un aviso de riesgo de bloqueo del kernel/GPU.
- El test ejecuta `ld-linux-aarch64.so.1 --list` para verificar dependencias y
  `vulkaninfo --summary` sin pantalla para comprobar la enumeración Mali/PanVK.
  Si esa comprobación pasa, ejecuta `vkcube` en un Xvfb separado (:87) y
  exige salida correcta y un cambio en los píxeles del framebuffer.
- La importación manual se reserva a pruebas explícitas, incluso si una
  versión anterior dejó una referencia activa. La pantalla permite limpiar
  esa referencia.

### Referencias técnicas

- [JimVulkan r10, commit 58f2c55](https://github.com/JimVulkan/mali-panvk/tree/58f2c55854bd48b18df756edb11f187af9cd2fde)
  compila con el NDK para Bionic/Android y enlaza gralloc Android. Su backend
  [kbase](https://github.com/JimVulkan/mali-panvk/blob/58f2c55854bd48b18df756edb11f187af9cd2fde/src/panfrost/lib/kmod/kbase_kmod.c)
  intenta CSF 1.21 y JM 11.31. La G72 es Bifrost v6 con JM. El autor probó la
  G72 del Tab S6 Lite, no la combinación de firmware y kernel de este A50.
  Los cambios tienen licencia MIT. Mesa y los headers Android mantienen sus avisos.
- [Zenith Blue](https://github.com/zenithblue-oss/panvk-kbase-android) ofrece builds
  Bionic y [glibc con X11/Wayland](https://github.com/zenithblue-oss/panvk-kbase-android/blob/cf70e02b918e1864cbcd746a7fefa57b96c673ce/scripts/build-glibc.sh).
  Su backend documenta kbase r32p0–r44p0 y valida JM con ABI 11.0 o mayor.
  La compilación Android del proyecto tiene pruebas G72 en un Galaxy S9.
  Su [publicación v26.3.1](https://github.com/zenithblue-oss/panvk-kbase-android/releases/tag/panvk-kbase-v26.3.1)
  indica que la compilación glibc no se probó en un dispositivo.
  [Avisos y licencias](https://github.com/zenithblue-oss/panvk-kbase-android/blob/main/NOTICE.md).
- https://github.com/zenithblue-oss/panvk-kbase-android/blob/main/docs/RUN-PC-GAMES-ON-MALI.md
  — la ruta Android Bionic requiere un wrapper WSI; la ruta glibc tiene un
  ICD separado, y **Wine + Box64/FEX no queda automáticamente verificado**.

La prueba manual usa un ELF glibc ARM64 confirmado por el usuario.
El controlador predeterminado usa exclusivamente el paquete glibc del APK
con SHA-256 fijo y su propia carpeta en `filesDir/engines`.

### Artefacto glibc v26.3.1 inspeccionado en Windows

- Artefacto `libvulkan_panfrost-glibc-aarch64.so`, 33 917 432 bytes. SHA-256 local
  coincide con el publicado:
  `063bcf0cacd6605458f01530e7fc4f4de43cda7d7a995d9518e1a6e38f5d0db6`.
- ELF AArch64 con `libc.so.6`, `ld-linux-aarch64.so.1` y símbolos hasta
  `GLIBC_2.38`. Usa, entre otras, `libdrm.so.2`, Wayland, XCB, XCB DRI3/Present,
  `libxshmfence.so.1` y `libSPIRV-Tools.so`. El manifest publicado declara
  1.4.363 y una ruta absoluta que pertenece a su instalación original.
- **No apto para importar tal cual.** Incluye `DT_RUNPATH` con
  `/var/tmp/panvk/v9/glibc-lib:/var/tmp/panvk/x11-sysroot/lib`. Hace falta una
  compilación para el RootFS objetivo sin esas rutas del host de build y con las
  dependencias disponibles en el invitado. El artefacto se inspeccionó sin cargarlo.

### Sondeo autorizado en el Galaxy A50

Se preparó una copia de diagnóstico del artefacto v26.3.1. Solo se retiró
la entrada `DT_RUNPATH` de su tabla dinámica. Se conservaron los 18
`DT_NEEDED` y los símbolos del ICD. SHA-256 de la copia:
`86d60f5a3c42adad5599f119877b95cc7332562ae988c53231b839be6cddce4f`.

1. El primer intento terminó con código 127: el RootFS no tenía
   `libSPIRV-Tools.so`. Se enlazó esa biblioteca localmente a partir del
   [paquete ARM64 de Ubuntu Noble](https://packages.ubuntu.com/noble-updates/arm64/spirv-tools)
   y se comprobaron las cinco exportaciones requeridas por el ICD. SHA-256:
   `262fd5eaed3d35b54da19624c7bb4646a12b236355ae4e6b2d240460c2872635`.
2. Con SPIRV aislado, el cargador resolvió los nombres de las dependencias, pero
   `vkCreateInstance` falló porque Wayland no exportaba `wl_fixes_interface`.
   Se verificó el símbolo en
   [Wayland 1.24, Ubuntu ARM64](https://packages.ubuntu.com/resolute/arm64/libwayland-client0)
   y se incluyeron las bibliotecas DRI3 y Present de Debian ARM64 que exportan
   `xcb_dri3_import_syncobj_checked` y `xcb_present_pixmap_synced`.
3. Con las cuatro dependencias aisladas se superó la resolución de bibliotecas.
   El primer `vulkaninfo` se detuvo buscando el display :0 heredado del entorno
   Wine. La enumeración se separó de la prueba X11 y se ejecuta sin `DISPLAY`.
4. En el A50, la QA instalada comprobó las dependencias del paquete
   `703c61c88a03…` y enumeró **Mali-G72 MC3** con PanVK. `vkcube --c 60`
   terminó con código 0 en el display :87 y cambió el checksum de los
   píxeles del framebuffer. Tras el sondeo no quedaron procesos
   `vulkaninfo`, `vkcube` o `Xvfb` activos.

El ZIP probado tiene SHA-256
`fc78958beaa5085422de23c701366f52248d1513b7cf01b4a02e4737333f7bb9`.
Las bibliotecas extraídas se verificaron con metadatos ARM64 de cada
distribución. Las versiones XCB usadas fueron `1.17.0-2+b1` de Debian Trixie.

Las dependencias se cargan directamente del paquete de prueba. El RootFS
conserva sus bibliotecas instaladas. Este paquete se generó localmente y no
forma parte del APK ni de los archivos del repositorio.

## Fase 3 — Validación GPU dentro de Wine y DXVK

- El runtime ya contiene el filtro de GPU física mediante `vulkaninfo` y
  `glxinfo`; ninguna ruta por software puede iniciar el EXE.
- `requireHardwareGpu()` ejecuta el sondeo en el entorno PRoot de lanzamiento.
  `DXVK_FILTER_DEVICE_NAME` pide a DXVK seleccionar el nombre detectado. La
  selección efectiva se confirma en el registro de DXVK.
- Si el runtime solo ve llvmpipe o Vulkan sin GPU real, se bloquea el juego.
- X11 WSI pasó con `vkcube` en el A50. Queda comprobar las funciones necesarias
  para DXVK y presentar un frame Direct3D desde Wine/Box64. La prueba de
  `vulkaninfo --summary` se usa para identificar la GPU en el invitado.

### Punto de ruptura en el A50

ADB confirmó `a50`, `exynos9610`, `universal9611` y kernel `4.14.194 - Mint Beta 1413`.
El HAL Android es AArch64 Bionic: `DT_NEEDED` enumera `libc.so`,
`libnativewindow.so`, `libgralloctypes.so`, `libhidlbase.so` y otras
bibliotecas Android. No es un ICD glibc que pueda cargar directamente Ubuntu.
El nodo `/dev/mali0` corresponde a kbase. Sin nodos DRM, el Mesa Linux
convencional tampoco tiene el dispositivo que espera su backend DRM. El driver
GLES del teléfono anuncia `r38p1`; eso identifica la biblioteca de usuario.
La lectura de `/sys/module/mali_kbase/version` fue denegada en ADB y el
handshake de ABI kbase JM queda pendiente.

Superadas esas barreras, aún hacen falta una creación de dispositivo y
swapchain X11 con un frame presentado, y una prueba D3D por Wine/Box64
que registre qué GPU creó DXVK. [DXVK 2.7](https://github.com/doitsujin/dxvk/wiki/Driver-support/d8faa75d1cc72b5a4483037598e55f1838ad17ff)
requiere Vulkan 1.3 y funciones como `VK_EXT_robustness2`. La versión de Vulkan
de Android, por sí sola, no satisface ese requisito en el invitado.

### Evidencia local y física del 18 de noviembre de 2026

- QA `0.8.0-rc7` (23), compilado con NDK r28c y CMake 3.22.1 para
  `arm64-v8a`. Se verificaron ambas bibliotecas empaquetadas,
  `libsteam_lite.so` y `libandroidpc_gpu_probe.so`.
- `adb install -r` actualizó desde rc6 con la misma firma y fecha de primera
  instalación. La pantalla de juegos conservó las entradas existentes y se
  abrió Steam Lite · Biblioteca.
- En la pantalla **Probar Vulkan nativo**, JNI devolvió
  `HARDWARE|name=Mali-G72|type=1|api=1.1.213|vendor=5045|device=1646329872|queue=0`.
  `vkCreateDevice` pasó; el sondeo no presenta imágenes.
- El diagnóstico dentro de PRoot terminó con código 0. Reportó glibc 2.39,
  `vulkaninfo` presente y `/dev/mali0` visible. La prueba de permisos `test -r/-w`
  pasó. Aún no se probó abrir el nodo ni negociar la ABI kbase en el invitado.
  No apareció ningún `/dev/dri/renderD*`. Entre los manifiestos del RootFS
  figuran `panfrost_icd.json`, `freedreno_icd.json` y `lvp_icd.json`.
- El inventario actual no carga ICD. Las salidas de `vulkaninfo --summary`
  y `glxinfo -B` del diagnóstico inicial son evidencia anterior, no una
  ejecución nueva. La biblioteca experimental no se cargó.
- `:app:testDebugUnitTest` pasó con 64 pruebas y cero fallos.
  `:app:lintQa` produjo 0 errores, 93 advertencias y 11 sugerencias.
- Los resultados nuevos se pueden recuperar con
  `adb logcat -d -s AndroidPC-GPU:I "*:S"`.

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

### Sonda Direct3D 11 con DXVK

```powershell
.\scripts\build-dxvk-smoke.ps1
.\scripts\build-androidpc-test-apk.ps1 -RunTests
```

El primer comando usa MSVC x64 y el Windows SDK para generar el ejecutable
de prueba ignorado por Git. La QA ofrece **Probar Direct3D 11 con DXVK** en
Motores, junto al candidato PanVK. Crea un prefijo temporal, copia las DLL
x64 del DXVK activo y ejecuta la sonda con Box64 en un escritorio virtual
de Wine sobre el display X11 :87. Solo se considera un éxito si DXVK registra
su versión, la sonda reporta la Mali como adaptador de hardware, `Present`
completa los 16 frames y se leen ambos colores tanto en el backbuffer de
Direct3D como en el framebuffer de Xvfb. El prefijo se crea únicamente para
la prueba y se elimina al terminar.

En el Galaxy A50 (18 de noviembre de 2026), DXVK 3.0.2 seleccionó
`Mali-G72 MC3` (`vendor=0x13b5`, `flags=0x0`, nivel `11_0`). La sonda leyó
verde `#00ff00` y magenta `#ff00ff` del backbuffer, registró 16 llamadas a
`Present` con resultado `S_OK` y detectó ambos colores en Xvfb con el
escritorio virtual de Wine. La ejecución previa directamente por Wine
también completó 16 llamadas a `Present`. El punto muestreado en Xvfb
permaneció negro en esa ejecución. Al finalizar se comprobó el cierre de
Xvfb y Wine.
La prueba cubre este recorrido Direct3D 11. Quedan pendientes el inventario
individual de extensiones Vulkan y la compatibilidad con juegos.

### DOOM 64 en el Galaxy A50

En la QA, abrir **Biblioteca → DOOM 64 → Más opciones → Probar con PanVK
(QA)**. El prefijo `panvk-qa-doom64` se prepara por separado, con
`WINEPREFIX=/prefix` dentro de PRoot y un escritorio Wine de 960×540.
Wine debe crear `system.reg` y `kernel32.dll` antes de lanzar el juego.

El 19 de noviembre de 2026, `DOOM64_x64.exe` mostró la introducción, la
pantalla de título y la demo integrada. Durante el arranque del juego Mesa
registró `panvk: gpu_id 0x62210010 ... model Mali-G72`, asignaciones kbase
y presentación X11 a 960×540. El ensayo confirma Vulkan con PanVK para
esas escenas. Quedan pendientes la selección efectiva de DXVK para este
juego, una partida controlada y una medición de FPS.

### Avakin Life en el Galaxy A50

En la QA, **Biblioteca → Avakin Life → Más opciones → Probar con PanVK
(QA)** usa el prefijo separado `panvk-qa-avakin`. Steam Lite debe haber
verificado el AppID `3165680` en la sesión actual. La prueba solicita
Direct3D 11 en una ventana de 960×540 mediante opciones del reproductor.
[Manual de argumentos de Unity](https://docs.unity3d.com/2019.4/Documentation/Manual/PlayerCommandLineArguments.html)

El 19 de noviembre de 2026, Steam Lite verificó los 62 archivos del
depot `3165681` en la instalación existente. `avakinLife.exe` cargó
DXVK 3.0.2 y creó dispositivos Direct3D 11 en la Mali-G72 MC3.
El HUD identificó `panvk` tanto en la carga como en la pantalla de inicio
de sesión. El usuario confirmó que entró a una partida y que se jugaba
con fluidez. Quedan pendientes mediciones de rendimiento y pruebas en otros
modelos con distintos kernels antes de ampliar el soporte.

Al volver a abrir AndroidPC, el primer lanzamiento desde Biblioteca
recupera la sesión de Steam Lite guardada, comprueba en PICS las versiones
del registro e inicia la verificación nativa de la copia local. Si cambió
un manifiesto, falta un archivo o Steam requiere autenticación, AndroidPC
informa del problema antes de iniciar Wine.
Se comprobó con Avakin Life en dos inicios en frío del Galaxy A50 y desde
Biblioteca, con la sesión guardada y la instalación existente.

### PanVK predeterminado

Al usar **Iniciar** en un juego x64, AndroidPC selecciona el paquete
incluido si coinciden el modelo **SM-A505F**, Android 14, la placa
`exynos9611`, el hardware `exynos9610` y la compilación probada del kernel
**4.14.194 Mint Beta 1413**. La app comprueba que el renderer de Android
sea Mali-G72 y que el sondeo en PRoot encuentre **Mali-G72 MC3** con PanVK.
La selección automática se aplica a perfiles Automático, DXVK y Vulkan.
Se usa el prefijo habitual y se respeta la resolución configurada.
Si el sondeo falla, se aplica la comprobación habitual de GPU por hardware.

En el A50, el arranque normal de Avakin Life registró el ICD incluido
`703c61c88a03…`, DXVK 3.0.2, Mali-G72 MC3 y la creación de la cadena
de presentación. El juego mostró su pantalla de novedades. El paquete
incluye los avisos de licencia y el origen de los componentes en
`assets/panvk-notices`.

Firebase Test Lab ofrece teléfonos físicos para ampliar la cobertura.
Para comparar GPU y controladores en dispositivos de su catálogo, la carga
útil es la sonda reproducible de Direct3D 11, con el runtime Ubuntu/Wine
preparado en la propia prueba. La comprobación del kernel personalizado
se hizo localmente por ADB. [Catálogo y consulta con gcloud](https://firebase.google.com/docs/test-lab/android/available-testing-devices) · [Pruebas de instrumentación](https://firebase.google.com/docs/test-lab/android/instrumentation-test)

### APK de instrumentación para Firebase Test Lab

```powershell
.\scripts\build-dxvk-smoke.ps1
.\gradlew.bat -PandroidpcFirebaseTest=true :app:assembleQa :app:assembleQaAndroidTest
```

En la prueba de **instrumentación** se carga `app-qa.apk` en el campo de
la app y `app-qa-androidTest.apk`, en `app/build/outputs/apk/androidTest/qa/`,
en el campo del APK de prueba. El runner selecciona el caso
`FirebaseGraphicsTest`. Para la primera matriz, usar teléfonos físicos
ARM64, orientación vertical, idioma español y hasta 30 minutos para
permitir que el instalador descargue y prepare el runtime.

La prueba abre AndroidPC, comprueba el bloqueo de anuncios en Test Lab,
crea un dispositivo Vulkan de hardware en Android y prepara el kit con
el instalador habitual. Luego ejecuta una sonda D3D11 x64 con Wine y DXVK
que exige el adaptador de hardware detectado dentro de PRoot, 16 llamadas
exitosas a `Present` y ambos colores en el framebuffer Xvfb. Los pasos
quedan en logcat bajo `AndroidPC-TestLab`. La sonda usa su propio prefijo
temporal y se ejecuta sin cuentas de Steam o Avakin Life.

La script comprueba que el APK final incluye tanto `libsteam_lite.so`
como `libandroidpc_gpu_probe.so` (ARM64). No se ejecuta `bundleRelease`,
no se crea AAB ni se activa CI. Instalar NDK/CMake desde Android SDK Manager
puede ser necesario la primera vez que se compile la biblioteca JNI; después
Gradle puede reutilizar el resultado.

Para probar aislado sin tocar la aplicación Play, utilizar `-Variant Debug`.
El APK QA usa el identificador de app de producción pero firma de release
local: **puede no coincidir con la firma de Play App Signing**. Si Android
rechaza `adb install -r`, NO desinstalar ni borrar datos.

### Adreno por ADB en Android Device Streaming

El sondeo interactivo de QA admite el Galaxy S23+ (`dm2q`, Adreno 740)
y el OnePlus 10T 5G (`OP5552L1`, Adreno 730) con API 34 mediante un
argumento explícito de ADB. Usa el mismo Turnip Linux que la prueba del
OnePlus 11 y exige que Android y PRoot identifiquen la Adreno esperada
para cada modelo. El criterio visual exige los 16 `Present` y los dos
colores en Xvfb. [Ficha del OnePlus 10T](https://www.oneplus.com/es/10t/specs)

Para este modo se compilan los APK de QA y de instrumentación con
`-PandroidpcFirebaseTest=true` y el directorio de assets
`app/build/firebaseGpuAssetsWithWine`. Este paquete ya incluye RootFS,
Wine 10.10 p3, DD-Turnip y su dependencia de XCB. Antes de iniciar la
prueba hay que obtener el identificador remoto con `adb devices -l`.

```powershell
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
$serial = '<identificador ADB del dispositivo remoto>'
& $adb -s $serial install -r app/build/outputs/apk/qa/app-qa.apk
& $adb -s $serial install -r -t app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk
& $adb -s $serial shell am instrument -w -e androidpcInteractiveGpu true com.harvey.androidpc.test/com.harvey.pcruntimeparaandroid.FirebaseGraphicsRunner
```

En otra consola, `adb -s <serial> logcat -s AndroidPC-TestLab:I "*:S"`
muestra el avance. El instalador puede reutilizar el runtime dentro de
la misma sesión del dispositivo. El argumento ADB conserva el
comportamiento habitual de anuncios. La prueba automática de Firebase
conserva su comprobación del bloqueo de anuncios.

El OnePlus 10T 5G también es elegible en Test Lab con los mismos APK.
Selecciona únicamente el equipo físico `OP5552L1` en API 34, en español,
con un límite de 45 minutos. La instrumentación detecta la Adreno 730
en Android antes de preparar el runtime. [Catálogo de Google](https://docs.cloud.google.com/developer-device-platform/device-catalog)

La primera ejecución del OnePlus 10T (`CPH2415`, API 34) confirmó
Adreno 730 en Android con `deviceID=117637122` (`0x07030002`).
`vulkaninfo --summary` terminó con código 0, enumeró una GPU integrada
y registró Mesa Turnip con el nombre `Turnip Adreno (TM) 725`. El
sondeo comparaba los nombres y se detuvo antes de la presentación. El
código de Mesa usado por DD-Turnip clasifica ese ID como `FD725`,
también conocido como Adreno 730 v3 o 725 v1. La prueba solo admite
ese alias con el chip `0x07030002`, fabricante `0x5143` y controlador
Mesa Turnip.
[Tabla de chips de Mesa](https://chromium.googlesource.com/external/gitlab.freedesktop.org/mesa/mesa/+/f1ec46beaa6739fb15de953e6f4dc679b4e8c07f/src/freedreno/common/freedreno_devices.py)

En la segunda ejecución, Wine inició y DXVK leyó ambos colores del
backbuffer. Los 16 `Present` devolvieron `S_OK`. La ventana X11 estaba
visible, pero el framebuffer solo confirmó el verde `#00ff00`: `exit=25`.
`vkcube` cambió el framebuffer en otro Xvfb con el mismo ICD. Ese control
verifica la ruta Vulkan nativa por separado de la presentación con DXVK.

En la siguiente prueba del 10T, la sonda mantiene la ventana abierta
cuatro segundos tras los ocho `Present` de cada color. `xwd` registra
por separado la ventana de la sonda y la ventana raíz. Las líneas
`Captura X11` indican, de los 25 puntos muestreados, cuántos coinciden con
el color esperado y qué color hay en el centro. La aprobación sigue
requiriendo los dos colores en el framebuffer de Xvfb. En Test Lab,
solo el 10T incorpora `x11-apps:arm64` a la preparación de QA.

La tercera ejecución agotó el tiempo de Test Lab. A los 1680 s el
instalador estaba descargando DXVK. Después, Turnip volvió a verificar
el chip `0x07030002` y empezó el sondeo Xvfb. El registro disponible
termina antes de las capturas y del resultado de la prueba.

El APK de instrumentación incorpora ahora DXVK 3.0.2 con el tamaño y
SHA-256 del catálogo de AndroidPC. En el 10T de Test Lab, la prueba lo
instala antes de ejecutar el plan del runtime y omite la preparación del
prefijo compartido y los motores ajenos al sondeo. Wine sigue pasando
por `wineboot` en el prefijo aislado. El log emite los hitos de `wineboot`
y el resultado de cada captura conforme ocurren. Para la siguiente
ejecución, selecciona 45 minutos en las opciones avanzadas de Test Lab.
[Opciones de la consola de Firebase](https://firebase.google.com/docs/test-lab/android/firebase-console)

La prueba siguiente terminó en 21 min 48 s. DXVK leyó ambos backbuffers
y devolvió `S_OK` en los 16 `Present`. El framebuffer no confirmó
ningún color y las capturas de ventana y raíz se reportaron como
inválidas en las dos fases. El registro anterior descartaba el error
de `xwd` y no distinguía un archivo ausente de un formato incompatible.
La sonda ahora captura ambas superficies en paralelo, guarda el código
de salida y el error de cada comando y valida el archivo según su propia
cabecera. El resumen de la prueba conserva las dos líneas `Captura X11`.
El criterio de aprobación sigue siendo el muestreo del framebuffer.

El 20 de noviembre de 2026, la instrumentación en Firebase Test Lab
pasó en el **OnePlus 10T 5G físico (`CPH2415`, Android 14 / API 34)**
con los APK de QA de `abb01f1`. La combinación probada fue Adreno 730
(`0x07030002`), DD-Turnip Linux v0.8.0 (`FD725`), Wine 10.10 `-p3` y
DXVK 3.0.2.

| Color esperado | Ventana X11 | Raíz de Xvfb |
| --- | --- | --- |
| `#00ff00` | 25/25, centro `#00ff00` | 25/25, centro `#00ff00` |
| `#ff00ff` | 25/25, centro `#ff00ff` | 25/25, centro `#ff00ff` |

La prueba confirma la presentación de Direct3D 11 en esa combinación
de dispositivo, controlador y runtime.

El 19 de noviembre de 2026 la prueba por ADB pasó en el Galaxy S23+
físico de Device Streaming, `SM-S916U` (`dm2q`), API 34. Vulkan de
Android y DD-Turnip Linux v0.8.0 dentro de PRoot confirmaron la Adreno
740. DXVK 3.0.2 seleccionó `VK_PRESENT_MODE_IMMEDIATE_KHR`, leyó
`#00ff00` y `#ff00ff` del backbuffer y completó los 16 `Present`.
Xvfb confirmó ambos colores con `PANVK_D3D11_PIXELS_OK` y la
instrumentación terminó con `OK (1 test)` en 269,895 s, incluida la
preparación del runtime. La sesión se devolvió al terminar.

El paso de la misma prueba de presentación en el S23+ valida esa
combinación de dispositivo y runtime. En el OnePlus 11, el registro
anterior sigue mostrando los 16 `Present` correctos y ausencia de los
colores en el muestreo de Xvfb. Queda por aislar qué diferencia entre
las dos ejecuciones explica ese resultado.

### DOOM 64 en el Galaxy S23+

El argumento adicional `-e androidpcQaDoom64 true` inicia el juego desde
la Biblioteca en lugar del ejecutable de diagnóstico D3D11. El APK de
instrumentación local lleva la carpeta `gamedata` suministrada para la
prueba bajo `qa-doom64/`. El APK de la app conserva solo sus assets de
QA. Se inicia `DOOM64_x64.exe` directamente, con un prefijo de prueba
separado y el ICD de Turnip aislado que pasó la comprobación en PRoot.

La instrumentación observa cambios de imagen en Xvfb y mantiene la
sesión de juego abierta 90 segundos para examinar el título y probar
los controles desde Android Studio. La aplicación muestra la sesión
habitual de juego con sus controles en pantalla. Los logs
`AndroidPC-TestLab` y `AndroidPC-GPU` permiten verificar el arranque y
el controlador que carga el juego.

En la sesión física del 19 de noviembre de 2026, el primer intento
completó el runtime pero el diálogo del instalador impidió abrir la
Biblioteca. El APK de instrumentación corregido cerró ese diálogo y
reaprovechó el runtime en la misma reserva. La prueba llegó desde la
demo y el título hasta una partida. El botón B de la superposición
envió Escape y permitió volver desde la demo a la pantalla de inicio.

```text
11-19 19:36:29.974 I/AndroidPC-GPU: [GPU-QA] Lanzando DOOM 64 con Turnip Adreno (TM) 740.
11-19 19:36:38.101 I/AndroidPC-GPU: DRIVER | LAYER: Using "Turnip Adreno (TM) 740" with driver: "[valor opaco omitido].so"
11-19 19:36:49.317 I/AndroidPC-TestLab: 4/4 DOOM 64 mostró fotogramas distintos en Xvfb. Ventana de 90 s para probar los controles.
```

El usuario cerró la sesión manualmente después de entrar en partida.
La desconexión de ADB devolvió 255 antes del resumen final de JUnit.
Quedaron verificados el arranque de DOOM 64, el uso de Vulkan en
Turnip y la imagen en movimiento. Las mediciones de FPS, estabilidad
prolongada y segundo arranque quedan pendientes.

### Resultados de Firebase Test Lab del 19 de noviembre de 2026

En Android 14 (API 34), la sonda JNI creó un dispositivo Vulkan de hardware
en el OnePlus 11 5G (CPH2449, Adreno 740) y el Pixel 8 (Mali-G715).
En los dos, `vulkaninfo --summary` salió con código 1 al enumerar GPU
en PRoot, antes de ejecutar DXVK. Ambos invitados declararon glibc 2.39,
sin motores Turnip o Mesa seleccionados. El inventario no detectó un nodo
DRM de render en ninguno de los invitados.

- **OnePlus 11.** PRoot veía `/dev/kgsl-3d0` y `test -r/-w` pasó.
  El archivo `freedreno_icd.json` está en el paquete ARM64 de [Mesa de
  Ubuntu Noble](https://packages.ubuntu.com/noble-updates/mesa-vulkan-drivers).
  En la copia de Noble `25.2.8-0ubuntu0.24.04.5` inspeccionada fuera del
  dispositivo, `libvulkan_freedreno.so` carece de la ruta de KGSL. El log
  de Firebase no incluye la versión exacta del paquete instalado.
- **Pixel 8.** PRoot veía `/dev/mali0` y `test -r/-w` pasó. El PanVK
  habitual de Mesa busca dispositivos DRM mediante los drivers
  [panfrost o panthor](https://chromium.googlesource.com/external/gitlab.freedesktop.org/mesa/mesa/+/09eccf7f48d780fa0337c05e5ccdb84810182b44/src/panfrost/vulkan/panvk_physical_device.c).
  El PanVK-kbase del APK no se seleccionó porque la activación automática
  exige el perfil del A50 validado. Zenith Blue reporta resultados de D3D11
  en Pixel 8 con [su propio entorno PanPlay](https://github.com/zenithblue-oss/panvk-kbase-android/blob/main/CHANGELOG.md#validation-firebase-test-lab-2026-10-27).
  El paquete glibc local conserva la huella del binario preparado para el A50.

El resultado de `test -r/-w` comprueba acceso aparente al nodo. La
compatibilidad de sus ioctls y la presentación X11 quedan por comprobar
en AndroidPC.

Para el OnePlus se inspeccionó en Windows el candidato
[DD-Turnip v0.8.0](https://github.com/Droid-Deck/Drivers-CI/releases/tag/DD-Turnip-v0.8.0)
(Mesa `baa3113193c96a78535f7db8e9b8b5e48a063db8`). El ZIP coincide con
el SHA-256 publicado,
`61a9eae797a55dd124c4f1bb73af3d8299804abe89be8471fb97b7f9c5196f1f`.
Su variante Linux `libvulkan_freedreno.so` coincide con el SHA-256 del
manifiesto,
`99c4b55875239d520d8762c2587bb9704aba6c0e3c8b3969050a03024d1c325e`.
`llvm-readelf` confirmó ELF64 AArch64, los símbolos del cargador ICD y
requisitos hasta `GLIBC_2.38`, compatibles con la versión 2.39 del invitado.
El binario contiene la ruta de KGSL y anuncia las superficies XCB y Xlib.
Sus dependencias de X11, Wayland y libdrm requieren validación en el RootFS
real. El candidato se inspeccionó sin cargarlo.

### Matriz aislada autorizada en Firebase

```powershell
$assets = .\scripts\prepare-firebase-gpu-assets.ps1
.\gradlew.bat -PandroidpcFirebaseTest=true "-PandroidpcFirebaseGpuAssets=$assets" :app:assembleQa :app:assembleQaAndroidTest
```

Usar la pareja de APK de esa compilación en **Instrumentación**. Seleccionar
OnePlus 11 5G (CPH2449) y Pixel 8 físicos, API 34, orientación vertical,
español y un [límite de 45 minutos](https://docs.cloud.google.com/sdk/gcloud/reference/firebase/test/android/run#--timeout).
La prueba limita la preparación del runtime a 35 minutos. El mismo APK de instrumentación elige
DD-Turnip en el OnePlus y el PanVK-kbase del APK en el Pixel. Los demás
modelos quedan fuera de esta matriz.

El APK de instrumentación lleva la variante Linux de Turnip, los avisos
y `libxcb-keysyms.so.1` de Ubuntu Noble ARM64, una dependencia directa de
Turnip que el Mesa de Noble no exige. PRoot usa una copia temporal con
hashes verificados. La prueba del Pixel selecciona el paquete PanVK del
APK sin activar un controlador persistente. Cada sonda comprueba primero
las dependencias glibc, después exige la GPU esperada dentro de PRoot y
finalmente comprueba los 16 frames y ambos píxeles de DXVK en Xvfb.
La prueba configura en el OnePlus la ruta X11 de copia de Mesa para
presentar en Xvfb. La activación automática sigue condicionada al perfil
validado del A50.

En la matriz aislada, el OnePlus 11 cargó DD-Turnip en PRoot y DXVK 3.0.2
creó el dispositivo D3D11 sobre la Adreno 740 (nivel de características
11_0). La primera lectura de su backbuffer devolvió verde (`#00ff00`).
El script salió con código 26 sin recibir el resultado final de
presentación. La lectura confirma el backbuffer de D3D11, mientras que
los fotogramas de la ventana en Xvfb quedan pendientes de validar.
La sonda registra por separado la entrada y el retorno de cada
`Present`, y conserva los errores de DXVK y Xvfb al fallar.

La repetición en el OnePlus confirmó dos retornos de `Present` y una
espera en la tercera llamada. El siguiente sondeo de este modelo usa
`dxgi.syncInterval = 0` en su configuración temporal para comprobar
la presentación en Xvfb sin VSync. El informe recoge el modo elegido
por Vulkan y sigue exigiendo 16 retornos correctos y ambos colores en
el framebuffer. [Configuración de DXVK 3.0.2](https://github.com/doitsujin/dxvk/blob/v3.0.2/dxvk.conf)

En la ejecución con ese ajuste, DXVK eligió `VK_PRESENT_MODE_IMMEDIATE_KHR`
en la Adreno 740, confirmó los dos colores con lectura D3D11 y completó
los 16 `Present`. El único punto leído en Xvfb, el centro, siguió negro
y el sondeo devolvió 25. El verificador ahora lee una cuadrícula de 5×5.
En la prueba aislada del OnePlus registra además la posición, el tamaño
y el estado de la ventana de Wine. Si se repite el código 25, ejecuta
`vkcube` con el mismo ICD y modo inmediato en otro Xvfb y registra si
cambia su framebuffer. Ese resultado es diagnóstico. Para aprobar DXVK
siguen siendo necesarios los 16 `Present` y ambos colores en Xvfb.

El Pixel 8 alcanzó el límite previo de 20 minutos durante la descarga
inicial del RootFS. La nueva instrumentación lleva el mismo Ubuntu Base
24.04.4-p2 en el APK de prueba (29 870 567 bytes). La instrumentación lo
comprueba contra el catálogo y lo copia a la caché solo cuando falta;
el instalador habitual vuelve a verificarlo antes de extraerlo. Las
demás descargas continúan por el instalador. El informe distingue un
límite agotado de un fallo del instalador e incluye la etapa y los
bytes disponibles de la descarga.

La siguiente ejecución del Pixel 8 completó RootFS y PRoot y llegó a
APT. La instalación terminó con código 100 al buscar varios paquetes
ARM64, entre ellos `vulkan-tools` y `mesa-utils`. El registro incluía
el fallo de instalación al final y dejaba abierta la causa del refresco
de índices. La preparación QA de Firebase configura los repositorios
oficiales de Ubuntu por HTTPS y usa la resolución DNS de Android para
sus dos hosts. Antes de instalar paquetes exige que
`apt-get update --error-on=any` complete el refresco. La verificación
TLS usa las autoridades de confianza de Android y APT verifica los
índices con el llavero de Ubuntu incluido en el RootFS. Falta confirmar
este recorrido en Firebase. [Documentación de APT sobre HTTPS](https://manpages.ubuntu.com/manpages/noble/man1/apt-transport-https.1.html)

La siguiente matriz del Pixel 8 completó APT por HTTPS, instaló Box64
y el runtime de Winlator y agotó los 35 minutos con
15 135 484 de 450 948 474 bytes de Wine 10.10 p3 descargados. Para repetir
ese dispositivo, se puede incluir el archivo exacto del catálogo en el
APK de instrumentación con `-WineArchivePath`:

```powershell
$assets = .\scripts\prepare-firebase-gpu-assets.ps1 -WineArchivePath .\dist\drivers\wine10-android-35-p3.tgz
.\gradlew.bat -PandroidpcFirebaseTest=true "-PandroidpcFirebaseGpuAssets=$assets" :app:assembleQa :app:assembleQaAndroidTest
```

La sonda prepara el archivo de caché con verificación de tamaño y SHA-256.
El instalador conserva su orden, verifica el archivo y extrae Wine cuando
llega a ese paso. La preparación sin `-WineArchivePath` genera la variante
ligera de la instrumentación para otras comprobaciones.

Otra ejecución del OnePlus 11 superó RootFS y PRoot. Su última línea
de avance quedó en 2/7 durante la instalación APT y Firebase agotó
el límite externo. El último paquete que aparece fue una muestra del
avance. La instrumentación ahora registra el estado cada minuto aunque
APT no escriba líneas. En Firebase QA, APT usa la salida directa de dpkg
y tiene un límite en PRoot de 5 minutos para refrescar índices o 15
para instalar. Los límites deben comprobarse con la siguiente ejecución
en dispositivo. [Códigos de GNU timeout](https://manpages.ubuntu.com/manpages/noble/man1/timeout.1.html)

El Pixel 8 completó el runtime y enumeró Mali-G715 MC7 por PanVK-kbase
en PRoot. La inicialización del prefijo temporal agotó los 175 segundos
de `wineboot -i`, con avisos de Box64 sobre bibliotecas nativas de D-Bus
y GStreamer. La preparación QA de ese modelo instala
`libdbus-1-3:arm64` y `libgstreamer-plugins-base1.0-0:arm64`.
El informe separa la inicialización de Wine de las comprobaciones de
presentación y conserva un extracto de `wineboot`. Queda pendiente
confirmar si estas dependencias permiten pasar a DXVK.

El siguiente resultado del Pixel 8 volvió a enumerar la Mali-G715 en
PRoot. `wineboot` alcanzó el arranque de `syswow64/rundll32.exe` y
terminó con 124. El log también mostró avisos de GTK, CUPS y de carga
de una dependencia de GStreamer. Ubuntu instala el núcleo de GStreamer
con el paquete base ya solicitado. El wrapper de GStreamer en Box64
0.4.4 upstream también declara GTK. La configuración QA del Pixel 8
añade GTK ARM64, que depende de CUPS, y registra la resolución de esos
SONAME por el enlazador de PRoot antes de arrancar Wine. El sondeo
conserva los primeros errores de carga distintos y el final de
`wineboot`. Su límite de inicialización en ese modelo pasa a 300
segundos.
[Dependencias de GStreamer](https://packages.ubuntu.com/noble-updates/libgstreamer-plugins-base1.0-0)
[Wrapper de GStreamer en Box64 0.4.4](https://github.com/ptitSeb/box64/blob/v0.4.4/src/wrapped/wrappedgstreamer.c#L1427)
[Dependencias de GTK](https://packages.ubuntu.com/noble/libgtk-3-0t64)

La última ejecución de instrumentación del Pixel 8 (API 34) pasó en
Firebase Test Lab. El caso exige el adaptador de hardware dentro de
PRoot, los 16 retornos correctos de `Present` y ambos colores en Xvfb.
El extracto de Logcat compartido para esa ejecución confirma el cierre:

```text
11-19 18:14:37.696 18792 18816 I AndroidPC-TestLab: [PANVK] DXVK x64 activo (3.0.2).
11-19 18:18:28.013 18792 18819 I AndroidPC-TestLab: [GPU-DIAG] info: DXVK: v3.0.2
11-19 18:18:28.014 18792 18819 I AndroidPC-TestLab: [GPU-DIAG] DXVK presentó 16 frames Direct3D 11 y Xvfb observó ambos colores.
11-19 18:18:28.016 18792 18823 I AndroidPC-TestLab: 4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores
```

Transcurrieron 3 min 50,320 s desde la selección de DXVK hasta la
confirmación de la prueba. Ese intervalo incluye la inicialización
del prefijo y el sondeo gráfico. Como esta ejecución combina cambios
en las dependencias y en el plazo de inicialización, queda por aislar
la causa del timeout anterior.

## Criterios de aceptación

- [x] La build QA compila Kotlin + C/NDK en Windows sin errores.
- [x] `Probar Vulkan nativo` devuelve nombre, tipo y versión de un
      `VkPhysicalDevice` en el Galaxy A50 (o un error real).
- [x] El paquete glibc de prueba se verificó, importó y mantuvo aislado.
- [x] El usuario confirma una prueba explícita. `vulkaninfo` debe enumerar
      Mali y reportar `panvk`, sin llvmpipe ni dispositivos CPU.
- [x] X11 WSI se prueba con cambio observable en el framebuffer de Xvfb.
- [x] Una sonda Direct3D 11 x64 presenta ambos colores en Xvfb mediante
      Box64, Wine, DXVK y PanVK, con la Mali como adaptador de hardware.
- [ ] Se comprueban las extensiones Vulkan requeridas por DXVK.
- [x] Se observa el arranque de DOOM 64 y Avakin Life en el Galaxy A50.
- [ ] Se prueban partidas en ambos títulos y se comparan FPS y fallos Vulkan.
- [ ] El control de activación anterior se puede limpiar sin borrar los archivos importados.
- [x] Firmas de APK, actualización con datos existentes y acceso a Steam Lite observados.

**Riesgo:** un controlador kbase experimental incompatible puede bloquear el
núcleo o reiniciar el teléfono. Nunca ejecutar el test sin que el usuario
acepte la advertencia y haya guardado su trabajo.

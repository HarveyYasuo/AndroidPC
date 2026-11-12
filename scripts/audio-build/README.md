# Audio nativo para páginas de 16 KB

Compilación ARM64 para Android API 26 con **NDK r28c (28.2.13676358)**. Conserva
PulseAudio **13.0**, libsndfile **1.0.28**, libltdl **2.4.6** y el módulo AAudio
original de Winlator. No usa WSL, Docker ni cambia la arquitectura de audio.

## Fuentes y cambios

- PulseAudio 13.0: tarball oficial; SHA-256 fijado en `build.sh`.
- libtool/libltdl 2.4.6: tarball GNU; SHA-256 fijado en `build.sh`.
- libsndfile y módulo AAudio: [brunodev85/pulseaudio-android](https://github.com/brunodev85/pulseaudio-android),
  commit `77c8a7217c5746d44787e78f9b141e7503c981f4`.
- `pa-page-size.patch`: `pa_page_size()` consulta `sysconf` en Android en vez de
  dar prioridad a macros de página fija. El configure debe detectar `sysconf`.
- Enlace con `-z max-page-size=16384 -z common-page-size=16384`.
- El daemon carga módulos dinámicamente; no preabre los módulos opcionales que
  AndroidPC no distribuye (`PREOPEN_LIBS=`).
- Se conserva la adaptación Bionic de configure del port original. Las opciones
  `-Wno-error` permiten compilar C antiguo con clang moderno; no eliminan las
  advertencias y no se usan para ignorar errores de enlace del daemon/probe.

El módulo AAudio y PulseAudio conservan sus licencias LGPL-2.1-or-later y avisos
de autor en las fuentes enlazadas. libltdl es LGPL; libsndfile es LGPL-2.1-or-later.
Los archivos fuente exactos y este parche permiten reconstruir los binarios.

## Windows

Requiere Git for Windows. `prepare-windows.ps1` descarga herramientas portables
con SHA-256 fijados bajo `build/audio16/tools`; no registra una instalación
global. Espacio aproximado: varios GB entre NDK, fuentes y objetos.

Ejecutar siempre los comandos largos en segundo plano con salida a un log:

```powershell
Start-Process powershell.exe -WindowStyle Hidden -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','scripts/audio-build/prepare-windows.ps1' -RedirectStandardOutput build/audio-tools.log -RedirectStandardError build/audio-tools.err.log
# Al terminar la preparación:
Start-Process 'C:\Program Files\Git\bin\bash.exe' -WindowStyle Hidden -ArgumentList 'scripts/audio-build/build.sh' -RedirectStandardOutput build/audio-build.log -RedirectStandardError build/audio-build.err.log
```

Resultado: `build/audio16/output/` contiene seis binarios para `jniLibs`, tres
módulos para `assets`, el probe de pruebas y `SHA256SUMS`. El script no sustituye
automáticamente los binarios versionados. Verificar antes de copiarlos:

```powershell
$audioFiles = @(Get-ChildItem build/audio16/output -Recurse -Filter *.so | Select-Object -ExpandProperty FullName)
& ./scripts/check-elf-pages.ps1 -Paths $audioFiles
```

Con todos los ELF válidos, copiar los seis `.so` principales a
`app/src/main/jniLibs/arm64-v8a/`, los tres de `modules/` a
`app/src/main/assets/pulseaudio/modules/` y el probe de `test/` a
`app/src/androidTest/jniLibs/arm64-v8a/`. El probe no entra en producción.
Al cambiar flags, toolchain o fuentes, usar un directorio de trabajo limpio
(conservar las descargas verificadas); no reutilizar objetos de otra configuración.

## Comprobación en dispositivo

`PulseAudioCompatibilityTest` ejecuta el daemon real, sustituye un módulo obsoleto,
compara los módulos extraídos con los assets, consulta el sink `AAudioSink` vía el
protocolo de PulseAudio y contrasta `pa_page_size()` con `sysconf`. No descarga
Wine ni necesita instalar el rootfs. Ejecutar solamente esta clase para no lanzar
el test de instalación completa del runtime:

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.harvey.pcruntimeparaandroid.PulseAudioCompatibilityTest'
```

Lanzar también ese comando en segundo plano y revisar el informe. Repetir en un
dispositivo ARM64 con `adb shell getconf PAGE_SIZE` igual a `16384`; un resultado
positivo en un teléfono de 4 KB no sustituye esa prueba.

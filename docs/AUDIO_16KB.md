# Corrección del stack de audio para páginas de 16 KB

## Causa comprobada

La versión 13 / 0.3.2 (`d4f194c`) empaquetaba binarios precompilados de PulseAudio
13, libltdl y libsndfile. Entre ese commit y HEAD no había cambios en el audio ni
en sus binarios. Cambiar `ndkVersion` en Gradle no recompilaría esos prebuilts.

La inspección de program headers reproduce exactamente los cinco nombres del
aviso de Play. Aunque sus `PT_LOAD` ya se habían realineado a `0x4000`, sus
`GNU_RELRO` terminaban dentro de una página de 16 KB compartida con datos RW:

| Biblioteca anterior | Final RELRO | Final del LOAD RW que lo contiene |
|---|---:|---:|
| libltdl.so | 0x9000 | 0x9060 |
| libpulseaudio.so | 0x11000 | 0x11068 |
| libpulsecommon-13.0.so | 0x66000 | 0x66288 |
| libpulsecore-13.0.so | 0x86000 | 0x86390 |
| libsndfile.so | 0x63000 | 0x65740 |

Al proteger la página completa de RELRO, el linker puede convertir esos datos RW
en memoria de solo lectura y provocar SIGSEGV. `libpulse.so`, del mismo clang
9.0.9, terminaba RELRO en `0x48000`, por eso ese defecto concreto no le afectaba.
La explicación anterior de PUBLICACION_PLAY.md («solo toolchain, librerías
válidas») era incompleta y se ha corregido.

Los tres módulos de `assets/pulseaudio/modules` también tenían `PT_LOAD` de 4 KB.
El script anterior solo revisaba jniLibs; ahora revisa ambos lugares y RELRO.

## Cambios

- Se reconstruye el stack completo con NDK r28c, API 26 y ambos flags de 16 KB:
  seis binarios principales y tres módulos. Se conservan versiones, ABI, nombres
  de carga, protocolo de Wine y módulo AAudio original.
- `pa_page_size()` consulta `sysconf` en Android en lugar de priorizar macros
  `PAGE_SIZE`/`PAGESIZE`. Se exige que configure encuentre `sysconf`.
- `PulseAudioManager` refresca atómicamente los módulos extraídos al arrancar;
  la existencia de una carpeta no demuestra que correspondan al nuevo APK.
- Se incorpora una compilación reproducible con fuentes fijadas, hashes y
  herramientas portables para Windows en `scripts/audio-build/`.
- Se añaden casos de regresión al verificador y una prueba de dispositivo que
  comprueba actualización de módulos, tamaño de página real y sink AAudio.

No se cambia Wine, Box64, PRoot ni el rootfs. No se eliminan secciones RELRO,
firmas del compilador ni protecciones para ocultar el aviso.

## Verificación

Resultado local del 2026-11-08:

- Build de APK debug, APK androidTest, AAB release y lint release:
  `BUILD SUCCESSFUL in 4m 6s`; lint sin errores.
- Los 23 ELF del AAB (jniLibs y módulos de assets) cumplen las comprobaciones
  de PT_LOAD y GNU_RELRO. Los nueve binarios de audio empaquetados coinciden por
  SHA-256 con la salida de la reconstrucción. El probe solo está en androidTest.
- `zipalign -c -P 16 -v 4` sobre el APK debug: `Verification successful`.
- Los cinco casos de regresión de `scripts/test-check-elf-pages.ps1` pasan,
  incluida la excepción válida de RELRO que ocupa el resto de su LOAD.
- `PulseAudioCompatibilityTest`: `OK (1 test)` en el teléfono conectado.
  Reemplazó el módulo obsoleto, comparó los tres módulos con los assets, arrancó
  el daemon y consultó el servidor mediante libpulse. Resultado del probe:

  ```text
  page_size=4096 libpulse=13.0.0
  sink=AAudioSink rate=44100 channels=2
  ```

Logs locales: `build/audio16/gradle.log`, `bundle-elf.txt`, `device-test.log`.
Hashes de los binarios reconstruidos: `scripts/audio-build/SHA256SUMS`.

El teléfono disponible (Samsung SM-A505F, Android 14/API 34) informa
`getconf PAGE_SIZE = 4096`. La prueba ARM64 de 16 KB sigue requiriendo un
dispositivo que informe `16384`; las comprobaciones estáticas y una prueba en
4 KB no equivalen a esa validación completa.

También queda pendiente el análisis del nuevo artefacto en Play. La siguiente
entrega sube a 15 / 0.3.4. El aviso asociado a la entrega anterior no cambia
por editar el repo.

Instrucciones de reconstrucción y prueba: [scripts/audio-build/README.md](../scripts/audio-build/README.md).

Referencia oficial: [Android: compatibilidad con páginas de 16 KB y RELRO](https://developer.android.com/guide/practices/page-sizes#check-relro).

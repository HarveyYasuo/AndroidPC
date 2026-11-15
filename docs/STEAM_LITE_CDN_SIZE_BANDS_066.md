# Steam Lite 0.6.6 — selector explícito de tamaño CDN

## Contexto verificado en Galaxy A50
Steam Lite 0.6.5 verificó un archivo existente de 17 bytes y descargó
`avakinlife_Data/app.info` de 35 bytes desde Steam CDN (AppID 3165680,
depot 3165681). La fase siguiente evalúa archivos mayores sin pasar a un
gestor de descargas completas de depots.

## Bandas de tamaño
| Identificador JNI | Selector Kotlin | Rango efectivo |
|---|---|---|
| 0 | Cualquier tamaño | 1 byte a 8 MiB, incluidos |
| 1 | 64–256 KiB | 65 536 a 262 143 bytes |
| 2 | 256 KiB–1 MiB | 262 144 a 1 048 575 bytes |
| 3 | 1–8 MiB | 1 048 576 a 8 388 608 bytes, incluidos |

El selector se transmite como `jint` por JNI; valores fuera de 0..3 se
rechazan antes de iniciar el worker. El estado Rust publica `sizeBand`
para que la UI no confunda resultados de un rango anterior con el actual.

El motor consulta PICS, depot key y manifiesto con autorización, como en
0.6.5. Solo considera archivos con SHA-1, ruta relativa segura, chunks
contiguos, máximo 64 fragmentos y hasta 2 MiB por fragmento sin comprimir
o comprimido. Dentro de la banda elegida, ordena por tamaño y nombre.

Cada pulsación **autoriza exactamente un archivo nuevo como máximo**.
Los archivos existentes dentro de la banda se comprueban leyendo a lo sumo
64 KiB cada vez y comparando SHA-1 y tamaño; nunca se sustituyen.
Un archivo corrupto detiene el intento. `NO_ELIGIBLE_FILE_IN_RANGE` significa
que no hay candidatos seguros de ese tamaño, sin probar otros tamaños.
`all_verified` significa que los candidatos de ESA banda se comprobaron
y ya existen localmente; no significa que esté instalado el depot.

## Invariantes
- Un worker, un fragmento simultáneo y un archivo nuevo por pulsación.
- Máximo 8 MiB por archivo y 2 MiB por fragmento; no cambiar el reserva de
  preflight de 256 MiB, el streaming ni el staging sin overwrite.
- Steam Guard, Android Keystore, autorización por generación, PICS, CDN HTTPS
  y restricciones de seguridad no cambian.
- No arranca Steam Windows, Wine, Box64 ni instala el juego completo.
- No se elimina ningún archivo del almacenamiento privado.

## QA
Pruebas Rust: límites inclusivos/exclusivos de las tres bandas, valores JNI
inválidos, ausencia de fallback silencioso a archivos pequeños, salto tras
verificar SHA-1 de archivos existentes y tests preexistentes.
CI comprueba formato y tests host, la biblioteca ARM64/API 26 y JNI. Kotlin
se compila si el entorno CI dispone de Android SDK 37; si no, compilar local.

**Artefacto:** `steam-lite-arm64-v0.6.6` (solo libsteam_lite.so, no APK).

```powershell
git fetch origin
git switch feature/steam-lite-cdn-size-bands-066
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.6.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Compilar desde la rama correcta con Android SDK 37 y la misma firma de
depuración ya instalada. No desinstalar para mantener Android Keystore.

## Validación en teléfono
1. Verificar `steam-lite-core/0.6.6` y selector de cuatro rangos.
2. Empezar por 64–256 KiB y pulsar una sola vez para el depot 3165681.
3. Si `NO_ELIGIBLE_FILE_IN_RANGE`, seleccionar 256 KiB–1 MiB, o 1–8 MiB.
4. Si hay un archivo, confirmar su tamaño, SHA-1 verificado por el motor y
   `completed`; medir PSS usando `adb shell dumpsys meminfo <package>`
   antes/durante/después en condiciones comparables.
5. Volver a pulsar solo con autorización explícita para avanzar otro archivo.
6. Nunca afirmar que un rango contiene archivos hasta examinar su manifiesto.

**Pendiente:** pruebas reales de tamaños mayores en Galaxy A50. No se
implementan aún descarga completa de depots ni reanudación por fragmento.

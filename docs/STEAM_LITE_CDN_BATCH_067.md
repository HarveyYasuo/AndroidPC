# Steam Lite 0.6.7 — lotes CDN acotados

## Punto de partida validado
Galaxy A50 con Avakin Life, AppID 3165680, depot 3165681:
0.6.6 descargó y verificó un archivo de 72.488 B (`level4`),
uno de 298.856 B (`steam_api64.dll`) y otro de 1.609.128 B
(`UnityCrashHandler64.exe`), en distintas bandas.

## Comportamiento experimental
- Dos botones por depot: **un archivo** (comportamiento 0.6.6) o
  **lote** (hasta 5 archivos y 16 MiB totales); el rango de tamaño
  seleccionado se aplica a ambos.
- JNI recibe `maxFiles` (1..5); Rust rechaza valores externos.
- Los candidatos seguros se ordenan por tamaño ascendente y nombre.
  Se reutiliza la misma autorización Steamroom, el manifiesto y HTTPS
  para toda la operación, sin reiniciar la sesión por archivo.
- Antes de planificar cada candidato existente: comprobación de tamaño
  y SHA-1 con un buffer de lectura fijo de 64 KiB. Archivos incorrectos
  bloquean el lote y **no se borran ni sobrescriben**.
- La planificación añade solo nuevos candidatos que caben en
  16 MiB, con máximo cinco. Se conserva el límite de 8 MiB por archivo,
  64 chunks por archivo y 2 MiB por fragmento.
- Las descargas son **secuenciales**, con un solo worker y un solo fragmento
  simultáneo. Cada archivo se publica atómicamente tras comprobar
  SHA-1 final y tamaño exacto.
- Se mantienen los archivos ya publicados cuando falla o se cancela
  un archivo posterior. Se elimina solamente el archivo temporal
  del intento incompleto.
- El snapshot Kotlin/Compose expone `maxFiles`, `plannedFiles`,
  `completedFiles`, `batchTotalBytes`, `batchVerifiedBytes`,
  además del archivo actual, los bytes del archivo y la cantidad de
  archivos existentes revalidados.
- El botón de lote requiere al menos 272 MiB libres al iniciar:
  256 MiB de reserva más los 16 MiB de datos potenciales.
  El timeout global del lote es 600 s (la prueba individual conserva 300 s).
- Todos los envíos CDN siguen siendo manuales; **no** descarga ni instala
  automáticamente el depot de 329 MiB.

## Seguridad y restricciones
No cambiar Steam Guard, Android Keystore, lease de autorización por generación,
validación del manifiesto, HTTPS, política no-overwrite, Wine/Box64 ni el
directorio de instalación de juegos. No implementar DRM bypass.
Los archivos bajo `files/steam-lite-cdn-pilot/` son solo contenido de prueba.

## CI y APK
Verificar `cargo fmt --check`, `cargo test`, Android ARM64 API26, JNI exports,
y Kotlin/Gradle con SDK37 cuando esté disponible.
Artefacto `steam-lite-arm64-v0.6.7` contiene **solo** `libsteam_lite.so`,
no el APK completo.

```powershell
git fetch origin
git switch feature/steam-lite-cdn-batch-067
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.7.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

No desinstalar AndroidPC: utilizar la misma firma Debug para conservar la
sesión cifrada.

## Pruebas en Galaxy A50
1. Confirmar `steam-lite-core/0.6.7` y ambos botones con selector.
2. En Avakin Life, elegir 64–256 KiB, pulsar **Descargar lote de prueba** una sola vez.
3. Comprobar 1–5 archivos completados; `batchTotalBytes <= 16777216`,
   `completedFiles <= plannedFiles <= 5`.
4. Repetir, si conviene, en 256 KiB–1 MiB, con control explícito del usuario.
5. Cancelar un lote durante un archivo mayor y comprobar que archivos
   anteriores siguen en disco; solo desaparece el temporal incompleto.
6. Verificar con ADB los archivos guardados y medir PSS antes, durante y
   después: `adb shell dumpsys meminfo com.harvey.androidpc.debug`.
7. Si hay error, compartir código y solo los logs mínimos de SteamLiteCDN.
   No publicar QR, refresh tokens ni registros de autenticación.

**Pendientes:** pruebas reales en A50, pausa/reanudación de fragmentos y
descarga integral de depots, así como su posterior entrega a Wine/Box64.

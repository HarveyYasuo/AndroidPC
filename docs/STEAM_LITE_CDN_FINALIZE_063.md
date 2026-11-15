# Steam Lite 0.6.3 — diagnóstico del cierre de archivos CDN

## Alcance
Rama experimental derivada de `feature/steam-lite-pics-cm-resilience` (0.6.2).
No modifica el login QR, el almacén Android Keystore, la consulta PICS, los permisos por generación, el protocolo CDN ni los límites de un archivo (8 MiB), un fragmento simultáneo (2 MiB) y almacenamiento privado.

## Incidencia
Galaxy A50 / Avakin Life AppID 3165680 / DepotID 3165681:
`FILE_SHA1_OR_SIZE_MISMATCH` y `0 / 0 KiB verificados`.

El código 0.6.2 convertía indiscriminadamente todos los fallos de `VerifiedStagedFile::finish()` en el mismo error, incluso errores de I/O durante `flush`, `sync_all` o `hard_link`. Además, la UI truncaba a cero todo contador menor que 1024 bytes. La causa real del incidente aún no ha sido confirmada.

## Cambios
- `FILE_SIZE_MISMATCH`: se escribieron menos bytes de los que define el manifiesto.
- `FILE_SHA1_MISMATCH`: digest SHA-1 final distinto del manifiesto.
- `FILE_FINALIZE_SYNC_IO`: falló el flush o la sincronización del archivo temporal.
- `FILE_FINALIZE_PUBLISH_IO`: falló la publicación mediante enlace duro que no sobreescribe archivos existentes.
- `FILE_FINALIZE_IO`: otro error de finalización no clasificado.
- Logcat, etiqueta `SteamLiteCDN`, conserva solo `phase`, `class`, `written_bytes` y `expected_bytes`. Jamás incluye credenciales, hash, token de CDN, URL ni nombre/ruta.
- Compose presenta bytes exactos, incluso para archivos de menos de 1 KiB.
- Pruebas Rust para clasificación de errores y publicación sin sobrescritura, además de las pruebas existentes.

## CI e instalación (no desinstalar la app)
Consultar `.github/workflows/steam-lite-rust.yml` para validar `cargo fmt`, pruebas host y biblioteca AArch64. El artefacto de esta rama es `steam-lite-arm64-v0.6.3`.

```powershell
git fetch origin
git switch feature/steam-lite-cdn-finalize-diagnostics
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.3.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Usar la misma firma de depuración instalada y Android SDK 37. No desinstalar ni borrar datos, pues esto perdería la sesión guardada. Una firma distinta hará que `adb install -r` falle sin sobreescribir la instalación.

## Prueba en Galaxy A50
1. Verificar que el motor se identifica como `steam-lite-core/0.6.3`.
2. Recuperar sesión cifrada, seleccionar Avakin Life, ejecutar preflight y descubrir depot 3165681 con PICS.
3. Pulsar el botón de descarga de **un solo archivo**.
4. Capturar el código específico de error y el contador de **bytes** en la UI.
5. Para diagnosticar cierre de archivo: `adb logcat -d -s SteamLiteCDN:I`. Compartir solo los marcadores con fase/clase/contadores, nunca logs de sesión completos.
6. `completed` solo significa que se verificó y publicó un archivo pequeño; no instala el juego completo.

## Pendiente
La prueba real en Galaxy A50 está pendiente. La causa específica de la incidencia original sigue sin confirmarse hasta reproducirla con 0.6.3.

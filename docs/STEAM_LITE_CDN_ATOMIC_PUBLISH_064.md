# Steam Lite 0.6.4 — publicación atómica en Android y diagnóstico errno

## Evidencia en Galaxy A50
En Avakin Life (AppID 3165680 / depot 3165681), el piloto 0.6.3 llegó a
`FILE_FINALIZE_PUBLISH_IO`. Como `finish()` valida tamaño y SHA-1 y sincroniza
antes de intentar publicar, el fallo observado está en el paso
`fs::hard_link(staging, destino)`. El valor errno del teléfono NO se capturó
en la 0.6.3: no afirmar que sea falta de permisos, sistema de archivos o colisión.

La captura del dispositivo todavía decía `0 / 0 KiB`. La interfaz Kotlin
de la rama 0.6.3 ya muestra bytes exactos, así que verificar que el APK final
se haya compilado desde esta rama y no desde una anterior, y que el motor
JNI indique `steam-lite-core/0.6.4`.

## Corrección mínima
- Tras verificar por fragmentos y comprobar tamaño y SHA-1 de archivo,
  `renameat2(RENAME_NOREPLACE)` publica el archivo temporal en el mismo
  directorio, de forma atómica y **sin sobrescritura** en Linux/Android.
- Si el syscall devuelve ENOSYS, EINVAL, EOPNOTSUPP o EPERM, intentar
  `hard_link` como método alternativo, que tampoco sobrescribe.
- Prohibido utilizar `std::fs::rename` ordinario porque puede sobreescribir.
- En caso de error no se publica archivo parcial; el guard elimina el temporal.
- `FILE_FINALIZE_PUBLISH_EXISTS` indica colisión con un destino ya existente,
  `FILE_FINALIZE_PUBLISH_IO` identifica otro fallo de publicación.
- El logcat `SteamLiteCDN` incluye solo `phase`, `class`, contadores y
  `errno` numérico, sin rutas, SHA-1, tokens, nombres de usuario ni claves.
- Pruebas añadidas: publicación correcta sin temporal remanente,
  no sobrescritura si se crea un destino concurrente, y clasificación errno.

No cambia Steam Guard, PICS, límites de 8 MiB, un chunk a la vez,
Android Keystore, conexión independiente, Wine, Box64 ni instalaciones.

## Validación
Esperar que CI pase cargo fmt, tests host, compilación aarch64 Android
y verificación de JNI en
`.github/workflows/steam-lite-rust.yml`.
El artefacto de esta rama será `steam-lite-arm64-v0.6.4`.

```powershell
git fetch origin
git switch feature/steam-lite-cdn-atomic-publish-064
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.4.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Compilar Kotlin/Compose en la misma rama con Android SDK 37.
No desinstalar: actualizar con la misma firma Debug conserva Keystore.
Un ZIP de Actions contiene la biblioteca nativa, no un APK completo.

## Prueba en Galaxy A50
1. Confirmar `steam-lite-core/0.6.4` en la pantalla de diagnóstico.
2. Confirmar que el progreso dice `bytes verificados`, no `KiB`.
3. Repetir Avakin Life / depot 3165681, prueba manual de un archivo.
4. Si falla de nuevo, capturar exclusivamente
   `adb logcat -d -s SteamLiteCDN:I` y el código de UI.
   La línea de error ahora incluye `errno`, que permite distinguir
   EACCES/EPERM/EOPNOTSUPP/ENOSYS/EEXIST u otros problemas reales.

**Pendiente:** prueba real en el Galaxy A50. Ni la compatibilidad de
`renameat2` con ese filesystem ni el origen del errno anterior están
confirmados hasta ejecutar el piloto.

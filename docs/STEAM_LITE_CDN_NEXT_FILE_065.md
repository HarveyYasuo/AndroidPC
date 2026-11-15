# Steam Lite 0.6.5 — siguiente archivo de prueba, sin sobrescribir

## Evidencia de origen
En Galaxy A50, 0.6.4 logró publicar un archivo verificado de 17 bytes del depot
3165681 / manifiesto 3528630034232668584. El segundo intento con el mismo
archivo devolvió STAGING_CREATE porque VerifiedStagedFile::new rechazaba el
destino existente, como exige la política de no sobrescritura.

## Comportamiento 0.6.5
1. Cada pulsación inicia como máximo una transferencia CDN de un solo archivo.
2. Steam vuelve a exigir sesión independiente, permiso de depot y manifiesto
   público ligado a la generación autenticada.
3. Del manifiesto se ordenan solo archivos seguros por tamaño ascendente y
   nombre, hasta 8 MiB y 64 fragmentos consecutivos de hasta 2 MiB.
4. Antes de seleccionar un archivo nuevo se inspecciona cada candidato ya
   publicado en almacenamiento privado. Se comprueba longitud exacta y SHA-1
   mediante lecturas de 64 KiB (sin cargarlo entero en memoria); no se siguen
   symlinks y se valida el directorio canónico.
5. Los archivos existentes válidos se conservan y se omiten. Si un archivo
   existente no coincide, **se detiene** con EXISTING_FILE_SIZE_MISMATCH o
   EXISTING_FILE_SHA1_MISMATCH; nunca se sobrescribe ni borra.
6. Se selecciona el primer candidato todavía ausente. Si ninguno queda, el
   estado es all_verified (solo candidatos elegibles hasta 8 MiB).
7. Al terminar una descarga, el siguiente archivo requiere otra pulsación
   explícita. No hay cola desatendida ni instalación completa.
8. Compose muestra cantidad de archivos existentes revalidados y botón para
   el siguiente archivo de prueba. Se conserva la publicación sin overwrite
   mediante renameat2(RENAME_NOREPLACE) y fallback seguro hardlink.

## Mantener límites
- 8 MiB por archivo, 2 MiB por fragmento, un worker y un fragmento a la vez.
- 64 KiB por buffer de revalidación y 256 MiB de reserva del preflight.
- No alterar QR/Steam Guard, vault Android Keystore, PICS, Win64/Wine/Box64,
  ni carpetas de juego.
- No verificar/descargar archivos fuera del manifiesto público autorizado.
- No borrar archivos existentes, ni siquiera si tienen hash erróneo.

## Validación
CI: cargo fmt, cargo test host, biblioteca Android ARM64, JNI y compilación
Debug Kotlin donde Android SDK 37 esté disponible.
Artefacto: `steam-lite-arm64-v0.6.5`.

```powershell
git fetch origin
git switch feature/steam-lite-cdn-next-file-065
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.5.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Debe compilarse tanto Kotlin/Compose como la biblioteca Rust de esta rama
con la misma firma Debug; no desinstalar la app para conservar Keystore.

## Prueba de dispositivo
1. Confirmar motor steam-lite-core/0.6.5 y botón "siguiente archivo".
2. Avakin Life 3165680 -> PICS depot 3165681 -> botón CDN.
3. Debe comprobar el archivo de 17 bytes sin sobrescribirlo y seleccionar
   un nuevo archivo elegible (si existe) mayor o igual al anterior.
4. Confirmar ruta/tamaño del nuevo archivo con adb run-as, su estado completed
   y el número de archivos revalidados.
5. Pulsar otra vez solo si se quiere iniciar otra transferencia. Si no quedan
   candidatos <=8 MiB: all_verified.
6. Si un archivo local está corrupto, el proceso se detiene y preserva
   el original para diagnóstico; nunca se sustituye automáticamente.

**Pendiente:** pruebas de descarga real >17 bytes en Galaxy A50, carga de
memoria PSS y compatibilidad Wine/Box64. 0.6.5 no es todavía un gestor completo
de depots ni implementa pausa/reanudación.

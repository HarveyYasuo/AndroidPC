# Steam Lite 0.6.8 — gestor experimental de un depot completo

## Flujo de dos acciones explícitas
1. Autenticarse con Steam Guard y consultar un depot público autorizado con PICS.
2. **Preparar plan del depot (sin descargar)**: conexión Steamroom independiente, autorización por cuenta, manifiesto HTTPS, lista íntegra, validación de chunks/rutas y revalidación local de tamaño + SHA-1.
3. Compose muestra número de archivos y bytes totales, verificados y pendientes. El tamaño de instalación que figura en PICS no reemplaza el valor exacto del manifiesto.
4. **Autorizar descarga del depot** está permitido solo si el plan acabó correctamente y corresponde al mismo AppID, DepotID y ManifestID. Rust vuelve a consultar manifiesto y permisos y verifica los archivos de nuevo.
5. Descargar un solo archivo y un solo chunk simultáneamente. Verificar SHA-1 de cada fragmento y SHA-1/tamaño del archivo completo antes de publicar atómicamente sin sobrescritura.
6. **Pausar** conserva los archivos terminados; vuelve a **preparar plan** para continuar verificando los archivos desde el almacenamiento privado. No reanuda a mitad de un archivo: el incompleto se reinicia.
7. Tras una terminación de proceso, se recupera el archivo pendiente eliminando únicamente su temporal huérfano `.steam-lite.part`, bajo rutas validadas. Nunca se elimina un archivo final verificado.

## Alcance, límites y seguridad
- Se conservan los pilotos individuales y lotes de la 0.6.7.
- Máximo 2 MiB por fragmento comprimido o descomprimido; un worker, un archivo y un chunk a la vez.
- Límites experimentales: 4 GiB por archivo, 8 GiB por depot, 8192 chunks por archivo, 100000 entradas de manifiesto. El manifiesto comprimido ocupa como máximo 16 MiB; descomprimido, 64 MiB.
- La transferencia exige espacio libre ≥ bytes pendientes + reserva de 256 MiB.
- Descarga de depot: timeout global de 7200 s. La planificación no baja contenido de archivos, pero sí obtiene el manifiesto.
- Se rechazan rutas absolutas o traversal, SHA-1 incorrectos, duplicados insensibles a mayúsculas, colisiones de rutas, symlinks y entradas no soportadas; no se confunde una descarga parcial con éxito total.
- Los directorios del manifiesto (flag 64) no son archivos y no se suman al conteo. Los directorios vacíos no se recrean como instalación.
- Se mantiene el directorio `files/steam-lite-cdn-pilot/<AppID>/<DepotID>/<ManifestID>` para reutilizar contenidos verificados de las pruebas anteriores.
- El gestor solo almacena contenido del depot **autorizado por Steam** en la zona privada de AndroidPC. Nunca omite DRM, evita Steam Guard ni guarda claves de depots en Kotlin.
- `depot_files_complete` indica que se publicaron y comprobaron todos los archivos regulares compatibles del manifiesto. **No** significa que todo el juego esté instalado ni que Wine/Box64 pueda ejecutarlo. Falta orquestación multi-depot y fusión/instalación.

## Persistencia real y limitaciones
Los checkpoints consisten en archivos íntegros publicados y verificados: al reiniciar se reconsulta el manifiesto y se revalida SHA-1. No existen aún checkpoints duraderos de fragmentos individuales, cola persistente de operaciones, reanudación automática sin nueva autorización, ni instalación de juego. El plan en memoria se pierde al cerrar el proceso, por lo que debe regenerarse.

## Compilación
Una vez aprobadas ambas tareas de GitHub Actions, descarga el artefacto `steam-lite-arm64-v0.6.8`; contiene solo `libsteam_lite.so`. Kotlin y Rust tienen que proceder de esta rama. Necesitarás SDK37 y la firma Debug anterior.

```powershell
git fetch origin
git switch feature/steam-lite-depot-manager-068
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.8.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

No desinstales AndroidPC: se perdería la sesión Keystore anterior.

## Prueba mínima en Galaxy A50
- Avakin Life AppID 3165680, depot 3165681: pulsa solo «Preparar plan del depot».
- Revisa conteo de archivos y bytes exactos pendientes; si aparecen errores de archivos no compatibles, **no** autorices descarga.
- Comprueba espacio libre: al menos bytes pendientes + 256 MiB.
- Solo después, y si quieres realmente descargar el depot, pulsa el botón de autorización explícita.
- Durante transferencia puedes pausar; los archivos ya terminados quedan intactos. Un nuevo plan verifica lo conservado.
- Compartir resultados de plan, progreso y estado. No compartir códigos QR, refresh tokens, claves de depot ni URLs de autenticación.

## Validación pendiente
Rust host, biblioteca Android ARM64 y Kotlin/Compose en CI; luego evaluación en Galaxy A50. Que CI apruebe no demuestra compatibilidad del depot real, comportamiento tras matar la app ni ejecución del juego.

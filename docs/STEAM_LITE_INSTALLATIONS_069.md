# Steam Lite 0.6.9 — instalación verificable de depots seleccionados

## Propósito
Crear una **copia de instalación experimental**, distinta de las descargas
Steam CDN originales. Esta versión admite 1–12 depots seleccionados
**manualmente**, cuyos manifiestos públicos y archivos hayan sido verificados
por el gestor 0.6.9. No resuelve automáticamente dependencias entre depots,
idiomas, plataformas o contenido compartido.

El código continúa en rama y PR experimentales, sin fusionar a main.

## Flujo en el Galaxy A50

1. Inicia una sesión autorizada con Steam Guard y consulta los depots Windows
   mediante Steam PICS, como en la 0.6.8.
2. Para cada depot que quieras incluir, pulsa **Preparar plan del depot
   (sin descargar)** con la 0.6.9. Si ese manifiesto ya está completo,
   Rust genera un **recibo de integridad** local de rutas, longitudes y SHA-1
   bajo \`files/steam-lite-depot-receipts/<AppID>/<DepotID>/<ManifestID>.json\`.
   No vuelve a descargar chunks de un depot completo. Si aún hay pendientes,
   el recibo todavía no se crea: primero debes completar el depot desde
   su gestor, con autorización explícita.
3. Marca manualmente 1–12 depots visibles en la sección Steam Lite.
   Comprueba arquitectura e idioma: estos candidatos no prueban que estén
   presentes todos los depots requeridos para instalar el juego.
4. Pulsa **Verificar instalación de N depot(s), sin copiar**.
   El instalador exige una autorización PICS vigente para cada depot, que
   los IDs de manifiesto coincidan con la autorización, y vuelve a validar
   **cada archivo** en el almacenamiento privado contra su SHA-1/tamaño.
   Si falta recibo, muestra \`RECEIPT_MISSING\`; si algún archivo cambió,
   \`RECEIPT_FILE_NOT_VERIFIED\`.
5. El plan presenta archivos únicos, bytes que se copiarían y duplicados
   con contenido idéntico. Si dos depots reclaman la misma ruta con tamaños
   o SHA-1 distintos, falla sin copiar nada
   (\`INSTALL_DEPOT_FILE_CONFLICT\`). También se rechazan path traversal,
   archivos usados como directorios y duplicados incompatibles.
6. **Crear copia de instalación** es una segunda autorización explícita.
   Rust verifica de nuevo los recibos, exige espacio libre para todos los
   bytes de destino **más 256 MiB de reserva**, copia secuencialmente con
   búfer de 64 KiB y verifica SHA-1/tamaño de la copia final.
7. El ensamblado se produce en un **directorio de staging separado** y solo
   se publica con \`renameat2(RENAME_NOREPLACE)\` al terminar todos los archivos.
   No sobrescribe instalaciones existentes. Un error o cancelación normal
   descarta el staging y conserva los depots originales.
8. La copia ensamblada queda en
   \`files/steam-lite-installations/<AppID>/public-windows/\`.
   No se lanza el juego, no se integra con Wine/Box64 ni se instala como APK.

## Límites y precauciones
- 1–12 depots elegidos expresamente. No activar automáticamente todos los
  depots por su OS; puede haber variantes mutuamente excluyentes.
- El recibo es un índice local, **no** una licencia de Steam ni una prueba
  suficiente de integridad. Se crea tras validar un manifiesto Steam
  autorizado y se revalidan los bytes **otra vez** al planificar y copiar.
- Cada archivo copiado se publica en staging con SHA-1 y longitud exacta.
- Búfer de copia de 64 KiB; no hay descargas simultáneas de CDN.
- El último paso publica el directorio de destino sin reemplazo. Si el
  sistema no soporta \`renameat2\`, la publicación falla de forma segura.
- Una muerte del proceso durante la copia puede dejar
  \`.public-windows.stage\`. La 0.6.9 bloquea otra copia si ya existe;
  no borra automáticamente un staging posiblemente ajeno. La limpieza
  segura del staging tras cierres abruptos queda pendiente.
- La fase de ensamblado sigue dependiendo de un PICS/Steam Guard válido
  y de los manifiestos exactos. Seleccionar un subconjunto NO implica que
  el juego esté instalado por completo.
- No se modifican ni eliminan archivos del cache de depots.
  No se omite DRM, no se descargan juegos sin licencia y no se ejecutan
  EXE/DLL Windows desde Android.
- La colección de recibos no reemplaza una base de datos de instalación,
  un verificador de compatibilidad con Wine/Box64, un gestor de actualizaciones
  ni un lanzador de Steam.

## Verificación / pruebas
- \`cargo fmt --check\`, \`cargo test\` del núcleo Rust y tests de:
  recibos persistentes, revalidación tras manipulación, rechazo de rutas,
  conflictos entre depots, deduplicación exacta y publicación sin overwrite.
- Build Android ARM64 API26 y comprobación de JNI.
- Compilación Kotlin/Compose en dispositivo o SDK 37 local cuando CI no pueda
  descargarlo. Una ejecución CI verde cuyo paso Kotlin fue omitido NO valida
  Kotlin.
- En el A50 inicia con **un solo depot**, el 3165681 de Avakin Life,
  cuya integridad 62/62 y 345.800.173 bytes ya fue probada con 0.6.8.
  Primero vuelve a preparar plan (para crear recibo en 0.6.9), luego
  verifica instalación y, solo si hay almacenamiento adicional suficiente,
  autoriza la copia. Compártese estado completo o códigos de error;
  nunca tokens ni sesiones.
- Para pruebas multidepot, necesitarás **otros** depots que Steam PICS exponga,
  autorice y que estén completos. No inferir que Avakin Life requiere más de uno.

## Instalación manual desde un CI exitoso

El artefacto \`steam-lite-arm64-v0.6.9\` incluye \`libsteam_lite.so\`, no el APK.
No desinstales AndroidPC y conserva tu misma firma Debug/Keystore.

\`\`\`powershell
git fetch origin
git switch feature/steam-lite-installations-069
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 \
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.9.zip" \
  -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
\`\`\`

Las barras invertidas del comando anterior deben usarse como continuaciones
PowerShell con backtick si se separa en líneas; alternativamente escribe
el comando del instalador en una sola línea.

# Steam Lite 0.7.3 — puente experimental con biblioteca AndroidPC

## Objetivo

Vincular instalaciones Steam Lite **recientemente verificadas** con la
biblioteca y el lanzador de AndroidPC, **sin duplicar depots ni reemplazar**
sus sistemas existentes de hardware, Wine, Box64, DXVK o perfiles.

Steam Lite mantiene Steam Guard, PICS, descarga y validación del contenido.
AndroidPC conserva `GameScanner`, `GameRepository`, Room,
`LibraryViewModel.launchGame` y `WineManager.launchGame`.

La incorporación no convierte juegos incompatibles en compatibles,
no asegura que estén completos todos los depots y no evita DRM/Steamworks.

## Flujo de usuario

1. Inicia sesión mediante Steam Lite y consulta PICS para un juego propio.
2. Descarga los depots autorizados y comprueba sus comprobantes, o conserva
   una instalación ya ensamblada.
3. Pulsa **Verificar instalación de N depots, sin copiar**. Debe terminar
   con `existing_verified` o `assembled`; `planned` no basta.
4. Si Rust identificó archivos `.exe`, aparece
   **Añadir juego verificado a la biblioteca AndroidPC**.
   Es una acción explícita: no transfiere archivos.
5. `GameScanner` analiza exclusivamente los ejecutables del snapshot
   verificado dentro de
   `files/steam-lite-installations/<AppID>/public-windows`, con comprobación
   de rutas canónicas, directorios y enlaces. Reutiliza las heurísticas
   actuales para determinar el EXE principal, icono y arquitectura.
6. `GameRepository` registra una única entidad Room por AppID con ID
   `steam-lite-<AppID>`. El URI apunta directamente a los archivos privados
   existentes. Si el mismo URI ya corresponde a otra entrada, se rechaza la
   operación para preservar perfiles y controles.
7. En **Biblioteca**, utiliza los controles, perfiles, versiones de motores,
   renderer y el lanzador Wine/Box64 **ya existentes**.
8. Tras reiniciar o perder la validación en memoria, la biblioteca conserva
   el registro, pero su botón de lanzamiento exige revalidar desde Steam Lite
   durante esa sesión. El registro persistido nunca autoriza por sí solo.
9. El saneador de DLL de WineManager no renombra archivos bajo el almacén
   Steam Lite: su integridad SHA-1 se mantiene para revalidaciones posteriores.

## Protección y limitaciones

- El archivo a registrar debe existir como archivo regular y pertenecer
  exactamente al árbol privado `public-windows` del AppID. No se siguen
  symlinks en la ruta del ejecutable.
- La lista usada por el scanner proviene del estado del núcleo nativo
  `existing_verified` / `assembled` con todos los depots revalidados;
  no se promueve el catálogo histórico `recorded_unverified`.
- Si se detecta una ruta ya registrada con otro ID no se sobrescribe Room.
- El usuario puede elegir el ejecutable principal y configurar perfiles
  posteriormente como en cualquier otro juego, sin gestionar dos runtimes.
- Solo se inspeccionan los ejecutables listados en el snapshot, como máximo
  16 en la versión 0.7.0. Una instalación sin EXE reconocido no se registra.
- Los juegos Windows pueden crear o modificar archivos durante la ejecución,
  y esa actividad podría exigir revalidación o reparación posterior de
  contenido. **La prueba de no modificación se limita al saneador del
  launcher, no a los propios procesos Windows.**
- La ejecución real en un dispositivo compatible queda sujeta al entorno
  Wine/Box64 ya instalado, librerías, Steamworks, DRM, GPU y los requisitos
  individuales del juego. No se afirma que Avakin Life u otro juego se ejecute.
- No se mueve la instalación al directorio `filesDir/games` y no se
  modifican tablas de Room, esquemas de base de datos o datos anteriores.
- La app sigue utilizando exclusivamente `arm64-v8a` mientras la distribución
  del runtime tenga ese alcance. No se agregan supuestos sobre SoC específicos.

## Pruebas automatizadas y manuales

- `cargo fmt --check`, `cargo test` y build ARM64 en CI.
- Android SDK 37: `:app:assembleDebug` y `:app:testDebugUnitTest` cuando
  el SDK esté disponible. El job debe indicar explícitamente si se omitieron.
- `SteamLiteLibraryPolicyTest`: verifica snapshot vigente, AppID incorrecto,
  rutas fuera del directorio, traversal, archivos fuera de la biblioteca,
  y enlaces simbólicos de archivo/directorio.
- En Android:
  1. Revalidar sin copiar una instalación autorizada.
  2. Pulsar «Añadir ... a biblioteca» y constatar una única entrada.
  3. Repetir el registro sin crear una segunda entrada ni perder perfiles.
  4. Salir/reiniciar y comprobar que el registro sigue visible pero el
     lanzamiento está bloqueado hasta revalidación.
  5. Revalidar y lanzar por el flujo normal; registrar los errores de
     Wine/Box64 cuando el entorno o juego no sea compatible.
  6. Confirmar que los archivos de los depots no se renombraron.
  7. Comprobar que los juegos previamente importados en AndroidPC conservan
     sus perfiles, favoritos, controles y funcionamiento.

## Estrategia de integración

La 0.7.3 sigue siendo un **prototipo en PR independiente**. No fusionar a
`main` antes de completar el ciclo de compilación Kotlin y las regresiones
de biblioteca y runtime en un conjunto razonable de configuraciones Android.
La 0.8.0 podrá preparar una integración controlada con producción.

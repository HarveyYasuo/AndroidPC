# AndroidPC / Steam Lite 0.7.7 — intercambio de accesos

## Petición de interfaz
- La pestaña **Juegos** conserva **Importar**. El botón que se llamaba
  **Gestionar** pasa a ser **Steam Lite**, con un símbolo genérico
  `CloudDownload` para no usar el logotipo de Valve sin autorización.
- El espacio de la barra superior que ocupaba el acceso Steam Lite ahora
  muestra `FolderOpen`, con descripción de accesibilidad
  «Gestionar archivos y almacenamiento». Abre el gestor de archivos
  **existente** mediante `filesOpen`.
- Se retira la opción redundante «Archivos y almacenamiento» del menú de
  tres puntos. El gestor sigue disponible en Ajustes y la barra superior.
- Steam Lite sigue abriendo la **misma** `SteamScreen` mediante `steamOpen`.
  El botón vuelve a estar claramente visible junto a «Importar» en Juegos.
- El cambio afecta exclusivamente a `LauncherApp.kt` y
  `TelegramShell.kt` (más versión y workflow). No modifica el flujo
  Steam Guard, PICS, CDN, Room, Wine/Box64 ni los archivos descargados.

## Riesgo de marca y distribución
La revisión 0.7.6 permanece vigente: `docs/STEAM_LITE_LEGAL_REVIEW_076.md`.
El acceso de Steam Lite emplea iconografía neutral, no el símbolo
registrado de Valve. El aviso independiente y los enlaces oficiales
se mantienen.

## Validaciones necesarias
- [ ] Compilar `assembleDebug` y `testDebugUnitTest` con Android SDK 37.
- [ ] Pantalla Juegos muestra **Importar | Steam Lite**.
- [ ] Pulsar Steam Lite abre el estado previo de Steam Guard, los depots
      y las instalaciones sin alterar sesiones ni juegos descargados.
- [ ] En la barra superior, pulsar el icono de carpeta abre el gestor
      de archivos y permite regresar sin perder la pantalla actual.
- [ ] Gestor accesible aunque la biblioteca de juegos esté vacía.
- [ ] No hay otro botón «Gestionar» visible en Juegos.
- [ ] La disposición cabe en pantallas compactas y con fuente grande.
- [ ] Rust host/ARM64 valida; no confundir jobs CI que omiten Kotlin por
      ausencia del SDK 37 con compilación APK satisfactoria.

Prototipo en `feature/steam-lite-shortcut-swap-077`, sin tocar `main`.

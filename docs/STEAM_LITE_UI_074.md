> **DOCUMENTO HISTÓRICO (0.7.4).** El icono de marca Steam descrito aquí
> fue retirado en la versión 0.7.6 durante la revisión de los términos de
> Valve. En la rama de cumplimiento se usa iconografía neutral para evitar
> aparentar afiliación. Consultar [la revisión 0.7.6](STEAM_LITE_LEGAL_REVIEW_076.md)
> antes de distribuir cualquier APK/AAB.

# Steam Lite 0.7.4 — interfaz y acceso rápido

## Alcance

Esta revisión cambia **solo navegación e interfaz**, sin modificar la lógica
de autenticación, descargas, recibos, publicación ni ejecución.

- En la barra superior `TgTopBar` aparece el icono de Steam
  **entre el botón de arquitectura/runtime y el menú de tres puntos**.
  La acción abre la pantalla Steam existente sin pasar por el menú.
- Cuatro acciones superiores se dimensionan a 44 dp para conservar espacio
  para el título en pantallas compactas. El texto se trunca cuando es necesario.
- La pantalla Steam presenta una cabecera con logotipo y estado del runtime.
  **Steam Lite es el flujo principal**, sin requerir Wine para consultar
  o descargar juegos a través del motor nativo.
- La pantalla `SteamLiteAuthenticationCard` permanece montada: cambiar la
  visibilidad de las herramientas clásicas **no reinicia el QR, PICS ni el
  seguimiento de descargas**.
- El instalador original de Steam Windows, reparación HTTPS y cliente
  Wine/Box64 se conservan en **«Cliente Steam para Windows y herramientas»**,
  inicialmente cerrado. El diagnóstico de la biblioteca Rust también queda
  en una sección desplegable independiente.
- Encabezados «Fase 1» y «gestor 0.6.8» se sustituyen por «Cuenta de Steam»
  y «Juegos y descargas». Se evita duplicar la vista de 15 juegos ya
  accesibles desde el selector de biblioteca.
- El botón de inicio de Steam ya existe en la barra superior, por lo que se
  elimina la entrada redundante «Steam (experimental)» del menú de tres puntos.

## Recurso de marca

`app/src/main/res/drawable/ic_steam.xml` es un VectorDrawable creado a
partir del glifo de Steam de **Simple Icons** (licencia de arte CC0-1.0).
Steam y su logotipo son marcas comerciales de Valve. Simple Icons no
concede derechos de marca ni indica patrocinio. Revisar las directrices
de Valve antes de cualquier distribución pública.

Origen SVG: https://github.com/simple-icons/simple-icons/blob/develop/icons/steam.svg

## Pruebas necesarias

- [ ] `cargo fmt --check` y `cargo test` (regresión del motor).
- [ ] `cargo ndk -t arm64-v8a -P 26` con artefacto
      `steam-lite-arm64-v0.7.4` y los símbolos JNI existentes.
- [ ] `:app:assembleDebug :app:testDebugUnitTest` **con SDK 37**.
      Si CI omite el paso, no se debe considerar verificada la compilación APK.
- [ ] En teléfono compacto: aparecen búsqueda, chip runtime, Steam y
      tres puntos sin desbordamientos; Steam abre y vuelve correctamente.
- [ ] QR/login guardado, PICS, verificación de depots y registro en biblioteca
      siguen funcionando; el icono no causa reconexiones inesperadas.
- [ ] Se pueden expandir/ocultar cliente Steam Windows, reparación HTTPS
      y diagnóstico Rust sin perder la sesión de Steam Lite.
- [ ] Los juegos ya registrados se conservan y se lanzan desde Biblioteca.
- [ ] Comprobar modo oscuro, orientación, accesibilidad (TalkBack) y
      tamaños de fuente grandes antes de producción.

## Instalación de prueba

Crear APK desde `feature/steam-lite-ui-polish-074` con la biblioteca ARM64 de
**la misma rama** y firma Debug anterior. No desinstalar, no borrar archivos
privados ni fusionar a `main` hasta pasar QA.

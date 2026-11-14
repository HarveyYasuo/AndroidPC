# Steam oficial (Windows) — piloto experimental

## Objetivo y límites

AndroidPC descarga **SteamSetup.exe original de Valve**, ejecuta el asistente dentro
del Wine x64 existente (con WoW64 para el instalador Windows de 32 bits) y permite
relanzar el `Steam.exe` detectado en el prefijo compartido.

- Menú superior > **Steam (experimental)**.
- Descarga solo al pulsar el botón: `https://cdn.fastly.steamstatic.com/client/installer/SteamSetup.exe`.
- No redistribuye binarios ni interfiere con credenciales, Steam Guard, DRM o Steam API.
- Steam debe gestionar por sí mismo login, biblioteca, instalación y actualización.
- **No se ha comprobado en un dispositivo real que Steam abra, autentique, descargue juegos ni los ejecute.**
- No se implementan APIs no oficiales para descargar juegos; tampoco se implementa SteamCMD todavía.
- No se agrega un segundo prefijo: `RuntimeResolver.prefixDir` comparte el prefijo `winlator`.
  Para evitar que un backend distinto lo invalide se fuerza la ruta Wine x64 WoW64.

## Prueba de la primera fase

1. Compilar la rama con `./gradlew :app:assembleDebug` y `./gradlew :app:lintRelease`
   (en Windows: `.\gradlew.bat`).
2. Instalar el APK de depuración en un dispositivo ARM64; ejecutar el asistente de
   instalación del runtime y verificar que Wine funciona.
3. Desde **Steam (experimental)**, descargar el instalador y comprobar que el
   archivo es obtenido del CDN de Valve sin errores.
4. Pulsar **Ejecutar instalador con Wine**. Confirmar si se ve el instalador
   en la pantalla Xvfb, si termina y si crea `Steam.exe` en
   `prefixes/winlator/drive_c/Program Files (x86)/Steam/` o ubicación equivalente.
5. Volver al apartado Steam, pulsar refrescar y luego **Abrir Steam**.
6. Confirmar si carga la IU; probar Steam Guard solo en el cliente original.
   **No enviar contraseñas, tokens ni códigos de Steam Guard en incidencias o logs**.
7. Si muestra biblioteca, descargar un juego pequeño que el usuario posea,
   verificar espacio libre en almacenamiento y probar el botón de jugar.
8. Registrar fallos redactando datos personales: `adb logcat -s WineOut XServer Runtime`
   y logs del runtime sin credenciales. Medir RAM/CPU/temperatura.
9. Comprobar que los juegos que funcionaban antes siguen abriendo y que
   los prefijos, partidas y biblioteca no se borraron. No probar una
   reinstalación de Wine que pueda borrar `drive_c` sin respaldo.

## Criterios de fallback SteamCMD

Solo plantear SteamCMD si falla el cliente completo tras diagnosticar
WoW64, interfaz (steamwebhelper/CEF), acceso de red, drivers y almacenamiento.
SteamCMD oficial tiene limitaciones de descargas/entitlements y
**no sustituye** automáticamente todas las funciones de Steam. No solicitar
contraseñas desde AndroidPC.

## Seguridad y publicación

La descarga valida HTTPS, dominio steamstatic.com, límite de tamaño y prefijo
MZ del ejecutable; **no se verifica firma Authenticode ni checksum publicado por Valve**.
Debe auditarse la cadena de suministro antes de enviar a producción.

Antes de publicar, revisar términos de Valve y política de **Abuso de dispositivos
y de la red** de Google Play respecto a descarga/ejecución de código. El hecho de
que un ejecutable Windows corra bajo Wine no demuestra por sí solo aprobación de Play.
Mantener el piloto fuera de `main` hasta compilar, probar y resolver ese análisis.

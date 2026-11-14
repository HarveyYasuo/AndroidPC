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

## Reparación HTTPS (después de probar el bootstrap de Steam)

En el Galaxy A50, `bootstrap_log.txt` mostró dos intentos de
`https://cdn.steamstatic.com/client/steam_client_win32` fallidos con
`http error 0`. Android Chrome sí descargó el manifiesto. En ese momento
faltaban `/usr/lib/x86_64-linux-gnu/libgnutls.so.30` y
`/etc/ssl/certs/ca-certificates.crt` en el RootFS; no se ha probado aún
que fueran la única causa.

Desde el menú **Steam (experimental)** pulsa **Reparar HTTPS de Steam**.
La acción realiza solamente:
1. `apt-get update`
2. `apt-get install -y --no-install-recommends ca-certificates libgnutls30t64:amd64`
3. `update-ca-certificates`
4. Comprueba que estén presentes ambas dependencias.

Es una acción a demanda; la instalación usa paquetes de Ubuntu Noble
oficiales. **No ejecuta `setupRootfs()`, no formatea el RootFS y no borra
el prefijo compartido ni `steamapps`.** Un fallo de APT deja el estado
en código de error, no un falso éxito.

El log está en `files/logs/steam-https.log` y puede consultarse en CMD:

```cmd
adb shell run-as com.harvey.androidpc.debug tail -n 60 files/logs/steam-https.log
```

Si el botón termina con código 0, cerrar Steam y volver a abrirlo.
Si persiste `http error 0`, estudiar la capa TLS de Wine (schannel),
DNS dentro de PRoot y componentes WinHTTP, sin seguir reinstalando paquetes
a ciegas.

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

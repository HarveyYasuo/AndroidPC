# Steam Lite — Fase 2B.1: consulta real de depots Steam

**Rama:** feature/steam-lite-depot-discovery (basada en feature/steam-lite-downloads)
**Motor:** steam-lite-core 0.4.0
**Dispositivo de referencia:** Galaxy A50, Fresh One UI 6.1.1 (custom ROM Android 14), variante Debug.

## Qué se implementó

Desde la sesión QR/Steam Guard que ya funciona, el usuario puede seleccionar un juego de su biblioteca, ejecutar la precomprobación de espacio y pulsar **Consultar depots Windows (Steam PICS)**.

Rust utiliza el refresh token de la sesión autorizada que se mantuvo únicamente en memoria privada. Con ese token solicita una conexión **secundaria y temporal** de Steam CM mediante el código Steamroom versión de desarrollo 0.4.0 fijado al commit 21ba4f8b2117bd72f85b0f3ecde8825a8ca8f128 (2026-11-11). La versión 0.4.0 aún **no estaba publicada en crates.io** al preparar esta fase: la última disponible allí era 0.3.0, que no contiene las mismas APIs de app_details. Este pin evita resolver arbitrariamente cambios de upstream. Esta conexión se cierra tras consultar los datos PICS de la app seleccionada; no requiere volver a escanear un QR ni leer contraseñas. Los datos que se envían a Kotlin/JNI son exclusivamente metadatos (AppID, DepotID, rama pública, manifest ID como texto decimal, tamaños conocidos y compatibilidad de plataforma declarada).

Las bibliotecas steamroom y steamroom-client usan MIT/Apache-2.0; el acceso al protocolo no oficial de Steam debe someterse a revisión de condiciones de Valve antes de distribuir esta función.

El catalogador solo muestra depots candidatos cuyo manifiesto público aparece en PICS y cuyo oslist contiene Windows o no contiene restricciones de OS. **No** asegura que cada depot sea descargable con la cuenta ni que funcione bajo Wine, Box64 o Android. Los depots con macOS-only o Linux-only quedan fuera de la vista.

## Seguridad y rendimiento

- Nunca se envían tokens/contraseñas por JNI ni se serializan en la pantalla.
- No se escriben tokens ni URLs sensibles a disco.
- Los tokens en memoria solo se conservan mientras la sesión QR siga activa; se invalidan lógicamente al salir, cancelar, fallar o desconectar.
- La conexión adicional se crea solo al pulsar el botón, con límites de espera de 45 segundos para login y 45 segundos para consulta PICS.
- Cancelar QR o abandonar la pantalla cancela también la tarea de consulta.
- Resultados limitados a 48 depots en Rust; vista Compose hasta 12.
- No se solicita todavía clave de descifrado, permisos del depot, códigos de manifiesto ni contenido CDN.
- La librería adicional Steamroom podría incrementar uso de memoria y tamaño del APK: aún no medidos.
- No se ejecuta Wine ni Steam Windows para obtener los metadatos.
- La siguiente fase debe gestionar entitlement por depot, manifest request code y tamaño real, después descarga verificada, pausa y reanudación.

## Riesgos conocidos

- Steam podría no aceptar la conexión temporal con refresh token emitido para la sesión original. Eso mostraría TOKEN_LOGIN_FAILED sin divulgar la causa sensible. Es una hipótesis a probar en Galaxy A50.
- La disponibilidad de un manifiesto PICS no implica autorización para su descarga.
- Un juego puede necesitar varios depots compartidos, DLC, idiomas y paquetes de compatibilidad. **No** se puede descargar un juego eligiendo arbitrariamente el primer depot.
- Las condiciones para distribuir el cliente Steam alternativo no están resueltas.

## Compilación y prueba

Actualiza la rama:

~~~powershell
git fetch origin
git switch feature/steam-lite-depot-discovery
git pull --ff-only
~~~

En GitHub Actions debe existir un job **arm64-android-library** aprobado con artefacto **steam-lite-arm64-v0.4.0**.

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.4.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

Mantén la misma firma Debug para conservar el estado anterior. No desinstales AndroidPC. Si el SDK37 no existe en CI, su validación del APK puede quedar omitida; compila localmente con Android SDK 37.

En AndroidPC:
1. Steam (experimental) → Verificar motor Rust nativo; debe decir 0.4.0.
2. Iniciar sesión con QR/Steam Guard; obtener biblioteca.
3. Seleccionar juego en Steam Lite Downloads.
4. Comprobar antes de descargar.
5. Pulsar **Consultar depots Windows (Steam PICS)**.
6. Registrar si aparecen candidatos de depots, o un código fijo como TOKEN_LOGIN_FAILED, PICS_REQUEST_FAILED o PICS_REQUEST_TIMEOUT.

No compartas QR, refresh tokens, cabeceras de autorización ni datos de autenticación en registros. El nombre y AppID del juego, el código de error, el estado de la consulta y el número de depots bastan para depuración.

**No hay botón de descarga real**. Esta fase comprueba que autenticación QR y APIs de metadatos de Steamroom pueden coexistir en el Galaxy A50. La descarga real queda para 2B.2, con clave de depot, manifest, autorización, almacenamiento y cancelación validados.

# Steam Lite PICS — diagnóstico de cierre inesperado (Galaxy A50)

**Motivación:** El usuario reportó que AndroidPC se cerró de golpe al pulsar «Consultar depots Windows (Steam PICS)» para Avakin Life, tras completar el preflight. El dispositivo ejecuta Fresh One UI 6.1.1 / Android 14 (ROM personalizada), con la aplicación Debug.

**Estado:** El cierre es reproducible según el reporte, pero no hay aún `logcat` que identifique su causa. No atribuirlo automáticamente a memoria, SSL, Kotlin o Rust.

## Causa confirmada por logcat

El teléfono generó una traza inequívoca al consultar PICS:

```text
Fatal signal 6 (SIGABRT) in tid steam-lite-pics
Abort message: 'Expect rustls-platform-verifier to be initialized'
```

Esto demuestra un **abort provocado por no inicializar el verificador TLS de plataforma Android**. No hay indicio en esa traza de LMK/OOM. La solución correcta es inicializar el trust manager Android antes de la conexión y añadir las clases auxiliares del verificador, **no** desactivar HTTPS.

## Cambios en 0.5.2 (corrección TLS + contención)

- JNI nativo `nativePICSVerifierInit(applicationContext)` inicializa `rustls-platform-verifier` 0.7.1 usando JNI 0.22.4 exclusivamente en ese método, sin alterar el puente JNI 0.21 existente.
- Gradle incluye el componente Android `org.rustls:rustls-platform-verifier:0.2.0` del repositorio oficial de Maven GitHub de Rustls. Es la versión Android correspondiente al componente Rust 0.7.1 comprobado en GitHub Actions.
- La conexión PICS se bloquea si no puede inicializarse el verificador: `PICS_TLS_INIT_FAILED` en Logcat. Los certificados se siguen validando contra el trust store Android.
- R8 conserva las clases auxiliares Kotlin del verificador.
- Se mantiene el tratamiento de panics Rust y los marcadores de diagnóstico, pero `catch_unwind` por sí solo **no era una solución suficiente** mientras faltara el verificador TLS.

## Cambios en 0.5.2 (solo investigación / contención)

- El `profile.release` de Rust pasa de `panic=abort` a `panic=unwind`. En el hilo de consulta PICS se usa `catch_unwind` para traducir *panics de Rust que se desenrollan* al estado `PICS_WORKER_PANIC` y mantener abierta AndroidPC.
- Marcadores **estáticos y sin credenciales** en Android logcat, etiqueta `SteamLitePICS`: `PICS_JNI_ENTER`, `PICS_START_REQUESTED`, `PICS_WORKER_STARTED`, `PICS_TOKEN_LOGIN_BEGIN`, `PICS_TOKEN_LOGIN_OK`, `PICS_METADATA_BEGIN`, `PICS_METADATA_OK`, `PICS_RESULT_PUBLISHED`, o códigos de error del flujo.
- No se registran valores de AppID, username, URL, QR, refresh token, respuesta de Steam o *panic payload* de librerías.
- No se alteran el vault cifrado, Steam Guard, las credenciales guardadas, Wine ni Steam Windows.
- **Limitación:** `catch_unwind` no intercepta `SIGSEGV`, `SIGILL`, `SIGABRT` desde código nativo, abortos explícitos, corrupción del heap, errores JNI fatales ni terminaciones por `lmkd`/OOM. Los `logcat` continúan siendo imprescindibles.
- El cambio de estrategia de `panic` puede aumentar el tamaño del `.so` y modificar características de ejecución; no asumir que arregla cualquier cierre.

## Recuperar el fallo original antes de instalar 0.5.2

Con teléfono conectado:

~~~powershell
C:\platform-tools\adb.exe logcat -d -b crash -v time
~~~

Si está vacío, en una nueva reproducción (sin borrar datos):

~~~powershell
C:\platform-tools\adb.exe logcat -c
# Pulsa «Consultar depots Windows (Steam PICS)» una sola vez.
C:\platform-tools\adb.exe logcat -d -b crash -v time
C:\platform-tools\adb.exe logcat -d -v time |
  Select-String "FATAL EXCEPTION|Fatal signal|SIGABRT|SIGSEGV|SIGILL|lmkd|lowmemorykiller|libsteam_lite|AndroidRuntime|SteamLitePICS" -Context 2,8
~~~

Compartir solo el tipo de señal/excepción, `Abort message`, traza de pila pertinente, y las últimas marcas `SteamLitePICS`. **Redactar nombres de cuenta, direcciones privadas, URL de login y tokens** antes de compartir.

## Instalar la variante instrumentada

La rama `feature/steam-lite-pics-crash-guard` se basa en `feature/steam-lite-session-persistence`.

~~~powershell
git fetch origin
git switch feature/steam-lite-pics-crash-guard
git pull --ff-only
~~~

Descarga el artefacto `steam-lite-arm64-v0.5.2` **de una ejecución exitosa del último commit de la rama** en GitHub Actions. No uses `libsteam_lite.so` 0.5.0 con esta fuente.

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.5.2.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

No desinstales la app ni borres sus datos: la firma Debug debe coincidir. La comprobación de APK en GitHub puede quedar omitida si no se instala SDK 37; compilar `assembleDebug` localmente.

Tras instalar, verifica el motor 0.5.2, comprueba que la sesión persiste y reproduce como máximo una vez. Para recoger solo marcadores:

~~~powershell
C:\platform-tools\adb.exe logcat -d -s SteamLitePICS:I AndroidRuntime:E libc:F
~~~

## Criterios de cierre

1. Obtener una traza concreta de Android (signal/tombstone, exception o LMK).
2. Si Rust se desenrolló: mostrar `PICS_WORKER_PANIC` sin cerrar AndroidPC.
3. Si error de autenticación o PICS: mostrar un código legible (ej. `TOKEN_LOGIN_FAILED`) sin perder el login Steam guardado.
4. Si OOM o error nativo: corregir la causa concreta; no considerar `catch_unwind` como solución.
5. Conservar el resultado de PICS para posterior integración de depots y CDN, una vez estabilizado.

**No se descargan archivos desde Steam CDN en esta fase.**

# Steam Lite — Fase 2B.2: primer archivo real desde Steam CDN

Rama: feature/steam-lite-cdn-pilot (base feature/steam-lite-pics-crash-guard)
Motor: steam-lite-core 0.6.0
Dispositivo: Galaxy A50, Fresh One UI 6.1.1, Android 14 personalizado; AndroidPC Debug.

## Alcance

Esta etapa hace una TRANSFERENCIA REAL autenticada y verificada desde Steam CDN de exactamente UN ARCHIVO PEQUEÑO de un depot autorizado, no un juego completo. Así se valida la ruta extremo a extremo antes de implementar un instalador de depots.

La descarga requiere pulsar expresamente «Descargar archivo de prueba del depot», tras iniciar sesión Steam Guard, recuperar biblioteca, realizar preflight de almacenamiento y descubrir depots PICS. No se descarga automáticamente.

El archivo se guarda en almacenamiento interno privado:
<filesDir>/steam-lite-cdn-pilot/<appId>/<depotId>/<manifestId>/<relativePath>
No se instala en Wine, Steam Windows ni directorios de juegos existentes.

## Flujo real

1. Confirmar app en biblioteca autenticada y depot en los resultados PICS de la rama public.
2. Conectarse temporalmente a Steam CM mediante refresh token exclusivamente en Rust. El token persistente continúa cifrado en Android Keystore.
3. Consultar otra vez PICS, comprobar manifest ID y restricciones OS.
4. Solicitar clave de depot a Steam para la cuenta: si el servidor la niega, detenerse.
5. Solicitar manifest request code y directorio CDN, y autenticación del host si es necesaria.
6. Descargar por HTTPS manifiesto real desde Steam, parsearlo y descifrar nombres de archivos si procede.
7. Elegir un archivo regular seguro con hash SHA-1, tamaño 1–8 MiB, como máximo 64 fragmentos consecutivos, cada uno de hasta 2 MiB.
8. Descargar los fragmentos uno por uno, descifrar/descomprimir con Steamroom, comprobar checksum y SHA-1 de cada fragmento.
9. Escribir a archivo temporal privado; al completar, comprobar SHA-1 y tamaño del archivo y publicar atómicamente sin sobrescribir.
10. Exponer estado y bytes verificados en Compose; el usuario puede cancelar sin desinstalar AndroidPC.

## Protecciones y límites

- Una sola tarea CDN en curso y una sola petición de fragmento simultánea.
- Límite de 8 MiB por archivo; 2 MiB por fragmento comprobado.
- Manifiesto raw <=16 MiB, sin comprimir <=64 MiB, <=100000 archivos.
- Plazo máximo de 300 segundos y timeouts por conexión.
- HTTPS y verificación TLS Android obligatorios. No se permite fallback HTTP.
- Las respuestas completas de la biblioteca HTTP upstream se reciben en memoria antes del chequeo de tamaño. Por tanto, estos topes NO son un límite global garantizado de RAM; lectura HTTP estrictamente acotada queda pendiente.
- No se aceptan rutas absolutas, traversal, enlaces simbólicos como destino ni sobrescritura.
- No se muestran tokens, claves, CDN URLs autenticadas ni credenciales en Kotlin o logcat.
- Si Android termina el proceso abruptamente, un .part residual puede quedar y bloquear un reintento: reanudación y limpieza de fallos abruptos quedan para la siguiente fase. No se publica archivo sin verificación completa.
- Es un cliente no oficial que requiere revisión de condiciones de Valve antes de publicación.

## Cómo compilar

En PowerShell desde AndroidPC:

~~~powershell
git fetch origin
git switch feature/steam-lite-cdn-pilot
git pull --ff-only
~~~

Abre GitHub Actions para esta rama:
https://github.com/HarveyYasuo/AndroidPC/actions/workflows/steam-lite-rust.yml

Descarga steam-lite-arm64-v0.6.0 desde la ejecución con Rust tests y ARM64 correctos. Luego:

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

Gradle requiere SDK Android 37 instalado en el PC. La verificación Android APK en GitHub puede omitirse si el runner no tiene SDK37. No desinstales AndroidPC ni borres sus datos (incluida sesión cifrada). Verificar que el motor muestre 0.6.0.

## Primera prueba en Galaxy A50

1. Abrir Steam Lite y recuperar sesión; comprobar la biblioteca.
2. Elegir Avakin Life (AppID 3165680), realizar preflight.
3. Consultar PICS: en el test anterior figuró DepotID 3165681, estimación 329 MiB de instalación; eso no garantiza entitlement.
4. Pulsar «Descargar archivo de prueba del depot 3165681».
5. Compartir estado completado con nombre y bytes, o un código fijo de error, nunca tokens ni QR.
6. Con la aplicación Debug instalada, puede observarse el directorio privado con:
   C:\platform-tools\adb.exe shell run-as com.harvey.androidpc.debug ls files/steam-lite-cdn-pilot

## Pendiente

La instalación de un depot completo y jugable (fase 2B.3) necesitará planificación de todos los depots y DLC/idiomas, autorización por depot, almacenamiento real suficiente, HTTP con tamaño limitado antes de recibirlo, reanudación tras cierre, control de daños, verificación y selección de ruta de instalación. Steamworks/DRM y ejecución de juegos Windows NO están garantizados por este piloto.

Steamroom está fijado al commit 21ba4f8b2117bd72f85b0f3ecde8825a8ca8f128. No se eluden autorizaciones, licencias o DRM.

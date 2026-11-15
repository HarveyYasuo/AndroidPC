# Steam Lite 0.6.1 — conexión Steam CM y transferencia CDN independientes

## Diagnóstico observado

Al pulsar "Descargar archivo de prueba", el Galaxy A50 reportó "Diagnóstico: CM_DISCONNECTED (sin credenciales en registros)". Este código proviene de la CONEXIÓN PRINCIPAL Steam CM en native/steam-lite/src/auth.rs, no de una respuesta HTTP CDN ni del código de descarga. El motivo exacto de la desconexión de Steam CM NO está confirmado: se necesita logcat con marcadores no sensibles y estado del piloto.

La versión 0.6.0 tenía un acoplamiento incorrecto:
- Una desconexión no solicitada de Steam CM limpiaba la biblioteca en memoria y llamaba a depot::cancel.
- depot::cancel llamaba a cdn_pilot::cancel, por lo que destruía una transferencia aunque la conexión nueva de Steamroom ya estuviese autenticándose de forma independiente.
- Compose borraba selección, preflight y vista de depots si auth.phase dejaba de ser ready, y solo permitía mostrar el piloto dentro de ese panel.

## Correcciones en 0.6.1

1. La descarga CDN exige una sesión Steam principal *ready* con juego en biblioteca y depot público PICS antes de comenzar. Adquiere un permiso (lease) por generación, que no puede ser emitido sin ese estado.
2. Si la conexión principal se corta inesperadamente mientras el worker CDN está activo, se conserva únicamente el permiso ya emitido y el catálogo PICS necesario para esa transferencia. La contraseña no se almacena ni se utiliza; Steamroom continúa sujeto a su inicio de sesión mediante token de Steam y debe obtener por RPC la clave del depot autorizada, el código de manifiesto y datos HTTPS de Steam.
3. Una desconexión del CM principal **no autoriza nuevas descargas** ni preflight: al dejar de estar ready, el usuario deberá reconectar sin QR (mediante su sesión cifrada).
4. Cerrar sesión, cambiar de cuenta o iniciar una nueva generación de autenticación invalida el permiso; un intento CDN que detecte el permiso inválido se detiene. Cerrar sesión también envía cancelación del worker.
5. Antes de publicar el archivo descargado y verificado, Rust revalida el permiso de la generación.
6. Compose conserva el panel CDN y el error concreto del piloto aunque Steam CM se desconecte. "CM_DISCONNECTED" se muestra como aviso de la conexión principal, no como código de error CDN. El botón "Reconectar sin QR" no se habilita mientras haya una transferencia activa, ya que iniciar una nueva sesión invalidaría el permiso.

## Limitaciones

- La causa de origen de la caída del CM principal continúa SIN verificarse; abrir dos conexiones Steam con token similar puede estar relacionado, pero no se ha confirmado y no se presume un comportamiento concreto de Valve.
- El permiso es *solo* para el worker ya solicitado mientras el usuario estaba autenticado. No reemplaza las comprobaciones del servidor Steam sobre entitlement ni el acceso a la clave de depot.
- Esta fase mantiene el límite de UN ARCHIVO de hasta 8 MiB, NO instalación completa, y carece de reanudación tras muerte del proceso.
- Si la sesión Steamroom independiente también es rechazada, debe reportar código CDN fijo como TOKEN_LOGIN_FAILED, DEPOT_ACCESS_DENIED o CHUNK_HTTP. El usuario puede compartir solamente esos códigos.
- No se han añadido procesos Windows, Wine ni dependencia nueva de memoria significativa. El límite estricto de cuerpos HTTP antes de recibirlos y la reanudación todavía están pendientes.
- La credencial de Steam Guard cifrada en Android Keystore permanece y NO se borra por CM_DISCONNECTED.

## Instalar

~~~powershell
git fetch origin
git switch feature/steam-lite-cm-disconnect-recovery
git pull --ff-only
~~~

Descargar steam-lite-arm64-v0.6.1 desde una ejecución aprobada de esta misma rama en GitHub Actions y compilar localmente Android con SDK37:

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.1.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

No desinstalar, borrar almacenamiento ni pulsar "Cerrar sesión y borrar credencial".

## Verificación

1. Verificar motor 0.6.1 y sesión cifrada recuperada.
2. Volver a consultar depots PICS; si se eligió Avakin Life, el caso anterior devolvió DepotID 3165681.
3. Iniciar explícitamente prueba CDN y observar el panel de progreso incluso si la conexión principal muestra CM_DISCONNECTED.
4. Anotar ambos campos SEPARADOS: fase/código de la CONEXIÓN PRINCIPAL y fase/código de la TRANSFERENCIA CDN.
5. En caso de cierre, guardar la traza de ADB sin credenciales: `adb logcat -d -b crash -v time`.
6. Si no se cierra pero no descarga, indicar cuál fue el último estado CDN. No asumir que el aviso de CM principal equivale a falta de entitlement.

El repositorio debe permanecer en PR borrador hasta verificar APK, operación real en Galaxy A50 y revisión de términos del cliente Steam no oficial.

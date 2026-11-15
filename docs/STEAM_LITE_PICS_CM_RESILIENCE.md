# Steam Lite 0.6.2 — mantener PICS cuando el Steam CM principal se desconecta

## Evidencia del Galaxy A50

Con el motor Steam Lite 0.6.1, al consultar depots el usuario observó:
«Diagnóstico de conexión Steam CM: CM_DISCONNECTED. No equivale necesariamente a un fallo de descarga CDN.»
La biblioteca seguía mostrando 15 juegos de vista previa; PICS dejó de mostrar resultados. **No hay un tombstone nuevo ni prueba de que Steam haya denegado la autorización al depot.**

## Defecto confirmado en el código

La rama 0.6.1 protegió una descarga CDN ya iniciada, pero no la consulta PICS. Al terminar el bucle del Steam CM principal, `auth.rs` llamaba a `depot::cancel()` si no había un worker CDN activo. Eso cancelaba también la petición Steamroom PICS y borraba los resultados. Además, `depot.rs` usaba `auth::library_contains()`, que solo devolvía true cuando el CM principal estaba en estado `ready`, por lo que una consulta que hubiera completado el login independiente aún podía detenerse al desconectarse el CM principal. La interfaz ocultaba los depots desconectados si aún no había empezado una descarga.

## Corrección aplicada

- El CM principal puede pasar a `disconnected` sin destruir una consulta PICS previamente autorizada ni una descarga independiente. El error `CM_DISCONNECTED` sigue visible, y **no se afirma que la conexión principal esté activa**.
- Al empezar PICS, el motor exige sesión principal `ready`, juego en la biblioteca cargada y refresh token vigente en memoria; se expide un permiso en memoria vinculado a la **generación de autenticación**.
- El trabajador PICS crea su propia conexión Steamroom mediante el token previamente obtenido; verifica la generación después del login y antes de publicar metadatos. Ya no requiere que el CM original siga en `ready`.
- Al terminar PICS, los metadatos del depot y el permiso inicial quedan vinculados a esa misma generación. Permite pulsar «Descargar archivo de prueba» después de una desconexión inesperada, **solo** si la app coincide con la biblioteca, existe un resultado PICS listo de esa misma generación y aún se conserva la credencial privada.
- El worker CDN vuelve a autenticar la cuenta con Steamroom, vuelve a consultar el manifiesto y solicita a Steam la clave autorizada del depot y el código de manifiesto. Una lista de juegos en memoria **no autoriza** por sí sola ninguna transferencia.
- Iniciar una sesión nueva, cambiar cuenta, cancelar el flujo o cerrar sesión invalida la generación, cancela PICS/CDN y borra los permisos en memoria. Cerrar sesión con la opción explícita borra también la credencial cifrada del Android Keystore.
- Compose conserva la selección, la fase PICS y su resultado al detectar `CM_DISCONNECTED`. No dispara reconexión automática ni manual durante PICS/CDN en curso ni reconecta automáticamente al volver a la pantalla si hay un catálogo PICS preparado.
- Las pruebas Rust verifican que un permiso de consulta no permite acceso a un AppID diferente, a una generación antigua o tras cerrar sesión.

## Limitaciones

1. **La causa del cierre inesperado del CM principal no se conoce.** Se ha resuelto su efecto colateral en PICS/CDN, no el problema subyacente. La conexión simultánea podría ser relevante, pero no hay registros suficientes para confirmarlo.
2. El token persistente continúa cifrado y permite reconectar, pero Steam puede revocarlo en cualquier momento.
3. PICS solo recupera metadatos. Steam CDN sigue limitado a un archivo pequeño (máximo 8 MiB) y no instala el juego entero.
4. Si la segunda conexión Steamroom también falla, debe mostrarse el código concreto de PICS/CDN (por ejemplo `TOKEN_LOGIN_FAILED`, `PICS_REQUEST_FAILED`, `DEPOT_ACCESS_DENIED`). Esos códigos, no `CM_DISCONNECTED`, determinan la fase de fallo.
5. No se ha validado esta versión en el Galaxy A50. El ciclo de pruebas y la compilación ARM64 quedan documentados en la PR. La instalación completa, reanudación tras kill y límites HTTP de memoria antes de leer respuestas siguen pendientes.

## Compilar y probar cuando CI ARM64 finalice correctamente

~~~powershell
git fetch origin
git switch feature/steam-lite-pics-cm-resilience
git pull --ff-only
~~~

En https://github.com/HarveyYasuo/AndroidPC/actions/workflows/steam-lite-rust.yml busca una ejecución exitosa de esta rama y descarga `steam-lite-arm64-v0.6.2`.

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.6.2.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

El APK requiere SDK Android 37 local, y el runner puede omitir compilar Kotlin por SDK no disponible. **No desinstales AndroidPC ni borres datos**: la misma firma Debug conserva tu credencial cifrada.

### Test en el Galaxy A50

1. Comprobar motor Rust 0.6.2 y sesión Steam cifrada recuperada.
2. Elegir Avakin Life (AppID 3165680) y ejecutar preflight; consultar depots PICS.
3. Observar tanto `Diagnóstico de conexión Steam CM` como **fase del PICS**. Aunque aparezca `CM_DISCONNECTED`, PICS debería concluir con el depot 3165681 o un error PICS específico.
4. Si aparece el depot PICS, pulsar la descarga de archivo de prueba. No hay garantía de entitlement: el servidor Steam debe autorizar el depot.
5. Anotar fase y código de error del CDN, si aparece. Un resultado `completed` solo corresponde a un archivo pequeño verificado, no a una instalación del juego.
6. Si se cierra la app, obtener `adb logcat -d -b crash -v time` y marcadores `SteamLitePICS` sin compartir códigos QR ni tokens.

**La PR permanece experimental y no se debe integrar en Play Console sin validar APK, seguridad y condiciones de Valve.**

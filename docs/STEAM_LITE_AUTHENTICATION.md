# Steam Lite Authentication — Fase 1 experimental

**Rama:** feature/steam-lite-authentication  
**Base:** feature/steam-lite-rust; el Steam Windows original y Wine/Box64 no se tocan.  
**Motor:** steam-lite-core 0.2.0, ARM64 Android API 26, Rust + steam-cm-protocol 0.4.1 (MIT).  
**Estado:** código integrado; validar en Galaxy A50 antes de considerar la función operativa.

## Qué hace

- Inicia autenticación Steam CM únicamente tras tocar **Iniciar sesión con QR de Steam Guard**.
- Espera un código QR de autorización del servidor y lo presenta en Compose mediante ZXing Core.
- El código puede cambiar durante la espera. La app refresca cada 900 ms y reemplaza el QR.
- Tras aprobación y autenticación obtiene nombre de cuenta, SteamID y solicita biblioteca.
- Presenta el número de juegos adquiridos y una vista previa de hasta 15 (40 almacenados en memoria).
- **Cerrar sesión / cancelar** corta el flujo asíncrono. Al abandonar la pantalla también se cancela.
- La función no ejecuta Windows Steam, WebHelper, Wine, Box64 ni PRoot.
- No hay ni entrada de contraseñas ni sincronización de credenciales de Steam Windows.

## Seguridad y límites

- Los tokens obtenidos por el protocolo son necesarios para completar el inicio de sesión.
  En esta primera implementación se usan **solo en memoria de proceso**, no se escriben a disco,
  prefs, logs, telemetría, Git o respaldo Android.
- El QR es un desafío temporal con valor de autorización. No copiar, compartir, registrar ni
  publicar capturas del QR. La biblioteca Rust comparte su URL solo con Compose mediante JNI.
- Se utiliza un único trabajador asíncrono con cancelación y un identificador de generación
  para ignorar eventos que lleguen después de cancelar.
- Los errores en UI son **códigos fijos**, no mensajes de red sin filtrar, para evitar exponer
  material sensible.
- La sesión finaliza al salir de la pantalla; **no hay login persistente**, reconexión automática,
  cifrado de tokens en Android Keystore ni descargas. Son tareas posteriores.
- El cliente basado en protocolo CM **no es oficial de Valve**. El Acuerdo de Suscriptor contiene
  restricciones sobre el uso de sus protocolos y software; se necesita análisis de permisos y
  condiciones antes de distribuir la función en Play Store. Esta PR permanece en borrador.
- Steam puede mostrarte en línea durante la conexión; no equivale a modo invisible.
- Si tienes Steam Mobile en el mismo teléfono, necesitarás otro dispositivo para escanear
  el QR presentado en la pantalla de AndroidPC. No se implementó OAuth web alternativo.

## Pasos para instalar en el Galaxy A50

Desde la raíz del repositorio, en PowerShell:

\`\`\`powershell
git fetch origin
git switch feature/steam-lite-authentication
git pull --ff-only
\`\`\`

En GitHub Actions, abre una ejecución **correcta** de
[Steam Lite Rust (phase 1)](https://github.com/HarveyYasuo/AndroidPC/actions/workflows/steam-lite-rust.yml)
para esa rama y descarga **steam-lite-arm64-v0.2.0** (ZIP).

\`\`\`powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.2.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
\`\`\`

No uses el .so **0.1.0**, porque le faltan los métodos JNI de autenticación. El importador
verifica el formato ELF y la presencia de la biblioteca en APK; no comprueba versión
del motor. Valida que la pantalla **Verificar motor Rust nativo** anuncie **0.2.0**.

Si el dispositivo conserva la instalación de Steam Windows, usa **adb install -r**;
no desinstales la app ni borres los prefijos. Firma con la misma debug keystore local.

## Prueba de integración

1. Abre AndroidPC > Steam (experimental), pulsa Verificar motor Rust nativo;
   comprueba que muestre 0.2.0.
2. Sin abrir Steam Windows, pulsa **Iniciar sesión con QR de Steam Guard**.
3. Comprueba que la pantalla cambie de "Conectando" a QR sin cerrar la app.
4. Con una cuenta Steam autorizada en Steam Mobile en otro dispositivo,
   escanea y aprueba el inicio de sesión.
5. Comprueba que aparezca tu cuenta y un número de juegos adquirido.
6. Toca **Cerrar sesión de prueba**; la pantalla debe regresar al estado inicial.
7. Abandona el menú, regresa, y verifica que **no** se reanude sesión de forma automática.
8. Mientras el QR esté visible, captura PSS con
   \`adb shell dumpsys meminfo com.harvey.androidpc.debug\` y comprueba
   \`adb shell ps -A -o PID,PPID,RSS,NAME\`: los procesos Steam Windows,
   Box64, wineserver y Xvfb no deberían aparecer por esta nueva acción.
9. Si hay error, comparte solo el **código** (\`CM_CONNECT\`, \`AUTH_REJECTED\`,
   \`QR_TIMEOUT\`, \`LIBRARY_TIMEOUT\`...), no el código QR ni tokens.

La biblioteca puede reportar datos incompletos si Steam no responde a la petición
GetLibrary. No interpretamos la falta de lista como una cuenta sin juegos.

## Criterios de aceptación

- \`cargo fmt --check\`, \`cargo test\` y \`cargo ndk\` en CI: PASS.
- APK Debug compila con ZXing y contiene \`libsteam_lite.so\` ARM64 0.2.0.
- QR se presenta con datos reales solo tras consentimiento táctil.
- Steam Mobile puede aprobarlo y Rust recibe un evento de éxito.
- La aplicación muestra cuenta, número de juegos y vista previa o código de error.
- Cancelación limpia la pantalla y destruye la conexión sin bloquear Compose.
- Proceso AndroidPC permanece estable, sin WebHelper en el ensayo nativo.
- RSS/PSS medidos; no afirmar ahorro de RAM sin comparación A/B.

## Fuentes

- steam-cm-protocol v0.4.1: https://docs.rs/steam-cm-protocol/0.4.1/steam_cm_protocol/
- Biblioteca upstream: https://github.com/LargeModGames/steam-cm-protocol
- Steam Subscriber Agreement: https://store.steampowered.com/subscriber_agreement/
- ZXing Core: https://central.sonatype.com/artifact/com.google.zxing/core

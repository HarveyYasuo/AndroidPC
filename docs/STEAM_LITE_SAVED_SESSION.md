# Steam Lite 0.5 — sesiones cifradas y recuperación sin QR

**Rama:** `feature/steam-lite-session-persistence` (basada en `feature/steam-lite-depot-discovery`).  
**Dispositivo de referencia:** Galaxy A50, Fresh One UI 6.1.1 (custom ROM Android 14), variante Debug.

## Para qué se implementó

En un solo teléfono es difícil alternar AndroidPC, Steam Guard y WhatsApp para escanear el QR. Además, el código anterior cancelaba el inicio de sesión si Compose abandonaba la pantalla. Esta fase resuelve ambos problemas:

- Al cambiar de aplicación, **el trabajador de autenticación QR continúa** hasta ser aprobado, cancelado explícitamente o agotar su tiempo de espera.
- Tras la aprobación de Steam Guard, Rust guarda el refresh token con el adaptador Android Keystore sin necesitar que la pantalla siga abierta.
- En la próxima apertura del menú Steam, la aplicación intenta **reanudar la sesión cifrada automáticamente**. Si Steam acepta el token, obtiene la biblioteca sin nuevo QR.
- Existe un botón **Cerrar sesión y borrar credencial** que cancela la sesión Rust, borra el archivo cifrado y elimina la clave Android Keystore.
- **Cancelar intento** no borra una credencial previamente guardada.
- Se mantienen la consulta Steam PICS y las fases previas; no se realizan descargas.

## Implementación de seguridad

`SteamLiteSessionVault.kt` cifra la credencial con **AES-256/GCM gestionado por AndroidKeyStore** (el tamaño efectivo de clave es el generado por el proveedor Android Keystore del dispositivo; se solicita AES del proveedor). El archivo se guarda usando `AtomicFile` en `Context.noBackupFilesDir/steam_lite_session.bin`; no participa en Android Backup, y la clave privada no puede exportarse mediante las APIs normales de Keystore.

El token **atraviesa JNI únicamente hasta un objeto interno del almacén**, que lo cifra inmediatamente en el trabajador Rust. Las credenciales **no se añaden a estados de Compose, registros, JSON, Git, analíticas ni URL**. Temporalmente sí existen copias como cadenas en memoria JVM/JNI; las cadenas no pueden borrarse de forma fiable. El flujo se limita a esta implementación interna, que deberá revisarse antes de publicar.

La clave del almacén no requiere autenticación biométrica al reutilizarla: es una decisión específica de comodidad de desarrollo. Un atacante con control del teléfono o del proceso podría intentar usar una sesión válida; mantener bloqueo de pantalla y usar **Cerrar sesión y borrar credencial** para revocar el acceso local. Borrar el registro local **no revoca automáticamente el token ante Valve**: utiliza las opciones de seguridad de Steam para revocación de otras sesiones si fuese necesario.

El refresh token puede vencer o ser revocado por Steam; en ese caso verás un error de reanudación y podrás volver a autenticarte con QR. El QR sigue siendo una vía manual. No hay garantía de persistencia indefinida.

## Compilar e instalar

Desde la raíz del proyecto (PowerShell):

```powershell
git fetch origin
git switch feature/steam-lite-session-persistence
git pull --ff-only
```

Una vez exista una ejecución de GitHub Actions **correcta** para esta rama, descarga su artefacto `steam-lite-arm64-v0.5.0` y compila:

```powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.5.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Utiliza la misma firma Debug local para conservar datos. No desinstales AndroidPC. El repositorio aún requiere Android SDK 37 para compilar el APK.

**Importante:** la versión anterior **0.4.0 no guardaba tokens**. Tras instalar 0.5.0 será necesario aprobar **una vez más** Steam Guard. Confirma que la pantalla muestra **Sesión cifrada guardada** antes de cerrar el proceso. Después debería poder reconectar sin QR, si Steam no ha revocado la sesión.

## Prueba para Galaxy A50

1. Verificar motor 0.5.0 en menú Steam.
2. Iniciar sesión una vez con QR y Steam Guard.
3. Comprobar mensaje **Sesión cifrada guardada** con biblioteca lista.
4. Salir de AndroidPC, forzar detención del proceso (no borrar datos) y volver a abrir la pantalla Steam.
5. Debe aparecer **Reanudando sesión cifrada sin QR...**, después biblioteca. La conexión puede tardar unos segundos.
6. Ir a WhatsApp/Steam Guard durante un intento QR y regresar. Si Android no mata el proceso, el trabajador no debería haberse cancelado por navegar fuera de la pantalla.
7. Pulsar **Cerrar sesión y borrar credencial**, forzar detención, abrir: no debe producirse una reconexión automática.
8. Comparar memoria y ZRAM cuando convenga; no inferir ahorro a partir de la etiqueta RSS de AndroidPC.

Si falla, compartir solamente **fase** y **código de error**. Nunca compartir tokens, contenido cifrado del almacén, QR activo o encabezados de autenticación.

## Limitaciones de validación

Los tests y compilación Rust de CI validan compilación y JNI, **no prueban Android Keystore ni reanudación real contra Steam**. El APK Kotlin puede no compilar en GitHub Actions si falta SDK 37, aunque el job del workflow se marque correcto al omitirlo. El ensayo en Galaxy A50 y revisión de riesgos de almacenamiento de sesión siguen siendo necesarios antes de fusionar o distribuir. Las condiciones de Valve para integraciones no oficiales también deben revisarse.

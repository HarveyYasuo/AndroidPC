# Steam Lite Downloads — fase 2A

Rama: feature/steam-lite-downloads
Base: feature/steam-lite-authentication
Motor: steam-lite-core 0.3.0

Dispositivo de referencia: Galaxy A50 con Fresh One UI 6.1.1 (custom ROM Android 14), 4 GB nominales. Las pruebas anteriores fueron Debug; no comparar con firmware stock.

## Estado exacto

Esta etapa implementa la selección del juego de una biblioteca autenticada, la precomprobación de espacio y un escritor verificado en Rust. NO descarga archivos de Steam todavía. El botón disponible es **Comprobar antes de descargar**, no Descargar.

Componentes:
- Preflight con AppID en la lista completa de la biblioteca cargada en memoria de Rust.
- Validación de espacio interno: 256 MiB de reserva mínima. No es una estimación del tamaño del juego.
- Escritura por streaming con buffer de lectura de 64 KiB; máximo por llamada de escritura 2 MiB.
- SHA-1 y tamaño esperado verificados antes de publicar archivos; bloqueo de sobrescritura.
- Rutas de manifiesto saneadas; rechazo de rutas absolutas, ascensos ../, unidades Windows y caracteres de control.
- Pruebas de errores de hash, escritura incompleta, rechazo de archivos existentes y rutas inseguras.
- No guarda credenciales, no inicia Wine, no modifica Steam original ni los datos de juegos.

Una entrada en la biblioteca NO demuestra una licencia de acceso a todos los depots o ramas. La autorización y selección de depots deben realizarse mediante Steam antes de transferir contenido.

El escritor de esta fase funciona sobre un directorio privado del proceso Android. No tiene recuperación de archivos temporales después de una muerte abrupta del proceso ni reanudación CDN. No usarlo para instalaciones reales hasta añadir esas capacidades.

## Próxima etapa: 2B — conexión autenticada a depots

Revisado el código público de https://github.com/landaire/steamroom. Su cliente Steam de descarga tiene una arquitectura distinta a steam-cm-protocol 0.4.1 utilizado en el QR actual. No se han integrado sus APIs, y no se ha supuesto que una sesión de la otra biblioteca funcione directamente.

Faltan: autorización de depots y manifesos, selección de plataforma Windows, manejo de Steam Guard/sesiones sin exposición de tokens por JNI, verificación de tamaño, descargas CDN con concurrencia 1–2, cancelación, persistencia mínima para reanudar, pruebas de corrupción de datos y revisión de las condiciones de Valve. Hasta entonces no habilitar un botón de descarga real.

## Compilar e instalar (cuando quieras probar)

Desde la raíz AndroidPC en PowerShell:

~~~powershell
git fetch origin
git switch feature/steam-lite-downloads
git pull --ff-only
~~~

Abre una ejecución exitosa de GitHub Actions en
https://github.com/HarveyYasuo/AndroidPC/actions/workflows/steam-lite-rust.yml
de la rama de descargas y baja el archivo ZIP del artefacto steam-lite-arm64-v0.3.0.

~~~powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.3.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
~~~

No uses la librería 0.2.0: falta el nuevo método JNI. La compilación del proyecto requiere Android SDK 37. El runner GitHub puede omitir la compilación Kotlin si ese SDK todavía no está disponible; en ese caso la verificación del APK queda pendiente de la compilación local.

Comprobar: motor 0.3.0; iniciar Steam Guard QR; abrir la biblioteca y elegir un juego en el apartado **Steam Lite Downloads — preparación (fase 2A)**; pulsar **Comprobar antes de descargar**; debería indicar precomprobación correcta o un código de error, pero no transferir archivos.

## Condiciones y limitaciones

El protocolo Steam utilizado es no oficial. Revisar el acuerdo de Valve antes de distribución pública; conservar esta rama como experimental.

SHA-1 verifica los bytes frente al hash que se derive del manifiesto auténtico, pero no sustituye la autenticación de su origen. El buffer de 64 KiB no es una medición ni límite de RSS del proceso AndroidPC, que contiene otros componentes.

Los benchmarks de rendimiento en este Galaxy A50 con ROM personalizada Android 14 se realizarán después, idealmente con muestras Debug/Benchmark separadas y comparación de PSS, SwapPSS, RAM disponible y procesos.

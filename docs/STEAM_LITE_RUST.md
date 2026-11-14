# Steam Lite Rust — fase 0 (prototipo aislado)

**Estado:** fuente creada en `feature/steam-lite-rust` (basada en
`feature/steam-official-client-pilot`). Todavía se requiere compilar en un
equipo con Rust + Android NDK y probar en el Galaxy A50.

## Objetivo

Evitar que la navegación, el inicio de sesión y las descargas futuras necesiten
ejecutar el cliente Steam de Windows, CEF y Wine en un teléfono ARM64 de 4 GB.

La fase 0 no implementa autenticación, catálogo, Steam Guard ni descargas;
solo valida una biblioteca Rust nativa y un puente JNI bajo demanda, preservando
el cliente original y todos los datos Wine. No inicia hilos de red.

## Contenido implementado

- `native/steam-lite/` — crate Rust `cdylib` con JNI (`jni` 0.21.1).
- `memory.rs` — lectura de `VmRSS` desde `/proc/self/status`.
  **RSS corresponde a todo AndroidPC, no solo a Rust**, y no es PSS.
- `transfer_budget.rs` — un buffer acotado a 2 MiB con pruebas.
  Se utilizará en una etapa posterior; **todavía no descarga contenido**.
- `SteamLiteEngine.kt` — carga diferida de `libsteam_lite.so`. Si no
  existe, presenta un error informativo en lugar de impedir abrir AndroidPC.
- Sección **Steam Lite — motor Rust ARM64 (fase 0)** en la pantalla experimental
  Steam, con botón **Verificar motor Rust nativo**.
- Reglas R8 para no renombrar la clase o los métodos JNI en Benchmark/Release.

## Preparar el entorno Windows

Necesario: Rust/cargo/rustup, Android NDK, `cargo-ndk` y el JDK/SDK que
AndroidPC ya usa.

```powershell
rustup target add aarch64-linux-android
cargo install cargo-ndk
```

Si `cargo-ndk` no encuentra el NDK, configura `ANDROID_NDK_HOME` apuntando
a la carpeta de una versión de NDK instalada por Android Studio, por ejemplo
en `%LOCALAPPDATA%\Android\Sdk\ndk\<version>` (sustituye `<version>`
por una versión realmente instalada; no crees carpetas ficticias).

## Compilar el motor y empaquetarlo

Desde la carpeta raíz de AndroidPC:

```powershell
git fetch origin
git switch feature/steam-lite-rust
git pull --ff-only

.\scripts\build-steam-lite.ps1
.\gradlew.bat :app:assembleDebug
```

El script primero ejecuta `cargo test` para el host y luego compila el
target `aarch64-linux-android` para API 26. Coloca:

`app/src/main/jniLibs/arm64-v8a/libsteam_lite.so`

El archivo .so está ignorado en Git (no se versiona ni se entrega como fuente).
Gradle lo empaqueta automáticamente desde `jniLibs`, junto con las bibliotecas
nativas existentes; no se necesita compilar Wine ni Box64 otra vez.

### Alternativa sin instalar Rust localmente

La acción **Steam Lite Rust (phase 0)** de GitHub compila el motor para
ARM64 y, **si la compilación y verificación finalizan correctamente**, publica
el artefacto `steam-lite-arm64-v0.1.0` durante 7 días. En la pestaña
[Actions](https://github.com/HarveyYasuo/AndroidPC/actions/workflows/steam-lite-rust.yml),
abre una ejecución correcta de la rama `feature/steam-lite-rust` y descarga
el artefacto `steam-lite-arm64-v0.1.0` (ZIP). Desde PowerShell, en el
repositorio AndroidPC, usa el instalador/verificador incluido:

```powershell
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.1.0.zip" -BuildDebug
```

Cambia el nombre o ruta del ZIP cuando la descarga tenga otro nombre.
El script comprueba que el archivo es un ELF de 64 bits AArch64,
coloca `libsteam_lite.so` en `app/src/main/jniLibs/arm64-v8a/`,
compila el APK Debug e inspecciona que el ZIP APK **contenga**
`lib/arm64-v8a/libsteam_lite.so`. Si falta, detiene el proceso.
No necesitas instalar `cargo` ni el NDK en tu PC si usas el artefacto
de una ejecución exitosa. No uses bibliotecas de procedencia distinta.

Instala encima de la app Debug existente:

```powershell
& "C:\platform-tools\adb.exe" install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

Abre AndroidPC > menú superior > **Steam (experimental)** >
**Verificar motor Rust nativo**.

Resultado esperado si el motor se cargó: cadena
`steam-lite-core/0.1.0 (aarch64-android)` y RSS del proceso completo.
La etiqueta del buffer de 2048 KiB no implica que se haya reservado esa
memoria: únicamente representa el límite del tipo de buffer experimental.
El resultado debe observarse en el teléfono; el código no está aún probado allí.

Si se muestra `UnsatisfiedLinkError`, verifica primero que exista el .so
y que `app-debug.apk` lo incluya bajo `lib/arm64-v8a/`.

Puedes compilar AndroidPC sin Rust: el botón informará que el motor no está
disponible. Esto facilita mantener la rama Steam Windows operativa.

## Medición de memoria: método

1. Reinicia AndroidPC sin lanzar Wine ni Steam.
2. En Android, abre el menú Steam; aún no presiones **Verificar motor Rust**.
3. Registra PSS/RSS de AndroidPC con:
   ```powershell
   & "C:\platform-tools\adb.exe" shell dumpsys meminfo com.harvey.androidpc.debug
   ```
4. Pulsa **Verificar motor Rust nativo**; repite la lectura.
5. Repite varias veces en estados comparables; restar lecturas del proceso
   solo es un estimador con ruido, **no** una medición exclusiva de Rust.
6. Comprueba que `ps -A` no muestra Wine/Steam/Box64 iniciados por la prueba.

No presupuestar 64 MiB como un dato verificado. El objetivo inicial es
medir una línea base y evitar cargas o buffers gigantes.

## Fase siguiente: autenticación Steam legítima

Evaluar `steam-cm-protocol` (Steam Guard/QR/biblioteca) y `steamroom`
(CDN/manifiestos) por separado: versiones, licencias, política de seguridad,
resistencia a reconexiones, APIs de borrado/caducidad de sesión y límites.
No incluir claves en APK, logs o Git. Tokens: Android Keystore y acceso
restringido; no suplantar al cliente Steam ni intentar burlar DRM.
Los endpoints/protocolos no oficiales requieren revisión antes de publicación.

Criterio para comenzar la fase 1: `cargo test` PASS, build arm64 PASS, prueba
JNI PASS, proceso sin Wine PASS, datos originales de Steam intactos.

# AndroidPC — reglas y build

## Reglas
- No introducir APIs de Android obsoletas.
- Preferir las APIs y la arquitectura ya usadas en el proyecto.
- Antes de añadir una clase, buscar una implementación equivalente.
- No duplicar funcionalidad existente.
- Preservar la arquitectura. No migrar arquitectura sin pedirlo.
- Usar las dependencias/versiones del proyecto. No degradar dependencias.
- No reemplazar APIs modernas por legacy.
- Correr build/lint tras cambios significativos.

## Entorno (Windows)
- **Proyecto**: `C:\Users\harve\OneDrive\Documentos\deepseek-harness\default-workspace\AndroidPC`
  (clon git del repo `HarveyYasuo/AndroidPC`, remoto SSH, rama `main`). Al estar dentro de
  OneDrive, conviene tener en cuenta la sincronización mientras se compila.
- **Ya no se usa WSL**: se trabajaba en WSL, pero Windows se reinstaló y ahora el proyecto va
  directo en Windows (WSL no está instalado). Las rutas `/mnt/...`, `~/...` y `.wslconfig` de
  esa etapa **no aplican**: no reutilizarlas ni darlas por buenas.
- **JDK**: el JBR que instala Android Studio, `C:\Program Files\Android\Android Studio\jbr`
  (OpenJDK 25.0.3). Android Studio ya lo usa por su cuenta; para compilar desde consola hay que
  apuntar `JAVA_HOME` a esa ruta (o fijarla como variable de entorno de usuario).
- **Android SDK**: `C:\Users\harve\AppData\Local\Android\Sdk` (`sdk.dir` en `local.properties`,
  que no se versiona). Contenido: `cmdline-tools\latest` (sdkmanager/avdmanager), `platform-tools`
  (adb), `platforms\android-37.0`, `build-tools\36.0.0` y `sources\android-37.0`. Compilar con
  `compileSdk 37` no requiere `build-tools 37`.
- **Firma**: `keystore.properties` (no versionado) → `storeFile` apuntando a la keystore en
  Windows. Sin ese fichero la build de release cae a la clave de debug. La ruta anterior
  (`/mnt/c/Users/Harvey/keyOG`) era de WSL y ya no aplica.
- **Recomendador DeepSeek**: `deepseek.properties` (no versionado) con `DEEPSEEK_API_KEY`; sin él
  la clave queda vacía en `BuildConfig` y el recomendador no funciona.
- **Anuncios (AdMob)**: `ads.properties` (no versionado) con `admobAppId` y
  `admobAppOpenUnit`; sin él la build usa los IDs de prueba de Google. El
  consentimiento (UMP) y el anuncio app-open están en `data/ads/AdsManager.kt`;
  el anuncio no se muestra dentro de una partida.
- **Emulador**: no instalado a propósito. El APK es `arm64-v8a` **únicamente**, así que en un host
  Windows x86_64 un emulador no sirve: se prueba en un dispositivo real por `adb`.

## Build / verify (Windows, PowerShell)
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "C:\Users\harve\AppData\Local\Android\Sdk"

.\gradlew.bat :app:bundleRelease   # AAB firmado -> app\build\outputs\bundle\release\app-release.aab
.\gradlew.bat :app:assembleRelease # APK release firmado
.\gradlew.bat :app:assembleDebug   # APK debug -> app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat :app:lintRelease     # debe pasar con 0 errores
```

- En Windows se usa `gradlew.bat`; el `./gradlew` de bash era de la etapa WSL.
- `gradle.properties` mantiene heap (`-Xmx2560m`), workers (4), configuration cache y build
  cache. **Medido en Windows** (8 CPUs, JBR 25, Gradle 9.5): primer build en frío ~8m47s
  (incluye descargar Gradle y todas las dependencias), build en caliente ~4 s, `lintRelease`
  ~3m44s. Los tiempos de la etapa WSL sobre `/mnt/d` (9p) ya no son referencia.
- Verificado el 2026-10-10: `:app:assembleDebug` produce un APK de 36,8 MB (352 entradas, solo
  ABI `arm64-v8a`, 23 `.so`) y `:app:lintRelease` pasa con 0 errores; el informe queda en
  `app\build\reports\lint-results-release.html`.
- Para builds locales del bundle puede añadirse `-x lintVitalRelease` (el lint se corre aparte
  con `lintRelease`).
- `versionCode`/`versionName` se suben en `app/build.gradle.kts` en cada entrega a Play.
- Consulta `docs/PUBLICACION_PLAY.md` para la ficha y los pasos de Play.

## Runtime (Wine / prefijos / descargas): diagnosticar antes de tocar
- **Antes de cambiar nada del runtime**, comparar con el último estado bueno:
  - `git log --oneline <commit-del-último-release>..HEAD` y
    `git diff --stat <commit> HEAD -- app/src/main/java/**/data/` para ver **qué
    se tocó de verdad** (si el fichero sospechoso no aparece, el fallo no viene
    de ahí).
  - **Artefactos**: releases de GitHub vía API (`/repos/<user>/<repo>/releases`)
    → `size` + `sha256` para descartar "fichero cambiado/corrupto" sin descargar.
- **No proponer arreglos de runtime desde suposiciones**: primero evidencia —
  logcat del dispositivo, ficheros reales con `run-as`, y el diff de código.
- Al arreglar un bug de runtime, **documentar la causa en el commit** (qué
  pasaba y por qué) para no repetirlo.
- Versiones fijadas: **Wine 10.10 `-p3`** (`Wine10_10Parchado`) es la correcta;
  p1/p2 se descartaron. No cambiarla sin evidencia de un dispositivo real.

## Uso eficiente de contexto (agente)
- **LSP con moderación**: máximo 1–2 llamadas por tarea y solo sobre posiciones exactas
  (hover/definición/diagnóstico de un símbolo). **No** volcar `documentSymbol` ni listas
  largas de `findReferences`.
- Preferir **`rg`/lecturas con rangos concretos** antes que volcados completos de ficheros.
- **Nunca lanzar builds/lint/comandos largos en primer plano**: bloquean la consola del agente
  (no se puede escribir). Lanzarlos SIEMPRE en segundo plano, con la salida a un log; en
  PowerShell, p. ej.:
  `Start-Process .\gradlew.bat -ArgumentList ':app:lintRelease' -RedirectStandardOutput build.log -NoNewWindow`
  (o el job en segundo plano del agente). Luego consultar el log con lecturas cortas
  (`Get-Content -Tail`, `Select-String`), sin esperas bloqueantes ni `sleep` largos.
- Mostrar solo el resumen (p. ej. `BUILD SUCCESSFUL` o los errores); nunca el log entero.
- No repetir contexto ya conocido ni re-explorar lo que ya está resuelto.

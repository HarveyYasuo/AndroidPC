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

## Entorno (WSL)
- **Proyecto**: `/mnt/d/AndroidPC` (= `D:\AndroidPC`). Movido desde `~/AndroidPC` (ext4)
  el 2026-09-25 para liberar espacio en C:. **Ojo**: `/mnt/d` es 9p, así que los builds
  son **más lentos** que en ext4 (medido antes: ~156× más lento en ficheros pequeños).
  Si hace falta un build rápido, copiar el proyecto a `~` y compilar allí.
- **JDK**: Temurin 21 en `/home/harvey/jdk21` (`JAVA_HOME`).
- **Android SDK**: `/home/harvey/Android/Sdk` (`sdk.dir` en `local.properties`).
- **Firma**: `keystore.properties` (no versionado) → `storeFile=/mnt/c/Users/Harvey/keyOG`.

## Build / verify (WSL)
```bash
export JAVA_HOME=/home/harvey/jdk21
export ANDROID_HOME=/home/harvey/Android/Sdk

./gradlew :app:bundleRelease   # AAB firmado → app/build/outputs/bundle/release/app-release.aab
./gradlew :app:assembleRelease # APK release firmado
./gradlew :app:assembleDebug   # APK debug
./gradlew :app:lintRelease     # debe pasar con 0 errores
```

- WSL está configurado con **7 GB / 6 CPU / 4 GB swap** (`.wslconfig`); `gradle.properties`
  ajusta heap (`-Xmx2560m`), workers (4), configuration cache y build cache a ese entorno.
  Medido: cold ~2 min, warm ~1.7 s, incremental ~1.4 s, lint ~3.5 min, sin swap.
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
- **Nunca lanzar builds/lint/comandos largos en primer plano**: bloquean la consola de
  opencode (no se puede escribir). Lanzarlos SIEMPRE en segundo plano:
  `nohup ./gradlew ... > /tmp/build.log 2>&1 &` y luego consultar el log con comandos
  cortos (`tail`, `grep`), sin `sleep` largos ni esperas bloqueantes.
- Mostrar solo el resumen (p. ej. `BUILD SUCCESSFUL` o los errores); nunca el log entero.
- No repetir contexto ya conocido ni re-explorar lo que ya está resuelto.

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
- **Proyecto**: `~/AndroidPC` (filesystem nativo ext4; mucho más rápido que `/mnt/c`).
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

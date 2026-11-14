# Comparación reproducible de AndroidPC Debug vs Benchmark (Steam)

## Motivación

En Galaxy A50 (2026-11-14), Steam original pudo descargar actualizaciones
después de instalar GnuTLS y certificados; Android registró varios cierres
`LOW_MEMORY`. La salida `ps -A -o PID,PPID,RSS,NAME` mostró varios
`steamwebhelper.exe` simultáneos. Las lecturas RSS **incluyen páginas
compartidas y no deben sumarse como memoria física única consumida**.

El objetivo de este piloto es cuantificar si un AndroidPC optimizado reduce
su propia carga de memoria mientras se mantiene el mismo Wine/Box64/Steam.
No se afirma que optimizar el APK optimice los procesos de Steam.

## Variantes

| Build | Paquete | Firma | R8 minify | Shrink | Depuración |
|---|---|---|---|---|---|
| Debug | `com.harvey.androidpc.debug` | Clave debug de Gradle | No activado | No activado | Sí |
| Benchmark | `com.harvey.androidpc.debug` | **Misma clave debug** | Sí (Release) | Sí | No |
| Release | `com.harvey.androidpc` | Release o fallback debug | Sí | Sí | No |

`benchmark` usa `initWith(release)`, sobreescribe `applicationIdSuffix`
y `signingConfig`, y fuerza `isDebuggable = false`. No se sube a Play
ni modifica la app publicada.

**Muy importante:** una build `benchmark` NO admite `adb run-as`.
Para los logs de Steam, conserva la build Debug o usa mecanismos
de exportación de logs no privados.

## Preparación (PowerShell 5.1, directorio raíz de AndroidPC)

```powershell
git fetch origin
git switch feature/steam-official-client-pilot
git pull --ff-only
.\gradlew.bat :app:assembleDebug :app:assembleBenchmark
```

El comando genera:

- `app\build\outputs\apk\debug\app-debug.apk`
- `app\build\outputs\apk\benchmark\app-benchmark.apk`

No desinstales ni borres datos de la app. Si `adb install -r` muestra
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`, detente: comprueba que el nuevo
APK se firmó con la misma clave de depuración de tu equipo antes de
hacer cambios (nunca uses `adb uninstall` como solución).

## Prueba A: Debug

1. Cierra las sesiones Wine previas con el propio botón de AndroidPC y
   verifica que no queden procesos huérfanos antes del ensayo.
2. Instala Debug (conserva los datos):
   ```powershell
   & "C:\platform-tools\adb.exe" install -r ".\app\build\outputs\apk\debug\app-debug.apk"
   ```
3. Abre AndroidPC, espera a la pantalla principal, sin ejecutar Steam aún.
4. Ejecuta el script de medición en PowerShell; inmediatamente después
   abre Steam dentro de AndroidPC:
   ```powershell
   .\scripts\measure-steam-memory.ps1 -Tag debug -Seconds 180 -IntervalSeconds 2
   ```
5. El script termina al alcanzar los 180 segundos **o** tras detectar dos
   muestras consecutivas sin AndroidPC, después de haber visto procesos Steam.
   Guarda CSV parciales cada cinco muestras para que una interrupción manual no
   pierda todo lo observado.

## Prueba B: Benchmark

1. Instala la build optimizada **encima de Debug**, sin desinstalar:
   ```powershell
   & "C:\platform-tools\adb.exe" install -r ".\app\build\outputs\apk\benchmark\app-benchmark.apk"
   ```
2. Abre AndroidPC y repite el **mismo escenario** (pantalla, resolución,
   conexión, temperatura aproximada y condiciones de fondo).
3. Captura:
   ```powershell
   .\scripts\measure-steam-memory.ps1 -Tag benchmark -Seconds 180 -IntervalSeconds 2
   ```

## Comparación automática

```powershell
.\scripts\compare-steam-memory.ps1
```

Archivos generados en `benchmarks\steam\`:

- `debug-*-summary.csv` / `benchmark-*-summary.csv`: conteos, RSS,
  MemAvailable y SwapFree.
- `*-processes.csv`: PID, PPID, nombre y RSS por proceso en cada muestra.
- `*-exit-info.txt`: registros históricos del sistema, comprobar
  `reason=3 (LOW_MEMORY)` nuevos.

Comparar, en este orden:

1. Número y tiempo de cierres `LOW_MEMORY` (confirmar nuevos timestamps).
2. Si la interfaz Steam llega a mostrarse y conserva fluidez.
3. Mínimo `MemAvailable` y `SwapFree` durante cada arranque.
4. Máximo y evolución de los procesos `steamwebhelper.exe`.
5. RSS del proceso AndroidPC y del conjunto **solo como indicadores**
   (RSS de procesos comparte páginas).

Los dos experimentos tienen sesgos posibles: Steam puede actualizarse en
un ensayo y no en el otro, la caché puede variar y el sistema puede estar
más caliente. Si hay diferencias pequeñas, repetir alternando el orden.

## Volver a Debug

Es seguro volver al APK Debug con la misma firma y versión:

```powershell
& "C:\platform-tools\adb.exe" install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

No mezclar `benchmark` con la variante Release publicada. Dejar el
PR en borrador hasta compilar en Android Studio/Gradle y validar el
resultado en el Galaxy A50.

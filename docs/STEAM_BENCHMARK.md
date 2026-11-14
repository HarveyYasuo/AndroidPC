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

## Prueba siguiente: desactivar la aceleración GPU de CEF sin modificar Steam

En las dos mediciones del Galaxy A50 (14 de noviembre de 2026), hasta cuatro
`steamwebhelper.exe` aparecieron mientras `MemAvailable` cayó por debajo de
200 MiB. AndroidPC desapareció hacia ~75 s (Debug) y ~60 s (Benchmark).
El historial Android tiene múltiples `LOW_MEMORY`; para asociar cada cierre
a una medición se necesitan timestamps. Esos resultados **NO** prueban que
desactivar la aceleración de CEF reduzca RAM.

El apartado **Steam (experimental)** ofrece ahora dos botones:

- **Abrir Steam y acceder a mi biblioteca**: ejecución original sin flags.
- **Probar Steam sin aceleración GPU de CEF**: agrega solo
  `-cef-disable-gpu -cef-disable-gpu-compositing` al ejecutar Steam.exe.

Estos flags buscan comprobar la compatibilidad gráfica del cliente web;
pueden aumentar CPU y empeorar la fluidez. No eliminan WebHelper, no suprimen
autenticación, no alteran el instalador, ni cambian datos de usuario.
No utilizamos `-no-cef-sandbox`, `-cef-single-process` ni flags que
deshabiliten medidas de aislamiento.

Para una comparación controlada, usa **la misma build Benchmark**
en los dos intentos, después de asegurarte de que Steam NO esté
actualizando ni queden procesos Wine/Steam de sesiones anteriores.

Captura el modo normal:
```powershell
.\scripts\measure-steam-memory.ps1 -Tag benchmark -Seconds 180
```
Inicia Steam con el botón normal.

Reabre AndroidPC tras terminar la sesión y captura el modo CEF sin GPU:
```powershell
.\scripts\measure-steam-memory.ps1 -Tag cefsoftware -Seconds 180
```
Inicia Steam con el botón experimental.

Comparación (ambos modos de la misma build):
```powershell
.\scripts\compare-steam-memory.ps1 -BaselineTag benchmark -CandidateTag cefsoftware
```

La prueba A/B compara memoria y supervivencia, pero también hay que anotar
si Steam dibuja el login, muestra la biblioteca o queda negro.
Los scripts usan RSS (páginas compartidas incluidas); no suponer que
el valor sumado es la RAM exclusiva. Para cerrar el diagnóstico, consultar
`adb shell dumpsys activity exit-info com.harvey.androidpc.debug`.

## Volver a Debug

Es seguro volver al APK Debug con la misma firma y versión:

```powershell
& "C:\platform-tools\adb.exe" install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

No mezclar `benchmark` con la variante Release publicada. Dejar el
PR en borrador hasta compilar en Android Studio/Gradle y validar el
resultado en el Galaxy A50.

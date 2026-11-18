# AndroidPC 0.8.0-rc2 — arranque inicial de Wine y ratón más fluido

**Estado:** código implementado en rama de pruebas; NO declarado estable para producción hasta validación local y Play Internal Testing.
**Aplicación única:** `com.harvey.androidpc` con Steam Lite integrado, `versionCode = 18`.

## 1. Preparación inicial (sin escritorio previo)

`EnginesViewModel.configureRuntimeAutomatically()` ahora ordena:

1. Descargar/verificar RootFS, PRoot, Wine/Box64 y dependencias.
2. Preparar dependencias con APT, como antes.
3. Cuando todos los componentes necesarios ya están presentes, iniciar temporalmente Xvfb (960x540), ejecutar `WineManager.createPrefix("winlator")` y guardar la finalización de `wineboot -i`.
4. Detener Xvfb y permitir jugar. El escritorio Wine de prueba no se abre.
5. Descargar motores gráficos recomendados opcionales y aplicar las DLL de DXVK/VKD3D al prefijo antes del primer juego, si este sigue inactivo.

Si el prefijo compartido ya tiene `drive_c` y `.wine-backend = x64`, se reutiliza sin repetir `wineboot`. Si hay un backend distinto, **no se elimina `drive_c`** y se informa del conflicto. Si hay una sesión Xvfb activa, se evita interferir con ella y se aplaza la preparación. El tiempo de la operación se anota como `[WARMUP] wineboot inicial completado en N ms`.

**Límite de la mejora:** aunque `wineboot` se haga antes, al abrir un juego todavía hay que lanzar Xvfb, Wine/Box64, cargar las DLL del juego y compilar shaders específicos cuando corresponda. No se garantiza arranque instantáneo.

## 2. Ratón y controles

- `X11Input.moveRel` deja de escribir directamente al socket desde el hilo táctil: envía deltas mediante un trabajador dedicado con acumulación acotada. No crea una tarea por cada evento.
- `PointerDeltaAccumulator` conserva fracciones de píxel hasta sumar el siguiente movimiento entero. Se reinicia entre gestos.
- Los dos renderizadores táctiles (`XSurfaceView` y `GLXSurfaceView`) usan esta acumulación.
- Los joysticks y touchpads de Clásico, Carbón, Neón y Bandas (compartido por Consola/Arcade/Cine) también la usan.
- Los toques sin movimiento siguen siendo clics, y las pulsaciones de botones/teclas conservan su ruta actual.
- Los controles Carbon/Neon/Bandas dejan de bloquear la corrutina del gesto durante el intervalo de clic (`delay(30)` en vez de `Thread.sleep(30)`).
- Se retiran mensajes de logcat por cada movimiento absoluto.
- El trabajador de movimiento se cierra con la sesión X11; un error inesperado limpia el estado pendiente.

**Límite:** el movimiento absoluto del cursor sigue usando `XWarpPointer` sincronizado; no se ha reescrito el protocolo de entrada ni se prometen mejoras universales de FPS.

## 3. Verificaciones en Windows PowerShell

Desde la nueva rama (no fusionar directamente a `main`):

```powershell
git fetch origin
git switch --track origin/feature/androidpc-wine-warmup-pointer-081

# Verificar Kotlin / JUnit en local, sin gastar GitHub Actions:
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon

# Usar el artifact Rust ARM64 ya verificado; no descargues bibliotecas desconocidas:
.\scripts\build-androidpc-unified-release.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

El script genera el AAB `app/build/outputs/bundle/release/app-release.aab` siempre que exista una clave de carga válida. Comprobar que `versionCode=18` sea superior al último valor **realmente registrado** en Play Console. El APK Debug usa `com.harvey.androidpc.debug` y no comparte automáticamente los datos con la versión Play.

## 4. Pruebas que deben pasar antes de producción

- [ ] Instalación limpia en dispositivo o perfil de pruebas: descargar los componentes y observar explícitamente `[WARMUP]` o el aviso de prefijo ya preparado.
- [ ] Primera partida: no requiere abrir manualmente «Wine (escritorio de prueba)».
- [ ] Segunda partida y reinicio de la app: no vuelve a ejecutar `wineboot -i` si el prefijo es válido.
- [ ] Abrir un juego de Steam Lite registrado y verificado, y un EXE de Windows importado (sin modificar ni borrar juegos).
- [ ] Probar los dos renderizadores, los siete estilos, touchpad y joysticks, clics cortos, arrastre, cambios rápidos de dirección, botones simultáneos y foco.
- [ ] Interrumpir una instalación/reiniciar en condiciones controladas: debe reanudar/reintentar sin eliminar el prefijo anterior.
- [ ] Comprobar mensajes de errores, ANR, cierres inesperados, instalación de DLL y tiempos antes/después en un mismo dispositivo.
- [ ] En Play Internal Testing, actualizar desde la versión pública **sin desinstalar** y comprobar datos, biblioteca, controles y Steam Guard.
- [ ] Revisar advertencias de Android SDK, 16 KB y la política de privacidad, anuncios y Data Safety de la compilación real.
- [ ] Resolver la situación contractual de Steam Lite con Valve (ticket `HT-HFDF-M9JW-5VRY`); compilar no equivale a obtener autorización.

No se ha ejecutado todavía una compilación Android completa de esta rama ni pruebas de dispositivo reales.

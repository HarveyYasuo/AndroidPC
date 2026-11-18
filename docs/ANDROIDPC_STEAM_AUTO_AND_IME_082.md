# AndroidPC 0.8.0-rc3 — Steam Lite guiado, IME Android y Wine

**Rama:** `feature/androidpc-quick-steam-launch-082`  
**App:** `com.harvey.androidpc` (la misma app de producción); `versionCode=19`, `versionName=0.8.0-rc3`.  
**Estado:** CANDIDATA DE PRUEBAS. Sin validación completa de Gradle/Android físico.

## Mejoras

1. **Wine:** cuando el prefijo compartido tiene un `drive_c` y un marcador backend x64, se evita repetir la rutina de creación del prefijo. Los prefijos personalizados o de servicio siguen sus propios pasos. La comprobación del arranque alternativo sin PRoot se realiza durante la preparación de runtime y el resultado se guarda con huella de los binarios y versiones; una actualización cambia la huella y obliga a comprobar de nuevo. La ruta con PRoot se conserva como alternativa. No se garantiza arranque instantáneo: Xvfb, Wine/Box64, librerías del juego y shaders pueden necesitar tiempo por sesión.

2. **Steam Lite:** nueva opción principal «Descargar automáticamente». Tras elegir un juego y el idioma, consulta requisitos de almacenamiento, obtiene depots PICS, propone los candidatos Windows x64 y muestra sus identificadores y tamaño orientativo para aprobación explícita. Tras confirmar, usa los **mismos mecanismos Rust**: planificación por depot, autorización de Steam, manifiesto, descarga y SHA-1, recibo verificado, ensamblado y registro en biblioteca. No descarga juegos sin titularidad/autorización comprobada por el servicio. **Una recomendación de metadatos no demuestra integridad de dependencias ni compatibilidad del ejecutable**; ante selecciones dudosas, el proceso falla y puede revisarse manualmente. La ruta manual previa sigue accesible mediante «Instalación manual y herramientas avanzadas».

3. **Teclado Android para Wine:** botón de teclado en la barra superior de la pantalla de partida, en cualquiera de los siete estilos de controles. Abre un campo enfocable para usar el teclado de Android; el usuario selecciona previamente el cuadro de texto dentro del juego y pulsa «Enviar a Wine». Las teclas Enter, Retroceso y Tab se pueden enviar por separado. Se utiliza el mapa de teclado X11 para respetar Shift y mayúsculas; los caracteres no disponibles se notifican, sin suponer que Unicode completo está soportado. El texto no se graba deliberadamente en los logs de AndroidPC ni se persiste como preferencia.

## Compilación (PowerShell)

```powershell
git fetch origin
git switch --track origin/feature/androidpc-quick-steam-launch-082

# Ensayo rápido sin consumir minutos de GitHub Actions:
.\gradlew.bat :app:compileDebugKotlin :app:compileReleaseKotlin :app:testDebugUnitTest --no-daemon

# Preparar AAB único firmado con Steam Lite:
.\scripts\build-androidpc-unified-release.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

Si la rama ya existe, ejecuta `git switch feature/androidpc-quick-steam-launch-082` y `git pull --ff-only origin feature/androidpc-quick-steam-launch-082`. Usa el artifact Rust verificado que corresponde al código de Steam Lite, sin cambiar ni extraer los binarios nativos arbitrariamente. El nuevo archivo AAB queda en `app/build/outputs/bundle/release/app-release.aab`.

## Pruebas antes de producción

- [ ] Compilación **Debug/Release** sin errores; pruebas Kotlin; archivos nativos completos.
- [ ] Teclado IME aparece en landscape, sin cubrir los botones; escribir `Harvey 2026`, números y puntuación, confirmar Enter/Retroceso/Tab; probar táctil y teclado Android físico si existe.
- [ ] Seleccionar en el juego un cuadro de entrada antes de abrir el diálogo. Confirmar foco correcto de Wine, incluyendo reinicio y dos estilos de controles distintos.
- [ ] Reportar si ñ/acentos no se encuentran en el mapa X11; no insertar caracteres incorrectos en su lugar.
- [ ] Steam Lite: autorización QR/Steam Guard; seleccionar juego; confirmar depots; descargar y verificar; registrar; probar cancelación, reanudación con recibos, reinicio de la app y falta de espacio.
- [ ] Juego real lanzado dos veces: comparar tiempo de Xvfb, Wine y ejecución antes/después; confirmar no tocar prefijos de otros juegos y preferir fallback PRoot si modo rápido falla.
- [ ] Probar actualización con Play Internal Testing **sin desinstalar**; conservar biblioteca, claves y datos.
- [ ] Confirmar política de privacidad/AdMob/Data Safety, AAB y soporte 16KB en la compilación real.
- [ ] Revisar la cuestión contractual pendiente con Valve (ticket HT-HFDF-M9JW-5VRY). La falta de respuesta no supone consentimiento ni autorización.

No se han lanzado workflows GitHub Actions ni se ha publicado a Play Console.

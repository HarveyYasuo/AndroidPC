# Steam Lite 0.7.0 — sugerencias de depots, biblioteca local y diagnóstico PE

## Alcance real

Esta fase **no inicia juegos Windows**, no instala Wine ni Box64, no modifica
el estado de Steam Guard y no sustituye la resolución completa de dependencias
de Steam. Se apoya en las fases 0.6.8 (descarga íntegra de un depot) y 0.6.9
(copia de instalación comprobada). Los 62 archivos del depot 3165681 de
Avakin Life permanecen en su ubicación original.

### 1. Propuesta de depots a partir de PICS

La sugerencia se calcula **en Rust** únicamente sobre el último PICS público
exitoso, asociado a la cuenta y a su autorización vigente. La UI permite
preferencia de idioma español (`es`) o inglés (`en`) para Windows x64.

- Incluye candidatos Windows/universales cuyo atributo `osarch` esté vacío
  o indique 64, x64, amd64 o x86_64.
- Excluye depots con arquitectura de 32 bits, desconocida o con idioma
  específico distinto al solicitado.
- Incluye depots sin restricción de idioma (contenido general).
- **Falla sin selección** si PICS está truncado, si el resultado supera
  12 candidatos o si no hay candidatos.
- No aplica automáticamente la propuesta: hay un segundo botón para
  **marcar las casillas**, sin descargar ni copiar.
- Los depots aplicables pueden depender de DLC, betas, ramas, idiomas,
  plataforma real, contenido compartido y restricciones no representadas
  por esos campos. Por eso es un **filtro de candidatos**, no un cálculo
  demostrado de todo lo necesario para ejecutar el juego.

### 2. Registro de instalaciones sin duplicar archivos

La copia final queda en
`files/steam-lite-installations/<AppID>/public-windows`.

El índice JSON `.steam-lite-install-record.json` almacena AppID,
DepotID/ManifestID como texto, cantidad de archivos, bytes y cabeceras PE
observadas. Se guarda de forma atómica y sin reemplazo. El listado de
biblioteca local se marca siempre **`recorded_unverified`** hasta revalidar
el contenido, para no confundir registros históricos con archivos íntegros.

Si ya existe una copia ensamblada por 0.6.9, al volver a
**Verificar instalación de depots, sin copiar**, el motor:

1. Revalida contra el manifiesto autorizado los comprobantes y depots.
2. Comprueba SHA-1 y tamaños de los archivos finales de la copia existente.
3. Rechaza archivos adicionales, ausentes, modificados, enlaces simbólicos
   y conflictos con la ruta reservada de metadatos.
4. Publica solamente el registro pequeño y emite `existing_verified`.

**No vuelve a reservar ni copiar los 345.800.173 bytes de Avakin Life**.
Si cambia el manifiesto o la copia, se detiene sin sobrescribir datos.

Para una copia *nueva*, se genera el registro en staging antes de publicar
atómicamente todo el directorio. La copia sigue siendo opcional y requiere
autorización independiente.

### 3. Diagnóstico PE de solo lectura

El analizador lee únicamente hasta 4 KiB de desplazamiento PE más una
cabecera pequeña para identificar `MZ` / `PE\0\0`, CPU x86, x86_64,
arm64 u otra, y PE32/PE32+. Presenta hasta 16 ejecutables `.exe`,
indicando si se truncó la lista. **No ejecuta ni carga el ejecutable**.

No verifica bibliotecas importadas, Vulkan/DirectX, drivers, DRM,
anti-cheat, Steamworks, compatibilidad real con Wine/Box64, memoria
requerida ni rendimiento. Un `.exe` x64 es un requisito potencial para un
entorno x64 en ARM64, no una garantía de funcionamiento.

## Validación

- `cargo fmt --check` y `cargo test`.
- Build Rust Android ARM64 (API26), nuevos JNI
  `nativeDepotRecommendation`, `nativeInstallationCatalog`.
- Compilación Kotlin/Compose con Android SDK 37 cuando esté disponible.
- Pruebas: filtros x64/idioma con exclusiones, PICS truncado,
  registro inmutable, clasificador PE sintético, reconocimiento de copia
  antigua sin duplicación y detección de modificaciones.
- La validación en el Galaxy A50 **no** puede darse por hecha desde CI.

## Prueba mínima en Galaxy A50

1. Actualiza con un artefacto ARM64 **0.7.0 de la rama 0.7.0** y APK
   compilado desde la misma rama, con la firma Debug anterior. No desinstales.
2. Inicia Steam Guard si hace falta, selecciona Avakin Life y consulta PICS.
   Pulsa **Proponer depots Windows x64**, revisa los candidatos y solo
   después **Aplicar sugerencia a casillas (sin descargar)** si corresponde.
3. Para la primera prueba de registro, marca únicamente depot 3165681,
   cuya copia ya existe. Pulsa **Verificar instalación de 1 depot, sin copiar**.
4. Resultado esperado, *si el manifiesto no cambió*:
   `existing_verified`, 62 archivos, 345.800.173 bytes y registro de
   biblioteca local. No debe iniciar ninguna descarga ni una copia nueva.
5. Revisa los `.exe` identificados (si los hay) y sus formatos.
   No uses Wine/Box64 desde esta fase.

## Compilación manual tras CI exitoso

El ZIP `steam-lite-arm64-v0.7.0` contiene solo `libsteam_lite.so`, no
el APK. Necesitas Android SDK 37 y una firma Debug compatible para preservar
Keystore.

```powershell
git fetch origin
git switch feature/steam-lite-installation-readiness-070
git pull --ff-only
.\scripts\install-steam-lite-artifact.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.0.zip" -BuildDebug
C:\platform-tools\adb.exe install -r ".\app\build\outputs\apk\debug\app-debug.apk"
```

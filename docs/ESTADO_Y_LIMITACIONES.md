# PC Runtime para Android — Estado, qué funciona y limitaciones

> Documento de cierre de la investigación de ejecución (Wine/box64/DXVK) sobre
> el dispositivo de pruebas: **Samsung Galaxy A50 (Exynos 9610, Mali‑G72,
> ARMv8.0 sin LSE)**.
> Fecha: 2026-09-16.

---

## 1. Resumen ejecutivo

**Ya se ejecuta un juego real de Windows, con imagen en pantalla.** Se verificó
con **60 Seconds** (juego **Unity 32 bits**, D3D11): arranca, muestra su intro y
llega a su **menú principal** (`NEW GAME / CONTINUE`) en el teléfono.

Cadena completa funcionando:

```
PRoot → box64 (Winlator) → Wine x86_64/x86 (Winlator) → DXVK → Xvfb
      → framebuffer mmap → SurfaceView (Android)
```

Lo que **antes** fallaba (`SIGSEGV`, `SIGILL`, `c0000135`, pantalla negra) se
resolvió adaptando el runtime al modelo real de Winlator y corrigiendo el
pipeline de presentación. Ver secciones 3–4.

---

## 2. Qué se implementó y **funciona**

### 2.1 Servidor X embebido + salida gráfica (objetivo original)
- `data/display/DisplayConfig.kt` — resolución/display del framebuffer.
- `data/display/FrameBuffer.kt` — lector del framebuffer de Xvfb (`-fbdir`);
  **corrige el offset de la cabecera XWD** y hace lectura fresca por frame.
- `data/display/XServerManager.kt` — arranca/para **Xvfb dentro del RootFS
  (bajo PRoot)**, publica el framebuffer con `-fbdir`, espera el socket
  `.X11-unix/X0` y limpia procesos huérfanos.
- `data/display/XServerState.kt` — estado del servidor.
- `ui/display/GameDisplay.kt` — `SurfaceView` que pinta el framebuffer.
- `ui/display/GameSessionScreen.kt` — pantalla completa con vídeo, registro en
  vivo y minimizar/restaurar.

### 2.2 Gestor de componentes (`data/runtime/`)
- **Catálogo** (`RuntimeKitCatalog`) con descarga, **verificación SHA‑256** y
  orden de instalación: `ROOTFS → PRoot → Box64 (Winlator) → Winlator rootfs+Wine`.
- **Extractores**: `tar.gz`, `tar.zst` (tzst), `.deb` (`ar → data.tar.zst/xz →
  tar`) y `.tar`.
- **Ajustes automáticos**: `PT_INTERP` del box64 de Winlator, bits `+x`,
  recreación del prefijo al cambiar de backend, `wineboot` con timeout.

### 2.3 Ejecución de juegos (`WineManager`)
- Stack **Winlator**: `box64` + Wine de Winlator + **DXVK**.
- **Escritorio virtual de Wine** (`explorer /desktop=shell,1280x720`) para
  estabilizar el swapchain en Xvfb.
- **Detección y saneado** de DLLs de sistema de arquitectura equivocada en
  repacks (VC++/UCRT en 32 bits junto a un exe x86_64).
- Diagnóstico de PE (`PeImports.kt`, `PeExports.kt`).

### 2.4 Resto de la app
- Biblioteca/escaneo de `.exe` (SAF), perfiles, overlays DXVK/VKD3D, telemetría
  opcional, plugins, editor de controles, botón **“Probar Wine”**.

---

## 3. Causas raíz encontradas y **soluciones aplicadas**

### 3.1 Wine no encontraba sus rutas compiladas
El Wine de Winlator tiene rutas **absolutas compiladas** a
`/data/data/com.winlator/files/rootfs/…`. En nuestro PRoot el rootfs está en
otra ruta → `could not load kernel32.dll` / `SIGSEGV`.

**Solución (fiel a Winlator):**
- `prootBase` monta nuestro rootfs en `/data/data/com.winlator/files/rootfs`
  (y el prefijo en `…/home/xuser/.wine`).
- Entorno idéntico al de Winlator (`envFor`): `HOME`, `WINEPREFIX=…/home/xuser/.wine`,
  `TMPDIR/TMP/TEMP=…/tmp`, `PATH=…/opt/wine/bin:…/usr/local/bin:…/usr/bin`,
  `BOX64_LD_LIBRARY_PATH`, `ANDROID_SYSVSHM_SERVER`, `USER=xuser`.

### 3.2 `wineboot` eterno por juego
Se usa **un prefijo compartido** para todas las apps (`prefixes/winlator`,
`RuntimeResolver.SHARED_PREFIX_NAME`), con migración automática del antiguo
`wine-test` (`migrateLegacyPrefix`) y `wineboot` acotado por timeout.

### 3.3 Juegos de 32 bits: `c0000135` en `kernel32.dll`
El `syswow64` del prefijo estaba vacío; el `wineboot` no completó su fase 32.

**Solución:** `ensureSyswow64()` copia las DLL de `opt/wine/lib/wine/i386-windows`
(737) al `drive_c/windows/syswow64`. **60 Seconds pasó de `c0000135` a arrancar.**

### 3.4 `c0000135` al abrir `/game/…`
Wine convierte la ruta unix a DOS usando las unidades; `z:` apuntaba al rootfs
compilado de Winlator y **no había unidad para `/`**, así que `/game/…` no se
podía resolver.

**Solución:** `ensureDosDevices()` repunta **`z: → /`** (contenido equivalente en
PRoot). **El juego cargó.**

### 3.5 Repacks con DLL de sistema de 32 bits
Carpetas que traen `MSVCP140.dll`/`VCRUNTIME140.dll`/`api-ms-win-crt-*` **i386**
junto a un exe **x86_64** → Wine no puede mapearlas (`c0000135`).

**Solución:** `disableWrongArchRedistDlls()` las renombra a `.wrong-arch` (solo
redistribuibles, nunca DLL del juego) y `REDIST_BUILTIN_OVERRIDES` fuerza
`msvcp140/vcruntime140/ucrtbase…=builtin`.

### 3.6 DXVK no se aplicaba
`d3d11.dll`/`dxgi.dll` cargaban como **wined3d builtin**. El marcador
`.overlays-installed` era un valor fijo (`"done"`) y no re‑copiaba, y los
overrides `d3d11=native` solo se añadían si el perfil lo indicaba.

**Solución:** marcador con **versiones** (`dxvk=…;vkd3d=…`) y overrides
`DXVK_OVERRIDES` forzados cuando DXVK está instalado. Ahora:
```
DXVK: v2.6.2
Loaded C:\windows\system32\d3d11.dll : native
```

### 3.7 Pantalla en negro (varios bugs encadenados)
1. **Offset de cabecera:** `Xvfb_screen0` lleva una **cabecera XWD** (`header_size
   =0xA0`, `file_version=7`, `format=2`, `depth=24`); los píxeles ocupan los
   últimos `frameBytes` (`len − frame = 3232`). Se mapeaba desde 0.
2. **mmap obsoleto:** el mapeo del fichero no reflejaba las escrituras de Xvfb →
   firma constante y bitmap negro. Se pasa a **lectura fresca** por frame.
3. **`signature()` rota:** creaba el `IntBuffer` desde la posición actual del
   buffer (al final tras `readInto`) → vista vacía. Se rebobina; además se pinta
   **cada frame** (sin heurística de “sin cambios”).
4. **Fondos opacos tapaban el vídeo:** el `SurfaceView` va **detrás** de la
   ventana; el `background(Color.Black)` de Compose lo cubría. Se quitaron los
   fondos opacos de la pantalla de sesión.
5. **Canvas:** `lockHardwareCanvas()` mostraba negro con el bitmap reutilizado;
   se usa **`lockCanvas()`** (software), sin filtro de reescalado.

### 3.8 Ruido de logs
`BOX64_DLSYM_ERROR=0`, `BOX64_LOG=0`; se retiraron los diagnósticos pesados
(`PREFLIGHT`, `NETTEST`, `+loaddll`, volcados `[IMPORT]/[WOW64]/[DOSDEV]`).

---

## 4. Qué se **probó** y resultado (histórico)

| Camino | Resultado |
|---|---|
| Wine 9 de Ubuntu (apt) | box64 rechaza el ELF; Wine arm64 por error de apt. Descartado. |
| WineHQ 11.1 x86_64 + box64 (kit y `main`) | `SIGSEGV` en `ntdll` (`signal 11`). |
| Hangover (Wine arm64 + wowbox64) | 32 bits: arranca, crea prefijo; se queda en COM/RPC y `load_64bit_module`. |
| FEX‑Emu 2609 (armv8.0) | `SIGILL` (`signal 4`): la CPU no soporta LSE. |
| Winlator box64 + Wine de Winlator | **Vía válida.** Con los ajustes de las secciones 3.1–3.8, un juego real arranca y se ve. |

---

## 5. Configuración final del catálogo

`RuntimeKitCatalog.plan()` = [ `ROOTFS`, `PROOT`, `BOX64_WINLATOR`, `WL_ROOTFS` ]
(~100 MB).

- `ROOTFS` — Ubuntu 24.04 arm64 base.
- `PROOT` — PRoot de Termux (bundle con loader y libs bionic).
- `BOX64_WINLATOR` — box64 v0.4.4 de Winlator (`PT_INTERP` parcheado).
- `WL_ROOTFS` — rootfs+Wine de Winlator (Wine en `/opt/wine`).

**Motores** (Gestionados aparte, `EngineCatalog`): **DXVK** 2.6.2 / 3.0.2 y
**VKD3D‑Proton** 3.0.1 / 2.14.1.

`setupRootFS` (**Preparar RootFS**) instala libs nativas arm64 (X11/GL/EGL/
Vulkan/Mesa, Xvfb) y las libs **x86_64** que necesita Wine.

---

## 6. Limitaciones actuales (no bloquean lo logrado)

1. **Rendimiento:** el A50 (Exynos 9610) emula x86 con box64 y traduce D3D11 con
   DXVK; es exigente. El **primer arranque** compila shaders de DXVK (lento);
   luego usa la caché de estado.
2. **DOOM64 (64 bits) — crash de red:** cae en una función interna de
   `iphlpapi.dll` (`+0xbc2f`) durante la inicialización online. Se **reprodujo
   con el builtin `wine ipconfig /all`** (sin el juego) y **también con
   `BOX64_DYNAREC=0`** (intérprete) → no es el dynarec; es un bug de Wine/box64
   en la enumeración de interfaces (NSI/`nsiproxy`). No se puede parchear desde
   el código de la app.
3. **Audio:** `dsound`/`mmdevapi` reportan clases COM no registradas
   (`MMDeviceEnumerator`) — en desarrollo.
4. **Entrada táctil** (XTEST) y audio ALSA→AAudio — pendientes.

---

## 6.1 Auditoría del pipeline de presentación (framebuffer → SurfaceView)

Se auditó el camino `Xvfb (-fbdir) → lectura → SurfaceView` buscando reducir el
coste por frame **sin tocar** Wine, Box64, DXVK, PRoot ni Xvfb.

**Copias de CPU por frame en el renderer software (actual):** 3 — (1) `readFully`
a `scratch`, (2) swap R↔B, (3) `copyPixelsFromBuffer` al `Bitmap`; el
`drawBitmap` final lo compone el canvas (CPU) y la GPU compone el Surface.

**Alternativa evaluada:** renderer GLES (`ui/display/GLXSurfaceView.kt`) que lee
el framebuffer a un `ByteBuffer` directo (sin swap ni `Bitmap`) y lo sube como
textura, con el swap R↔B en el shader. Se probó `glTexSubImage2D` (textura
asignada una vez) para evitar el coste de `glTexImage2D` por frame.

**Medición @1280×648 (3.32 MB/frame, A50 / Exynos 9610):**

| Renderer | read | draw | total |
|---|---|---|---|
| Software (actual) | ≈6.3–6.7 ms | ≈9.2–9.7 ms | **≈15.8 ms** |
| GLES (`glTexSubImage2D`) | ≈2.2 ms | ≈13.5–14.0 ms | **≈15.8 ms** |

**Conclusión:** la lectura directa ahorra ~4 ms, pero la subida de la textura a
la GPU (Mali) cuesta ~4 ms más (≈244 MB/s efectivos), **cancelando la ganancia**.
No hay mejora neta demostrable ⇒ **se mantiene el renderer software**. El de
GLES queda aislado y seleccionable en Ajustes → Rendimiento → *Renderer GLES
(experimental)*, con el software como valor por defecto.

**Descartado (y por qué):** migrar a Wayland/reemplazar Xvfb no aporta en
Android (SurfaceFlinger no es compositor Wayland; el Vulkan de Android sólo
expone `VK_KHR_android_surface`) y añadiría reescritura. `mmap` del framebuffer
no es *zero-copy*. Regla aplicada: **compatibilidad y estabilidad > modernidad**;
sólo se implementa lo que demuestre ganancia.

---

## 7. Archivos clave añadidos/modificados

- `data/display/*` — `DisplayConfig`, `FrameBuffer` (offset XWD + lectura
  fresca), `XServerManager`, `XServerState`.
- `ui/display/*` — `GameDisplay` (canvas software, sin fondos opacos),
  `GLXSurfaceView` (renderer GLES experimental, ver §6.1), `GameSessionScreen`.
- `data/repo/SettingsRepository.kt` / `ui/settings/*` — opción `glesRenderer`
  (Ajustes → Rendimiento), por defecto software.
- `data/runtime/*` — `RuntimeKitRelease`, `RuntimeKitInstaller`, `RuntimeResolver`
  (prefijo compartido, `WINLATOR_ROOT/PREFIX/HOME`), `WineManager`
  (bind Winlator, entorno, `ensureSyswow64`, `ensureDosDevices`,
  `disableWrongArchRedistDlls`, DXVK forzado, desktop virtual), `WineRunner`,
  `RuntimeLog`, `PeImports`, `PeExports`.
- `gradle/libs.versions.toml`, `app/build.gradle.kts` (dependencia **xz**).

---

## 8. Recomendaciones

1. **Para jugar en este dispositivo:** usar juegos **ligeros** y esperar el
   primer arranque (compilación de shaders). Bajar la resolución de pantalla
   (p. ej. 960x540) mejora el FPS.
2. **No** reintroducir WineHQ vanilla ni FEX en este SoC (ARMv8.0 sin LSE).
3. Para 64‑bit con red (caso DOOM64), hace falta arreglar/actualizar el Wine o
   el box64 de Winlator (bug de `iphlpapi`).
4. Próximos pasos no bloqueados: entrada táctil (XTEST), audio (ALSA→AAudio),
   y resolución configurable por perfil.

---

## 9. Conexión ADB inalámbrica y camino a `targetSdk 35` (2026)

Con el objetivo de publicar en Play (exigencia `targetSdk 35`), se intentó
ejecutar el runtime **como usuario `shell` vía ADB inalámbrico** (modelo
Shizuku), ya que Android 10+ (`targetSdk >= 29`) bloquea `execve`/`mmap(PROT_EXEC)`
de ficheros del directorio de datos (dominio SELinux `untrusted_app_29`).

**Implementado y funcionando:**
- Conexión ADB inalámbrica **integrada** (librería `libadb-android` + `conscrypt`
  + `bcpkix`): emparejamiento (código), conexión directa por puerto, reconexión
  automática, descubrimiento mDNS propio (`NsdManager`) y **notificación** con
  campo de código que **aparece sola** al abrir "Vincular con código"
  (servicio mDNS `_adb-tls-pairing`).
- Indicador **verde "ADB"** en la barra superior y tarjeta de Juegos "viva".
- **Servicio en primer plano** (`KeepAliveService`) para que el ahorro de batería
  de Samsung no mate la app, y **ANR** del receptor corregido.
- Materialización del runtime en `/data/local/tmp/pcruntime` como `shell`
  (`ShellRuntime` + `cp -a` en segundo plano) y **cadena verificada**:
  ```
  proot → box64 → wine --version   →   wine-10.10
  ```

**Bloqueo encontrado (definitivo para esta vía):**
- **`wineserver: bind: Permission denied`** bajo PRoot + `shell`. El directorio
  es `0777`; el error lo genera la reescritura del `sockaddr_un` de PRoot
  (`translate_socketcall_enter`). Redirigiendo el socket a `/tmp` el `bind`
  pasa, pero entonces Wine no encuentra el socket en su ruta **compilada**
  (`/data/data/com.winlator/files/rootfs/tmp/.wine-0`).
- Winlator evita esto porque ejecuta el invitado **sin PRoot** (box64+wine
  nativos con el rootfs en su ruta compilada), y su Wine no es relocalizable
  sin recompilar.

**Coste de la solución:** recompilar el **PRoot de Termux** desde fuente (NDK)
corrigiendo el manejo de sockets en `bind()`, o usar un Wine relocalizable sin
PRoot. Ambos son proyectos grandes.

**Decisión:** mantener **`targetSdk 28`** (como Winlator 11.2) y distribuir por
APK/tiendas alternativas. La app es plenamente funcional en Android 15/16
(edge-to-edge manual), solo no cumple la política de `targetSdk 35` de Play,
que es **incompatible** con ejecutar Wine bajo el dominio de la app.

# Publicación en Google Play — AndroidPC

Guía completa: **ficha de tienda lista para copiar/pegar** y **pasos en Play Console**.
Todo lo de abajo está pensado para subirlo tal cual.

---

## 0. Datos técnicos del build

| Campo | Valor |
|---|---|
| Nombre visible | **AndroidPC** |
| `applicationId` | `com.harvey.androidpc` |
| `versionName` | `0.2.1` |
| `versionCode` | `3` (subir +1 en cada entrega) |
| `minSdk` / `targetSdk` | 26 / 36 |
| ABI | **arm64-v8a** (fijado con `ndk.abiFilters`; el runtime es arm64) |
| Alineación nativa | **16 KB** verificada con `scripts\check-elf-pages.ps1` |
| Aviso 16 KB de Play | Persistente: es por **toolchain** (clang 8/9) en 5 `.so` de audio, no por alineación → ver §16 KB |
| Permisos | `INTERNET`, `ACCESS_NETWORK_STATE`, `VIBRATE` |
| Firma | Keystore `keyOG` (upload key) — `keystore.properties` |
| AAB | `app/build/outputs/bundle/release/app-release.aab` |

---

## 1. Ficha de la tienda (textos)

### Nombre de la app (máx. 30)
```
AndroidPC: juegos de PC
```

### Descripción corta (máx. 80)
```
Ejecuta tus juegos .exe de Windows en Android con Wine, Box64 y DXVK. Sin anuncios.
```

### Descripción completa (máx. 4000)
```
AndroidPC te permite ejecutar tus propios juegos de Windows (.exe) en tu teléfono Android.
Es un entorno compatible con la pila de código abierto tipo Winlator: PRoot + Box64 + Wine,
gráficos con DXVK/VKD3D (Vulkan) y un servidor gráfico X embebido (Xvfb).

IMPORTANTE
• AndroidPC NO incluye ningún juego. Debes aportar tus propios archivos (.exe) que poseas legalmente.
• La primera vez, la app descarga los componentes del motor (rootfs, PRoot, Wine, Box64, DXVK/VKD3D)
  desde servidores públicos. Necesitas conexión a internet y ~2 GB libres.
• Requiere un dispositivo con procesador arm64 (la mayoría de móviles actuales).

CARACTERÍSTICAS
• Ejecuta juegos de PC x86/x64 mediante Box64 + Wine.
• Gráficos por GPU con DXVK/VKD3D (Vulkan), HUD de FPS y límite de FPS configurable.
• Controles virtuales en pantalla: cruceta, joysticks y botones, con dos estilos (clásico y mate),
  editor de mapeos y sensibilidad de cámara ajustable.
• Resolución/pantalla adaptable con letterbox automático.
• Audio integrado (PulseAudio → AAudio).
• Grabadora de pantalla opcional (MP4).
• Gestor de mods con copia de seguridad y restauración.
• Traductor de títulos (alias) y asistente de IA opcional (con tu propia clave).
• App recomendada: biblioteca de juegos para PC (para descubrir tus títulos).

PRIVACIDAD
• Sin anuncios. Sin cuentas. Sin telemetría.
• No se recopilan ni comparten datos personales.

AVISO LEGAL
Utiliza únicamente juegos que poseas legalmente. AndroidPC no proporciona, aloja ni distribuye juegos
ni contenido con derechos de autor. Las marcas y nombres citados pertenecen a sus respectivos dueños.
```

### Novedades (What's new) — 0.2.1
```
Compatibilidad con dispositivos de 16 KB (librerías nativas alineadas).
Actualización obligatoria desde Google Play.
Correcciones para Android 15/16 (edge-to-edge y pantallas grandes).
Limpieza interna (lint sin errores), solo arm64 y minSdk 26.
```

### Reparaciones aplicadas (avisos de Play)
- **16 KB (alineación)**: los `.so` prebuilt tenían `p_align=0x1000`; se re-alinearon a
  `0x4000` (relleno + corrección de offsets de program/section headers). Se eliminó
  **conscrypt** (sin uso) y se fijó **arm64-v8a**.
  **Verificado (2026-09-25)** con `scripts\check-elf-pages.ps1` sobre el **AAB 0.2.4**: los
  20 `.so` de `base/lib/arm64-v8a/` cumplen `p_align >= 0x4000` y
  `p_offset ≡ p_vaddr (mod 0x4000)` → **0 incorrectos**.
- **16 KB (aviso que persiste en Play)**: Play sigue listando librerías, pero el motivo **no
  es la alineación** (está correcta) sino el **toolchain** con el que se compilaron, que es
  justo lo que dice su mensaje ("versión anterior del NDK"):

  | `.so` | clang grabado en el ELF | Estado |
  |---|---|---|
  | `libltdl`, `libpulse`, `libpulseaudio`, `libpulsecommon-13.0`, `libpulsecore-13.0`, `libsndfile` | **9.0.9** (NDK ~r21) | **pendiente**: reconstruir con NDK r28+ |
  | `libzstd-jni` | 8.0.2 (NDK ~r20) | **resuelto**: subido a `1.5.7-20` (clang 21) |
  | `libopus`, `libvorbis*`, `libc++_shared`, `libproot`, `libbox64`, `libxvfb` | 18.0.x / 21.0 | OK (Play no los señala) |

  Comprobar el toolchain de un `.so` (además del script de alineación):
  ```powershell
  $b=[IO.File]::ReadAllBytes("ruta\lib.so"); [Text.Encoding]::ASCII.GetString($b) -match "clang version [0-9.]+" | Out-Null; $Matches[0]
  ```
  El aviso **no bloquea la publicación** (es de "Calidad técnica"). Para eliminarlo del todo
  hay que reconstruir el pack de audio (PulseAudio de Winlator) con **NDK r28+**
  (`-Wl,-z,max-page-size=16384`) o tomar uno de una fuente que ya use NDK moderno, y
  **verificarlo antes** (script + toolchain) como manda la regla de runtime.

  **Estado 2026-09-25 (cierre del aviso por partes):**
  - ✅ **`libzstd-jni` resuelto**: subido a `1.5.7-20` (clang 21) → Play ya **no** lo lista.
  - ⏳ Quedan **5**, todas el **stack PulseAudio 13** que enviamos como `jniLibs`
    (clang 9.0.9 = NDK r21): `libltdl`, `libpulse`, `libpulseaudio`, `libpulsecommon-13.0`,
    `libpulsecore-13.0`, `libsndfile`. Su **alineación es correcta** (verificado el AAB):
    Play las señala por el **toolchain**, no por `p_align`.
  - 🔎 Comprobado en el **rootfs oficial de Winlator** (`rootfs.tzst`, 65.254.618 B = el que
    ya descarga la app): trae **PulseAudio 17.0** (`libpulsecommon-17.0.so`) y
    `libsndfile.so.1.0.37`, ambos **sin firma de clang** → **no los señalaría**. Pero es otra
    **versión mayor** y el juego de librerías no es equivalente (no trae `libpulseaudio.so`
    ni `libpulsecore`), así que **no se adopta** sin un proyecto de audio aparte con pruebas.
  - 🧭 Decisión: el aviso queda **asumido y documentado** (es informativo y las libs son
    válidas para 16 KB). Si algún día se quiere eliminar, hay dos rutas: (a) recompilar el
    stack 13 con NDK r28+, o (b) migrar el audio al stack 17 del rootfs (más trabajo y riesgo
    de regresión en audio, que hoy funciona).
- **Edge-to-edge**: quitado `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` (obsoleto) en
  `MainActivity` y el atributo del manifiesto; el contenido respeta el cutout con
  `WindowInsets.displayCutout` en Compose.
- **Orientación/tamaño**: eliminadas las restricciones (`android:screenOrientation` y el
  forzado en tiempo de ejecución). La app es `resizeableActivity` y sigue el sensor.
- **`androidx.fragment`**: Play marcaba la 1.1.0 (la traía `play:app-update-ktx`); forzada a
  **1.8.5** con una constraint.
- **Código muerto**: eliminado el paquete ADB (`data/adb/*`, `ui/console/AdbSetupScreen`) y las
  dependencias `libadb`/`conscrypt` (ya no se usaban). `minSdk` subido a **26** (el runtime usa
  `java.nio.file`/`Process.isAlive`). Añadido permiso `VIBRATE` (háptica). `lintRelease` pasa con
  **0 errores**.

---

## 2. Assets gráficos

Rutas ya generadas en este repo:

| Asset | Requisito Play | Archivo |
|---|---|---|
| Icono | 512×512 PNG (32 bits) | `docs/play/play-icon-512.png` |
| Gráfico destacado | 1024×500 PNG/JPEG | `docs/play/play-feature-1024x500.png` |
| Capturas de teléfono | mín. 2 (recom. 4-8), 320–3840 px | `docs/play/captura-*.png` (5) |
| Capturas de tablet (opcional) | 7"/10" | — |
| Vídeo promocional (opcional) | YouTube | — |

Capturas ya generadas (720×1280, 9:16, sin transparencia) en `docs/play/`:
- `captura-1_juegos.png` — importar carpeta de juego.
- `captura-4_config.png` — menú de configuración.
- `captura-5_ajustes.png` — apariencia/controles/sensibilidad.
- `captura-6_plugins.png` — plugins (FPS, traductor, grabador, mods, IA).
- `captura-7_motores.png` — motores gráficos (DXVK/VKD3D).

> Recomendado: añadir además una captura **en partida** (juego real + controles virtuales) cuando
> tengas un juego y el runtime instalados; es la más atractiva para la ficha.

Formato: vertical u horizontal, sin bordes transparentes.

---

## 3. Clasificación y categoría

- **Tipo de app**: Aplicación (no es un juego).
- **Categoría**: *Herramientas* (o *Juegos → Herramientas*). Es un lanzador/entorno de ejecución.
- **Etiquetas sugeridas**: "Emulador", "Juegos", "Utilidades".
- **Clasificación de contenido (IARC)**: responder al cuestionario declarando que es una
  **herramienta/emulador** que NO incluye juegos ni contenido propio; el usuario aporta los archivos.
  Marcar "No" a violencia, sexo, drogas, apuestas, lenguaje soez, etc. (contenido propio = ninguno).
  Suele dar **PEGI 3 / Everyone** o similar según respuestas.
- **Público objetivo**: 13+ (evitar "diseñada para familias").
- **Anuncios**: No.
- **Compras dentro de la app**: No.

---

## 4. Seguridad de datos (Data safety) — respuestas

> La telemetría está **desactivada**; no hay anuncios ni cuentas. Respuestas para el formulario:

- **¿Tu app recopila o comparte datos de usuario?** → **No**.
- **¿Los datos se recopilan y comparten?** → No se recopila nada.
- **Cifrado en tránsito**: N/A (no se envían datos de usuario). *(La app descarga componentes
  de motor por HTTPS.)*
- **Eliminación de datos**: N/A.
- **Ubicación, contactos, cámara, micrófono, archivos…**: **No se recopilan**.
  - La app accede a carpetas que el usuario elige (SAF) solo para importar *sus* juegos; no se suben.
  - La grabadora (opcional) usa MediaProjection y guarda el vídeo **solo en el dispositivo**.

Justificación de permisos:
- `INTERNET`: descargar los componentes del motor (rootfs, Wine, Box64, DXVK/VKD3D).
- `ACCESS_NETWORK_STATE`: comprobar conectividad antes de descargar.
- `VIBRATE`: respuesta háptica de los controles virtuales (no recopila datos).

---

## 5. Política de privacidad (obligatoria)

Play exige una **URL pública** de política de privacidad. Puedes alojarla gratis (GitHub Pages).

Texto sugerido (créate un `privacy.md` en tu repo y activa Pages):

```
Política de privacidad — AndroidPC

AndroidPC no recopila, almacena ni comparte datos personales de los usuarios.
No utiliza anuncios, cuentas ni servicios de análisis/telemetría.

La aplicación accede a Internet únicamente para descargar los componentes del motor
(rootfs, PRoot, Wine, Box64, DXVK/VKD3D) desde servidores públicos, y solo cuando el
usuario inicia la instalación.

El acceso a carpetas (juegos del usuario) se realiza mediante el selector del sistema (SAF)
y los archivos permanecen en el dispositivo; no se envían a ningún servidor.

La grabación de pantalla (opcional) se guarda localmente en el dispositivo.

Contacto: <tu_email_de_soporte>
Última actualización: <fecha>
```

URL de ejemplo: `https://<tu-usuario>.github.io/<repo>/privacy.html`

---

## 6. Pasos en Play Console (checklist)

1. **Crear la app**
   - Play Console → *Crear app*.
   - Nombre: `AndroidPC`. Idioma predeterminado: Español (Latinoamérica/España).
   - Tipo: **Aplicación**. Gratis.
   - Aceptar las declaraciones (políticas, exportación EE. UU.).

2. **Configuración de la app** (menú izquierdo)
   - *Acceso a la app*: todas las funciones disponibles sin restricciones/login. Explicar que la
     primera vez requiere descargar componentes del motor y conexión a internet.
   - *Anuncios*: **No contiene anuncios**.
   - *Clasificación de contenido*: completar el cuestionario IARC (ver §3).
   - *Público objetivo y contenido*: 13+; no diseñada para familias.
   - *Noticias*: No. *Gobierno*: No. *Salud*: No. *Finanzas*: No.
   - *Seguridad de datos*: rellenar según §4 (todo "No se recopila").
   - *App de privacidad*: pegar la **URL** de §5.

3. **Ficha de la tienda principal**
   - Nombre, descripción corta y completa (§1).
   - Icono `play-icon-512.png`, gráfico destacado `play-feature-1024x500.png`.
   - Capturas de teléfono (mín. 2).
   - Categoría y etiquetas (§3).
   - Datos de contacto: email de soporte y, opcional, web.

4. **Firma de la app**
   - Activar **Play App Signing**.
   - Subir el **AAB** firmado con tu *upload key* (`keyOG`).
   - Guarda el keystore y contraseñas en un lugar seguro (si lo pierdes, no podrás actualizar).

5. **Pruebas (obligatorio antes de producción)**
   - Subir el `.aab` a **Prueba interna** → añadir tu correo como tester.
   - Instalar desde el enlace de prueba y verificar: instalación automática del motor, un juego,
     controles y audio.
   - *Recomendado*: pasar también por **Prueba cerrada** (unos días) antes de producción.

6. **Producción**
   - *Producción → Crear versión*: subir el AAB (o promover desde una pista de prueba).
   - Revisar: países/regiones, precio (gratis), versionCode nuevo.
   - Enviar a revisión. La primera revisión puede tardar de horas a varios días.

7. **Mantenimiento**
   - Cada actualización: subir `versionCode` (+1) y `versionName`, recompilar el AAB y repetir el paso 6.
   - Comando: `gradlew :app:bundleRelease` (firmado con `keystore.properties`).

---

## 6.1 Actualizaciones obligatorias (Play In-App Updates)

La app usa **Play In-App Updates** (`com.google.android.play:app-update`). En
`MainActivity` se comprueba al volver a la app y, si hay versión nueva, se lanza el
flujo **`IMMEDIATE`** (obligatorio): Play muestra una pantalla completa de actualización
y el usuario no puede seguir sin actualizar. Si cancela, al volver se relanza.

- **No requiere servidor propio**: Google Play es la fuente de la actualización.
- **Funciona solo si la app está instalada desde Play** (producción o *prueba
  interna/cerrada*). En instalaciones locales (APK sideload) no hace nada.
- **Cada versión publicada se considera obligatoria** (modo `IMMEDIATE`). Si algún día
  quieres que sea opcional, cambia a `AppUpdateType.FLEXIBLE`.

**Cómo probarlo**:
1. Sube una versión a **prueba interna** (p. ej. versionCode 2) e instálala desde el enlace.
2. Publica una versión con **versionCode mayor** (3) en la misma pista.
3. Abre la app: debería aparecer el flujo de actualización obligatoria.

**Cómo forzar la actualización a todos**: publica el nuevo `versionCode` en Play; los
dispositivos con versión anterior recibirán el aviso obligatorio al abrir la app.

---

## 7. Avisos de política (importante)

- **Emuladores/lanzadores**: Play los permite, pero **no pueden incluir juegos ni contenido con
  derechos de autor**. AndroidPC no incluye ninguno; deja claro en la ficha que el usuario aporta
  sus propios archivos.
- **Descarga de componentes**: es un extra de red no relacionado con datos del usuario; ya está
  reflejado en la ficha ("descarga el motor la primera vez").
- **Publicidad cruzada** (enlace a `com.harvey.gamespc`): permitida como enlace informativo, pero
  **no debe engañar ni forzar**. Actualmente está como botón/entrada de menú, sin bloqueo ni
  intersticial → correcto.
- **Marcas**: no uses logos de terceros (Windows, etc.) en la ficha salvo texto descriptivo neutro.
- **Contenido generado por el usuario**: la app no aloja contenido online, así que no aplica el
  requisito de moderación de UGC.

---

## 8. Comprobaciones finales antes de subir

- [ ] `applicationId` = `com.harvey.androidpc`.
- [ ] `targetSdk` = 36 y `minSdk` = 24.
- [ ] `versionCode` correcto (subir en cada entrega).
- [ ] AAB firmado (verificado con `jarsigner -verify` → `jar verified`).
- [ ] Icono 512 y gráfico destacado subidos.
- [ ] Capturas (mín. 2) subidas.
- [ ] Política de privacidad con URL pública.
- [ ] Formulario de Seguridad de datos completado.
- [ ] Clasificación de contenido completada.
- [ ] Email de soporte configurado.

---

## 9. Referencia rápida de compilación

```bash
# AAB firmado (Play)
gradlew :app:bundleRelease
# -> app/build/outputs/bundle/release/app-release.aab

# APK release firmado (instalación directa)
gradlew :app:assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

Firma: se lee de `keystore.properties` (raíz, ignorado por git):
`storeFile`, `storePassword`, `keyAlias`, `keyPassword`.

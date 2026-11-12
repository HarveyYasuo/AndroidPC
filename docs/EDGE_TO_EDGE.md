# Borde a borde y recomendaciones de Play (0.3.2)

## Diagnóstico

El mapping de `dist/mapping-0.3.2.zip` identifica los puntos de Play:

- `rl0.b`: `androidx.activity.EdgeToEdgeApi26.setUp`.
- `tl0.b`: `androidx.activity.EdgeToEdgeApi29.setUp`.
- `i2.p`: método sintético de R8 que recibe `WindowManager.LayoutParams`.
  Su nombre original sintético no identifica por sí solo al llamador.
- En la versión 14, `xp3.j` era llamado desde
  `com.google.android.play.core.hsdp.service.HsdpShimActivity`, añadida por
  Google Mobile Ads 25.5.0 (HSDP 2.0.1). No era una llamada de `MainActivity`.

La actividad ya llamaba a `androidx.activity.enableEdgeToEdge`. En Activity
1.10.1 ese helper incluye los setters de color y el modo de cutout SHORT_EDGES
para compatibilidad con versiones anteriores. Quitar solamente llamadas
directas a esas APIs del código de la app no eliminaba esos caminos.

## Solución

La app conserva su modo inmersivo y sus versiones de dependencias:

- `WindowCompat.setDecorFitsSystemWindows(window, false)` distribuye el
  contenido bajo las barras también antes de Android 15.
- `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` desde API 30 permite dibujar bajo el
  recorte; en API 26–29 se conserva la política de recorte del sistema.
- `WindowInsetsControllerCompat` oculta las barras y permite mostrarlas
  transitoriamente con un gesto, también al recuperar el foco.
- `WindowInsets.safeDrawing` en el contenedor Compose protege controles de
  barras visibles, recortes, barra de título y teclado. El fondo se dibuja
  antes del padding y los insets se consumen para evitar sumarlos otra vez
  en los Scaffold y la navegación inferior.

No se reemplaza el helper por `WindowCompat.enableEdgeToEdge`: su implementación
también configura colores y SHORT_EDGES en versiones anteriores. En esta app
inmersiva no se necesitan esas operaciones. El proyecto GamesPC usa ese helper,
pero copiarlo volvería a introducir en el artefacto las otras APIs que Play ya
había señalado.

La versión 15 sube HSDP a 2.2.0, la última publicada. El escaneo del AAB
confirma que esa versión aún asigna `SHORT_EDGES` dentro de HsdpShimActivity
en API 28–34. Por tanto el aviso de API obsoleta de Play sigue dependiendo de
Google Mobile Ads/HSDP y requiere una actualización de Google que retire esa
ruta o excluir HSDP, lo cual afectaría el flujo de anuncios de instalación.
La revisión de los DEX no encontró `setStatusBarColor` ni
`setNavigationBarColor`. El AAB conserva el ajuste de borde a borde de
MainActivity y los insets `safeDrawing` de Compose.

## Verificación

Build: `:app:assembleDebug :app:bundleRelease :app:lintRelease -x lintVitalRelease`.
El lint completo de release se ejecuta explícitamente.

Resultado local del 2026-11-08:

- `BUILD SUCCESSFUL` (6 min 55 s): APK debug y AAB release generados.
- Lint release: 0 errores, 82 warnings y 9 hints. No se han corregido avisos
  ajenos a este cambio.
- En todos los DEX del AAB generado, la tabla de cadenas no contiene
  `setStatusBarColor` ni `setNavigationBarColor`. El nuevo mapping tampoco
  contiene `androidx.activity.EdgeToEdge*` ni `SystemBarStyle`.
- Samsung SM-A505F, Android 14/API 34, navegación de tres botones: instalado
  el APK debug; revisados Juegos, Biblioteca, Ajustes y Perfil, búsqueda con
  teclado y biblioteca horizontal. Cabecera y navegación accesibles; el
  teclado desplaza el contenido sin tapar el buscador ni la navegación.
  La ventana de MainActivity informa `layoutInDisplayCutoutMode=always`.
  Se revelaron las barras transitorias con un gesto. Sin entradas de error
  en el buffer AndroidRuntime durante la comprobación.
- Se restauró la orientación vertical original. Evidencias locales en
  `build/edge-to-edge/` (no versionadas).
- Pendiente: dispositivos Android 15/16, navegación por gestos, multiventana
  y partida real. El teléfono conectado no tenía el runtime instalado;
  no se descargó ni modificó para esta comprobación de interfaz.

Para la comprobación visual en dispositivos reales:

1. Android 14 y Android 15/16: abrir Juegos, Biblioteca, Ajustes y Perfil;
   comprobar cabecera y navegación inferior en vertical y horizontal.
2. Repetir con navegación por gestos y tres botones. Revelar barras con un
   gesto y volver a la app después de un diálogo o una actividad externa.
3. Abrir Buscar y mostrar el teclado: el campo debe seguir accesible.
4. Abrir un diálogo, el gestor de archivos y el editor de controles.
5. En un dispositivo con runtime instalado, abrir y minimizar una partida;
   comprobar superficie y controles con recorte y barras transitorias.
6. Probar multiventana con barra de título cuando el dispositivo la admita.

El análisis de Play corresponde al artefacto subido: los avisos de las
versiones anteriores no cambian al modificar el repositorio. La entrega local
15 / 0.3.4 actualiza HSDP, pero el escaneo aún encuentra su asignación
`SHORT_EDGES`; subirla no garantiza que desaparezca ese aviso. El primer aviso
es genérico y el código de la app ya distribuye y protege el contenido con
insets; hay que subir el AAB y revisar el nuevo informe de Play.

Referencias oficiales:

- https://developer.android.com/about/versions/15/behavior-changes-15#edge-to-edge
- https://developer.android.com/develop/ui/compose/system/insets
- https://developer.android.com/reference/androidx/core/view/WindowCompat
- https://github.com/androidx/androidx/blob/androidx-main/core/core/src/main/java/androidx/core/view/WindowCompat.java

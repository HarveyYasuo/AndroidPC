# AndroidPC — modos de juego horizontales enmarcados (experimental)

## Objetivo
Conservar íntegros los cuatro estilos actuales (Clásico, Carbón, Neón y Bandas) y ofrecer tres opciones nuevas inspiradas en una mini pantalla horizontal dentro de un teléfono en paisaje:

- **Consola:** pantalla central intermedia (máximo 72 % del alto).
- **Arcade:** pantalla central compacta (máximo 62 % del alto).
- **Cine:** pantalla central amplia (máximo 78 % del alto).

El ancho se limita al 80 % y se conserva la relación de aspecto del framebuffer. La zona restante se pinta negra y los controles se ubican estrictamente fuera del rectángulo de juego. No se trata de una nueva GPU ni de una capa de emulación adicional: se reutilizan `GameDisplay`, `XSurfaceView` o `GLXSurfaceView`, `X11Input`, `BandsControlsOverlay` y los perfiles de controles zonificados.

## Comportamiento
- La selección se guarda en DataStore con el enum existente; los estilos previos no se eliminan.
- Se permite cambiar de estilo **durante la partida**. El tamaño visual cambia inmediatamente.
- Las partidas nuevas sin una resolución manual usan el framebuffer 16:9 para los tres modos enmarcados; **el cambio de resolución X11 exige iniciar una nueva partida**.
- Si un perfil no define controles zonificados, se utiliza un nuevo `DefaultFramedLayout` con D-pad, joysticks, ABXY, Escape y Space. Las asignaciones existentes se mantienen en perfiles personalizados.
- Se comparten las mismas funciones de inyección de entrada; no se crean hilos extra ni copias del framebuffer.
- El editor existente de posiciones todavía muestra un modelo de Bandas 4:3; la vista previa específica de los tres marcos debe ampliarse antes de declarar que la edición es WYSIWYG.

## Limitaciones
- **No garantiza aumento de FPS por sí solo.** Reducir la ventana visible no disminuye automáticamente los píxeles que Xvfb/Wine dibujan. Para comparar rendimiento hay que mantener idéntica la resolución real del juego o medirla explícitamente.
- Los controles predeterminados se restringen al área exterior. En pantallas extremas o con fuentes grandes se deberán comprobar tamaños mínimos táctiles, acceso a barra superior y solapes entre botones.
- Un juego configurado manualmente a una resolución distinta conserva su aspecto (no se distorsiona).
- No hay pruebas de dispositivos Android ni APK/AAB final validados en esta rama. Se requieren las pruebas JUnit, inspección en dispositivo de gama media-baja y verificaciones de latencia táctil.
- La **PR #27** sobre privacidad/Valve no se fusiona ni se publica automáticamente. Esta función se desarrolla en una PR apilada independiente.

## Prueba de aceptación
1. Verificar que aparecen los **siete** estilos en Ajustes y en el diálogo dentro del juego.
2. Abrir un juego con Consola, Arcade y Cine. Confirmar mediante captura que **ningún botón invade los píxeles renderizados**.
3. Probar cambios en vivo entre Neón, Bandas y los tres marcos, incluyendo juego minimizado/reanudado.
4. Ensayar perfiles existentes de controles (solo SCREEN y por zonas) y los botones de ratón/teclas.
5. Medir FPS promedio, 1 % low, temperatura y latencia frente al modo previo, a la misma resolución real.
6. Validar API/SDK Android y compilación Release real antes de distribuir.

# Steam Lite 0.7.5 — interfaz orientada al usuario

## Propósito

Las pruebas CDN de archivos de hasta 8 MiB, los filtros 64–256 KiB,
los lotes de cinco archivos y las etiquetas internas de depots pertenecen
al diagnóstico, no al proceso cotidiano de instalar juegos.

## Flujo normal

1. Comprobar requisitos iniciales: prueba preliminar, no garantiza espacio
   suficiente para todos los archivos.
2. Consultar contenido del juego: datos PICS autorizados desde Steam.
3. Revisar y seleccionar componentes Windows, con filtro opcional x64/idioma.
   La sugerencia debe aprobarse explícitamente y no garantiza que estén
   identificadas todas las dependencias ni el acceso de descarga.
4. Preparar descarga de cada componente elegido: la autorización y el plan
   se verifican sin descargar. Descargar archivos pendientes es una segunda
   acción explícita. Se admiten hasta 12 componentes mostrados; el gestor
   completo no se limita a los cuatro primeros del piloto.
5. Verificar instalación seleccionada, visible solo al elegir componentes.
   Si existen archivos verificados, no se vuelven a copiar innecesariamente.
6. Añadir a la biblioteca AndroidPC mediante GameRepository/Room. El
   lanzamiento sigue utilizando el WineManager y perfiles existentes.

## Diagnóstico

- El panel Herramientas avanzadas y diagnóstico se cierra por defecto.
- Datos PICS completos, códigos de error, informe PE/DLL e inventario
  del hardware permanecen accesibles a través del panel.
- Las operaciones de ensayo CDN por tamaño/lote se muestran SOLO cuando
  BuildConfig.DEBUG es verdadero y el usuario abre Herramientas avanzadas.
  La variante Release oculta estos controles, pero conserva la descarga
  COMPLETA de depots.
- Los mensajes cotidianos no muestran códigos sin explicación ni cifras
  técnicas innecesarias. Los errores se traducen a acciones comprensibles.

## Fuera de alcance

Esto no crea un instalador de un toque ni una resolución automática completa
de DLC, idiomas, compartidos y dependencias Steam. Tampoco modifica la
autenticación Steam Guard, las licencias, la verificación SHA-1, el sistema
de almacenamiento ni el runtime Wine/Box64 de AndroidPC.

## Pruebas y requisitos de producción

- Compilar Debug y Release (Android SDK 37) y sus recursos Compose.
- Debug: habilitar panel avanzado, comprobar pruebas por tamaño/lote.
- Release: comprobar que las pruebas por archivo/lote NO aparecen y que el
  gestor completo de depots sigue visible y funcional.
- No ofrecer verificación si hay cero componentes seleccionados.
- Probar error por almacenamiento insuficiente y reintento sin pérdida.
- Verificar instalaciones previamente descargadas sin copiar y confirmar
  registro Room y persistencia de biblioteca.
- Probar accesibilidad, pantallas pequeñas y textos grandes.
- Validar Rust host, ARM64 y JNI; los checks verdes que omitan Android por
  falta de SDK no constituyen prueba de compilación APK.
- Conservar ID/firma al actualizar sobre datos existentes.

Prototipo en rama feature/steam-lite-user-flow-075, sin fusionar a main.

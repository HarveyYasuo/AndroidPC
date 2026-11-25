# AndroidPC 0.9.0 — capturas para Google Play

Set del rediseño **liquid glass** (versionCode 25 / versionName 0.9.0), capturado en un
Samsung Galaxy A50 (SM-A505F, Android 14, 1080×2340) con la resolución forzada a
**1080×1920** para que la captura ya salga en 16:9 nativo, sin recortes ni barras.

| Archivo | Pantalla | Contenido |
|---|---|---|
| `captura-inicio.png` | Juegos | Barra superior de cristal, aviso de runtime y accesos a *Importar* / *Steam Lite*. |
| `captura-biblioteca.png` | Biblioteca | Pestaña de biblioteca con estado vacío y barra de navegación glass. |
| `captura-ajustes-menu.png` | Ajustes (menú) | Archivos, motores, actualizaciones, plugins, compatibilidad y pruebas de Wine. |
| `captura-ajustes-tema.png` | Ajustes (interior) | Apariencia: tema, favoritos primero, estilo de controles y sensibilidad. |
| `captura-perfil.png` | Perfil | Tarjeta de versión (0.9.0 / 25), almacenamiento, GitHub y biblioteca de juegos. |

Formato: PNG 1080×1920 (16:9 vertical), opaco, sin bordes ni marcos.

## Pendientes antes de subirlas a la ficha

- **`captura-inicio.png` sale con la última línea del estado vacío cortada por la barra
  inferior** en pantallas 16:9: es un desbordamiento real del layout, no un fallo de la
  captura. Conviene corregirlo (hacer scrollable o reducir el bloque central) antes de
  publicar esa imagen.
- No se incluyen capturas del **chat general** ni de **Motores**: el chat muestra mensajes
  de otros usuarios (contenido generado por terceros) y la pantalla de motores aparece con
  el kit de ejecución sin descargar (avisos en rojo), poco representativa para la ficha.
- Recomendado: una captura **en partida** con un juego real y el runtime instalado.

# AndroidPC 0.7.8 — privacidad pública y consulta contractual a Valve

**Fecha:** 2026-11-15. **Estado:** implementación de enlaces completada;
publicación comercial de Steam Lite **NO AUTORIZADA / NO DEMOSTRADA**.

## Sitio web de políticas

En el repositorio público HarveyYasuo/harveyyasuo.github.io,
PR #1 fusionado a main:

- Privacidad AndroidPC (ruta antigua conservada):
  https://harveyyasuo.github.io/priva.html
- Índice de documentos:
  https://harveyyasuo.github.io/androidpc/index.html
- Condiciones de uso:
  https://harveyyasuo.github.io/androidpc/terminos.html
- Eliminación y gestión de datos:
  https://harveyyasuo.github.io/androidpc/datos.html
- Steam Lite como integración no oficial:
  https://harveyyasuo.github.io/androidpc/steam.html

La publicación del repositorio no reemplaza una comprobación de
disponibilidad HTTP pública de cada URL. GitHub Pages Actions informó
despliegue satisfactorio; verificar posteriormente con navegador externo.

No se modifican las políticas de otras apps en `privacy.html`,
`privacidad.html` ni la política general de GamesPC.

## Enlaces en la app

- `AndroidPcLegalLinks.kt`: URLs HTTPS constantes, sin SteamID, tokens
  o parámetros de usuario. Test JVM sobre dominios y esquemas.
- Ajustes > Privacidad y anuncios: botones para Política, Condiciones
  y Gestión de datos, manteniendo acceso al consentimiento UMP.
- Steam Lite, antes del QR: política PROPIA AndroidPC y enlace
  explicativo de integración no oficial, además de SSA/Valve/Guard.
- Motor Rust, autenticación, SDK de publicidad, Wine/Box64 y
  archivos de usuario permanecen sin cambios en esta revisión.

## Auditoría de tratamiento de datos observada

| Función | Fuente | Tratamiento/observación |
|---|---|---|
| Steam Guard | SteamLiteSessionVault.kt, auth.rs | Token de actualización cifrado AES-GCM y Android Keystore; archivo en noBackupFilesDir; eliminación local |
| Biblioteca Windows | Room, GameRepository | Juegos, perfiles, preferencias y rutas locales |
| AdMob + UMP | build.gradle.kts, AdsManager.kt | SDK publicitario y consentimiento; Google documenta IP, interacciones, diagnóstico e identificadores |
| Descargas | native/steam-lite | Steam CM/PICS/CDN al proveedor tercero, con autenticación y control de acceso |
| Contacto | sitio y ficha Play | Web: harvey.contact.games@gmail.com; correo de soporte público Play: harveyrivas66@gmail.com |

**Pendiente:** auditoría dinámica con AAB final y SDKs transitivos;
no inferir la declaración de Data Safety exclusivamente del código
fuente o de estas notas.

## Riesgos publicados previamente

- `docs/PUBLICACION_PLAY.md` contiene textos históricos
  «sin anuncios», «sin cuentas», «no recopila datos». **NO reutilizarlos**.
- La ficha pública de Play de AndroidPC todavía afirma «No data
  collected», «No data shared» y «No ads»; reconciliar con la
  versión EFECTIVAMENTE publicada, el SDK y sus acciones antes
  de actualizar Data Safety y la descripción.
- Google exige link a la política en Play Console, accesible en
  la app, y declaración correcta de Ads y tratamiento de terceros.
- Revisar los repositorios públicos para impedir que archivos de
  configuración, bases locales o valores de autenticación formen parte
  de despliegues o historiales públicos. Si hubo exposición real,
  revocar/rotar credenciales y limpiar el historial con procedimiento
  seguro, sin publicar sus nombres ni contenidos.

## Consulta a Valve: sin autorización constatada

Fuentes contractuales:
- https://store.steampowered.com/subscriber_agreement/
- https://steamcommunity.com/dev/apiterms
- https://partner.steamgames.com/doc/marketing/branding
- https://partner.steamgames.com/doc/help/contact

La sección 2.G del SSA limita usos de los protocolos de
comunicación de Valve. Steam Web API Terms no son una licencia
general para Steam CM/PICS/CDN. La experiencia de juego obtenida
en pruebas no acredita permiso contractual. **No publicar Steam
Lite como cliente no oficial en producción sin evaluación
jurídica o aclaración formal suficientemente documentada.**

Borrador de consulta listo para revisar y enviar manualmente a
Steamworks/Valve, en `docs/VALVE_PERMISSION_REQUEST_078.md`.
No se ha enviado ningún mensaje en nombre del usuario.

## Lista de salida

- [x] Política propia escrita y publicada en repositorio web.
- [x] Condiciones y gestión de datos, vinculadas desde sitio web.
- [x] Link in-app a política y opciones de eliminación.
- [x] Disclaimer Steam no oficial, sin logotipo Steam.
- [ ] Comprobar HTTP público de las URLs en navegador externo.
- [ ] Describir cuentas, SDKs, datos de red, retención y borrado
      según **AAB real**. Validar con pruebas de tráfico y permisos.
- [ ] Actualizar Play Console: política, Ads, Data Safety,
      ficha de descripción, y contacto coherente con el publicador.
- [ ] Resolver riesgos de secretos en el repositorio del sitio.
- [ ] Enviar consulta técnica a Valve; documentar su respuesta.
- [ ] Compilar Kotlin/Compose y JUnit localmente con Android SDK 37.
- [ ] No integrar cambios a main AndroidPC sin aprobación/regresión.

# AndroidPC / Steam Lite 0.7.6 — revisión de condiciones de Valve

**Fecha de revisión:** 15 noviembre 2026.
**Resultado:** REVISIÓN PENDIENTE DE AUTORIZACIÓN. Este informe NO certifica que
Valve permita distribuir públicamente un cliente no oficial en Google Play.
Mantener el PR experimental separado de `main` y NO publicarlo en producción
hasta resolver los puntos críticos documentados.

## 1. Arquitectura realmente observada

- `native/steam-lite/src/auth.rs`: cliente Steam CM y QR de Steam Guard,
  usando `steam_cm_protocol`. Mantiene tokens de sesión/actualización durante
  operaciones autorizadas; no es un cliente exclusivo de Web API pública.
- `native/steam-lite/src/depot.rs`: `steamroom_client`, login con refresh
  token y consulta PICS sobre la biblioteca del usuario.
- `depot_manager.rs`, pipeline CDN: gestión de depots/manifiestos, descarga
  de contenido autorizado, SHA-1, verificación y almacenamiento local.
- `SteamLiteSessionVault.kt`: token cifrado mediante AES-GCM/Android Keystore,
  archivo en `noBackupFilesDir`; borrado local disponible desde UI. Debe
  auditarse el resto del flujo de datos, registros y SDKs antes de publicar.
- `SteamLiteAuthenticationCard.kt`: explica autenticación no oficial y
  permite desvincular la sesión local.
- `SteamScreen.kt` ofrece además descargar el instalador *original*
  de Steam para Windows dentro de Wine; eso NO hace oficial a Steam Lite.
- AndroidPC reutiliza `GameRepository`/Room y `WineManager`, sin alojar
  una biblioteca de juegos ajenos en un servidor propio.

**Precisión esencial:** las reglas de *Steam Web API* solo cubren el uso
de esa API. No conceden, por sí mismas, permiso para reproducir Steam
CM/PICS/CDN con las bibliotecas anteriores.

## 2. Fuentes oficiales y riesgos

### Acuerdo de Suscriptor de Steam — sección 2.G y sección 4

https://store.steampowered.com/subscriber_agreement/

El usuario tiene licencia para el contenido sujeto a los términos
aplicables, no derecho de propiedad sobre las copias. La sección 2.G
restringe determinadas operaciones sobre contenidos, software y protocolos,
incluida la emulación o redirección de protocolos usados en funciones de
red sin consentimiento previo por escrito en los casos comprendidos.
La sección 4 contiene limitaciones relativas a software no autorizado
y automatización.

**Pendiente:** confirmar directamente con Valve (o asesor legal
especializado) si distribuir un cliente para Android que inicia sesión
por Steam CM, obtiene metadatos PICS, claves de depot y descarga del CDN
para juegos propios encaja en alguna autorización pública, excepción
legal aplicable o requiere autorización escrita específica.
NO interpretar los tests técnicos ni la validación de licencia/depot
como aprobación contractual de Valve.

### Steam Web API Terms of Use

https://steamcommunity.com/dev/apiterms

La licencia cubre *Steam Web API* y Steam Data bajo sus condiciones
(incluida privacidad de datos no públicos y no representar afiliación).
Su licencia de marca, expresamente limitada a determinadas páginas
que incorporan la API/datos de conformidad con la documentación, no es
una licencia general para poner el logo Steam en una aplicación Android
que implementa CM/PICS/CDN.

### Directrices de marca Valve / Steam

https://partner.steamgames.com/doc/marketing/branding?language=spanish
https://partner.steamgames.com/doc/marketing/branding/attribution?l=latam

Valve restringe presentaciones que sugieran patrocinio/afiliación, exige
arte aprobado y reserva facultades de revisión. El SVG de Steam usado
anteriormente (obtenido de Simple Icons bajo CC0) NO demostraba autorización
de marca. Se retiró el vector del código de 0.7.6 y se reemplazó por
iconografía genérica. Se usa el nombre Steam solo descriptivamente, con
aviso visible de integración independiente. No usar logo en ficha Play,
capturas promocionales ni cabecera sin autorización.

Para consultar sobre diseño/marca, un PDF oficial de Valve publica
`steambranding@valvesoftware.com`:
https://steamcdn-a.akamaihd.net/steamcommunity/public/images/steamworks_docs/english/steam_brandGuidelines.pdf

Esta dirección es **solo para la consulta de marca**: no presumir
que responde o autoriza cuestiones técnicas de acceso al protocolo.

### Contacto sobre autorización técnica / protocolos

Canal de soporte publicado por Steamworks:
https://partner.steamgames.com/doc/help/contact
https://help.steampowered.com/en/wizard/HelpWithPublishing

La atención para publicadores puede requerir cuenta Steamworks.
No se ha encontrado una licencia expresa, accesible públicamente,
que cubra todo este caso de uso. Se necesita una respuesta de Valve
o una evaluación jurídica documentada antes de distribución.

### Privacidad y cuenta del usuario

Privacidad de Valve: https://store.steampowered.com/privacy_agreement/
Ayuda Steam Guard: https://help.steampowered.com/faqs/view/7EFD-3CAE-64D3-1C31

En la UI se añadieron estos enlaces directos al dominio oficial. **No**
enviar tokens, SteamIDs, QR ni parámetros de sesión a los enlaces.
La política Valve describe el tratamiento de datos hecho por Valve,
**NO** sustituye a la política propia AndroidPC.

### Google Play: PI, identidad y protección de datos

https://support.google.com/googleplay/android-developer/answer/9888072
https://support.google.com/googleplay/android-developer/answer/9888374
https://support.google.com/googleplay/android-developer/answer/10144311
https://support.google.com/googleplay/android-developer/answer/9859455

Google Play exige no infringir marcas, no hacer pasar la aplicación
por oficial, una política de privacidad propia, información veraz de
Data Safety y declaración correcta de anuncios/SDK.
`docs/PUBLICACION_PLAY.md` aún contiene textos históricos, como
«sin anuncios», «sin cuentas» o «sin datos personales»; se marcó como
NO apta para copiar/pegar hasta actualizarse. La app actual integra
autenticación Steam y Google Mobile Ads.

## 3. Correcciones técnicas introducidas en 0.7.6

- Se retira `ic_steam.xml` (logo de origen no aprobado).
- Barra superior y cabecera Steam usan `CloudDownload` neutral.
- Se muestran textos «Función independiente de AndroidPC» y
  «Integración independiente», sin atribución oficial a Valve.
- `SteamLegalNotice.kt`: apartado informativo antes del login con
  enlaces SSA, privacidad Valve y Steam Guard, sin registrar aceptación
  falsa, sin introducir enlaces con datos de cuenta y sin interferir
  en la sesión Steam Lite o el motor de descargas.
- Se actualiza la divulgación de integración no oficial en la tarjeta
  de autenticación.
- Se alerta sobre instrucciones de Google Play obsoletas.
- No se cambia Steam Guard, PICS, depots, CDN, SHA-1, Steam Library,
  Room, WineManager ni archivos descargados previamente.

## 4. Preguntas concretas a remitir a Valve antes de producción

1. ¿Permiten un cliente Android de terceros que utiliza Steam Guard QR
   y `steam_cm_protocol`/`steamroom_client` para autenticarse en Steam CM,
   consultar PICS y descargar depots desde Steam CDN para títulos a los
   que la cuenta del usuario tiene acceso? ¿En qué condiciones?
2. ¿La sección 2.G de SSA requiere consentimiento escrito específico
   para este uso de los protocolos? Si es así, ¿qué acuerdo/proceso
   debe seguir el desarrollador de AndroidPC?
3. ¿Existe alguna limitación adicional por distribuir AndroidPC
   en Google Play, con anuncios u otras formas de monetización?
4. ¿Puede AndroidPC usar el nombre Steam de forma descriptiva en
   una sección de integración no oficial? ¿Se autoriza algún icono/logo,
   en qué ubicación, con qué atribución y bajo qué autorización escrita?
5. ¿Qué prácticas exige Valve sobre el almacenamiento local de tokens,
   desconexión, privacidad de la biblioteca y datos mostrados en una
   aplicación de terceros? ¿Hay límites de solicitudes/servicios?
6. ¿Hay una vía oficial recomendada para la misma función en Android,
   distinta del protocolo Steam CM/PICS/CDN no documentado públicamente?

No compartir refresh tokens reales, credenciales, QR, SteamIDs ni archivos
personales al pedir aclaración. Enviar descripción técnica y capturas
sin contenido sensible, indicando que AndroidPC no redistribuye
instaladores/juegos de Valve desde sus propios servidores.

## 5. Gates de publicación

- [ ] Respuesta/documentación legal suficiente sobre uso del protocolo.
- [ ] Permiso de marca, o continuar SIN logo y sin sugerir afiliación.
- [ ] Texto de ficha Play revisado por derechos/Steam/autenticación/anuncios.
- [ ] Política de privacidad AndroidPC real, pública y enlazada desde Play
      y la app. Incluye desarrollador/contacto, Steam Guard/tokens,
      biblioteca, bases de datos, eliminación de sesión, SDK publicitarios
      y cualquier telemetría existente. No inventar URL.
- [ ] Declaraciones Data Safety y Ads coherentes con la compilación final.
- [ ] Verificar cumplimiento por SDKs, accesos a cuentas y licencias de juegos.
- [ ] AAB de Release con firma adecuada, Kotlin/Compose y control de acceso,
      no solo cargo fmt/tests Rust.
- [ ] QA de accesibilidad, enlaces legales y diálogo Steam Guard.
- [ ] Revisión final por profesional jurídico cualificado antes de liberar
      la integración Steam a usuarios públicos.

**Decisión actual:** no publicar el protocolo no oficial a producción.
Esta lista no constituye permiso, opinión jurídica vinculante ni garantía
de que una revisión automática de Google Play apruebe la aplicación.

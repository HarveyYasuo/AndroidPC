# AndroidPC 0.7.8 — remediación de telemetría y registros

**Rama:** `feature/androidpc-privacy-links-078` (PR #27).  
**Estado:** cambios de código introducidos, **pruebas Android/AAB pendientes**. No se modificó la autenticación nativa Steam CM, PICS, CDN, la descarga de juegos ni Wine/Box64.

## Decisión de privacidad: telemetría suspendida

No existe un endpoint de ingesta propio, validado y sujeto a una política de conservación. Se eliminó la posibilidad de POST a `https://example.com/pc-runtime/telemetry` y se sustituyó el transporte por un mecanismo que **devuelve `false` sin abrir conexiones**.

- `TelemetrySink.UPLOAD_ENABLED=false` es un bloqueo explícito del transporte para esta versión.
- `TelemetryController.consent` exige simultáneamente consentimiento y transporte autorizado; como el transporte está desactivado, **no inicia sesiones de medición, no encola nuevos eventos ni realiza envíos**.
- Cuando se instancia el controlador en una actualización a 0.7.8, se elimina solamente la cola heredada `filesDir/telemetry/events.jsonl` (que podía contener valores sin sanear), **sin borrar juegos ni otros datos**. No se lee la cola antes de eliminarla.
- `SettingsRepository.setTelemetryEnabled(false)` elimina también eventos pendientes. Rehabilitar la función en una versión posterior exige auditar revocación, carreras de red y almacenamiento de forma independiente.
- `TelemetryEvents` ya no incluye nombres de juegos, hashes derivados de nombres, rutas, texto de errores, versiones de juego, soluciones libres ni nombres de motor en el JSON preparado para un eventual backend. Conserva métricas agregadas y un estado de lista blanca, sujetos a revisión futura.
- Ajustes explica al usuario que esta recopilación está suspendida.

**Limitación:** un diseño de telemetría futuro no queda autorizado ni implementado por estos cambios; la reactivación necesitará endpoint propio autenticado, esquema estricto, datos mínimos, retención, opt-in y revocación seguras y pruebas de tráfico reales. El SDK AdMob/UMP es independiente de esta telemetría y conserva sus propias obligaciones de privacidad.

## Registros locales de Wine/Box64

- `WineManager.teeLog` **ya no refleja cada línea de stdout/stderr a logcat**; pasa la salida por `RuntimeLog.sanitize()` **antes** de entregarla a las pantallas y antes de persistirla.
- `RuntimeLog.append` vuelve a sanitizar en el límite de escritura, y `RuntimeLog.tail` sanitiza al leer registros antiguos. Se conservan límites de tamaño, rotación `.old` y lectura de las últimas líneas.
- El filtro rechaza la línea completa cuando aparecen términos sensibles (incluidos `password`, `Authorization`, `refresh_token` y `cookie`), sustituye URLs/QR, rutas privadas y cadenas opacas largas, elimina saltos de línea y descarta líneas demasiado extensas.
- **Advertencia:** un filtro por patrones no garantiza identificar todas las clases posibles de secretos impresos por software de terceros. La salida no filtrada puede haber quedado grabada en versiones anteriores; estos cambios no borran automáticamente logs históricos.
- Se añadió la opción **Ajustes → Privacidad y anuncios → Borrar registros de diagnóstico del dispositivo**, con confirmación y borrado dirigido a `filesDir/logs`. No afecta bibliotecas, prefijos de juegos, partidas ni la sesión de Steam. Si un juego sigue ejecutándose, se podrán crear registros nuevos.

## Copias de seguridad

Tanto `app/src/main/res/xml/backup_rules.xml` (API 30 e inferiores) como `data_extraction_rules.xml` (API 31+) excluyen `filesDir/logs/` y `filesDir/telemetry/`. Para API 31+ se han incluido **cloud-backup** y **device-transfer**. El token cifrado de Steam Lite ya está en `noBackupFilesDir`, separado de estos directorios. Debe verificarse el manifiesto fusionado y la restauración real en Android.

Documentación: https://developer.android.com/identity/data/autobackup

## Pruebas

- `RuntimeLogTest`: mantiene pruebas previas de rotación/lectura/cancelación y añade casos con **credenciales ficticias**, URLs, rutas privadas, blobs opacos, escritura saneada y lectura de logs históricos.
- `TelemetryTransportTest`: comprueba que la capa de red esté explícitamente deshabilitada y devuelve falso.
- Prueba local del algoritmo de redacción con `kotlinc` (simulación aislada, no APK): **9/9** casos pasaron después de ajustar el orden para ocultar URLs completas antes de evaluar palabras sensibles.
- **Pendiente:** ejecutar `:app:testDebugUnitTest`, `:app:assembleDebug`, `:app:assembleRelease` con Android SDK 37; probar en dispositivo la UI de borrado, registros históricos, copias/transferencias y bloqueo de tráfico. El CI actual puede saltar la compilación Android si SDK 37 no está disponible.

## Criterios de aceptación

- [x] No hay destino de telemetría de ejemplo ni una ruta de red activa desde `TelemetrySink`.
- [x] El controlador no recopila eventos mientras el transporte esté suspendido; la cola local antigua se purga al inicializarlo.
- [x] Los informes serializables no incluyen campos de texto libre de juegos, usuarios o errores.
- [x] La salida de Wine deja de copiarse íntegra a logcat y se filtra antes de la UI/disco.
- [x] Logs y telemetría están excluidos de reglas XML de respaldo y transferencia configuradas.
- [x] El usuario puede solicitar borrar solo registros de diagnóstico desde Ajustes, con confirmación.
- [ ] Compilación y pruebas JVM verificadas para el commit final de esta rama.
- [ ] Pruebas instrumentadas en Android y AAB final (incluidos SDKs y merged manifest).
- [ ] Validar que no existan rutas adicionales de emisión de texto sensible fuera del alcance de `WineManager.teeLog`.
- [ ] Confirmar que los textos públicos de privacidad/Play coinciden con la compilación que se vaya a distribuir.
- [ ] Resolver otros bloqueos del [informe de seguridad](./ANDROIDPC_SECURITY_AUDIT_078.md), incluido BuildConfig, firma Release y autorización de Valve.

**No publicar automáticamente:** los cambios mantienen la PR como borrador y no hacen que AndroidPC 0.7.8 esté lista para producción.

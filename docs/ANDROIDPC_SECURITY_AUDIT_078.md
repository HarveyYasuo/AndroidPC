# AndroidPC / Steam Lite 0.7.8 — auditoría estática de seguridad

**Fecha:** 2026-11-15.  
**Alcance:** rama `feature/androidpc-privacy-links-078`, base de revisión `e5753c1c2baf06d607689903db1e58d89d6b02c6` (PR #27).  
**Resultado:** **NO APROBADO PARA RELEASE DE PRODUCCIÓN**. La auditoría es de **código fuente**: no se obtuvo ni inspeccionó el APK/AAB final, ni se ejecutó en dispositivo, ni se hizo pentest, captura de tráfico ni SCA exhaustivo de dependencias. **No demuestra explotación real ni que se haya filtrado algún token**.  
**Cambios funcionales en esta auditoría:** ninguno. No se modificaron los workers de Steam Guard, Steam CM, PICS, CDN, depots, descarga, Room ni Wine/Box64.

## Resumen ejecutivo

Los mecanismos de cifrado del **refresh token de Steam Lite** son razonables según el código inspeccionado: AES-256-GCM, clave Android Keystore no exportada por la aplicación, archivo en `noBackupFilesDir`, `AtomicFile`, límites de entrada y eliminación local de registro/alias. El puente Rust/JNI no incorpora el refresh token a los snapshots JSON de la interfaz; la autenticación y la descarga usan códigos de error estables, y el proceso nativo invalida generaciones al cerrar sesión.

**Esto no prueba seguridad total**. Se encontraron bloqueos independientes del protocolo de Steam: posible incrustación de clave de DeepSeek en el artefacto, emisión de telemetría no saneada a una URL de ejemplo, registros persistentes/logcat sin filtrado, copias de seguridad sin exclusiones de esos registros y Release firmado con clave Debug si no hay keystore de producción. Además, el repositorio **público del sitio** aloja un archivo `.env` con entradas no vacías y algunos nombres de variables indicativos de credenciales: la validez y alcance de esos valores no se verificó; revisar y rotar inmediatamente si son secretos reales. **No copiar contenidos ni valores a informes o issues**.

**Convención de severidad:** P0 = corregir antes de cualquier distribución que incorpore el mecanismo; P1 = bloquear el lanzamiento hasta mitigar y comprobar; P2 = endurecimiento y pruebas requeridas; *condicional* = depende de configuración/compilación/uso no verificados.

## 1. Hallazgos con evidencia

### SEC-078-01 — P0 condicional — clave de proveedor IA compilable en BuildConfig

**Evidencia:** [`app/build.gradle.kts`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/build.gradle.kts#L60-L105) inserta `deepseekSecret("DEEPSEEK_API_KEY")` en `buildConfigField("String", "DEEPSEEK_API_KEY", ...)`. [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/EngineAdvisor.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/EngineAdvisor.kt#L33-L68) pasa ese valor al cliente. [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/AiClient.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/AiClient.kt#L43-L53) lo transmite como `Authorization: Bearer`.

**Impacto:** si una clave real se proporciona al construir Release, se empaqueta en el APK/AAB y puede extraerse mediante análisis de la aplicación; ignorar `deepseek.properties` en Git no la protege. **No hay prueba de que el AAB publicado incluya una clave válida.**

**Acción:** impedir que los builds distribuibles embeban secretos de proveedor; usar un backend autenticado con límites/monitorización o autenticación por usuario según el producto. Añadir gate de compilación/CI que rechace `DEEPSEEK_API_KEY` no vacía en Release hasta rediseñar el flujo; revocar/rotar la clave si se confirma exposición en un artefacto. Inspeccionar APK/AAB antes de afirmar cierre.

### SEC-078-02 — P1 — telemetría con datos crudos y endpoint de ejemplo

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryEvents.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryEvents.kt#L19-L84) incluye `gameLabel`, errores y mensajes en JSON; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryController.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryController.kt#L99-L166) permite anexar errores de Wine y mensajes técnicos (truncar a 300/500 caracteres **no anonimiza**). [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetrySink.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetrySink.kt#L22-L47) envía POST HTTPS al destino literal `https://example.com/pc-runtime/telemetry`, **no** a una infraestructura controlada y verificada de AndroidPC. [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/repo/SettingsRepository.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/repo/SettingsRepository.kt#L140-L151) confirma que el consentimiento de telemetría está **desactivado por defecto**.

**Impacto:** cuando se activa la telemetría y se intenta enviar, nombres de juegos o mensajes técnicos potencialmente sensibles pueden salir del dispositivo hacia ese host ajeno. No se comprobó que ese servidor acepte o conserve los POST: el hecho verificable es **el intento de envío programado**.

**Acción:** deshabilitar el emisor en distribución hasta disponer de backend verificado, consentimiento y política de datos completos; aplicar esquema de eventos de lista blanca, sin mensajes crudos, rutas, credenciales ni identificadores persistentes. Exigir URL HTTPS/host aprobado y tests de no filtración.

### SEC-078-03 — P1 — stdout/stderr de Wine se escribe íntegro a logcat y archivo

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/WineRunner.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/WineRunner.kt#L10-L49) combina stdout/stderr y entrega cada línea; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/WineManager.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/WineManager.kt#L397-L404) imprime la línea sin sanitizar a `android.util.Log.i("WineOut", ...)` y a `RuntimeLog.append`; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/RuntimeLog.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/runtime/RuntimeLog.kt#L14-L41) guarda texto persistente y rota `.old`.

**Impacto:** aplicaciones Windows/instaladores ajenos podrían imprimir parámetros, rutas privadas o incluso tokens al stdout; AndroidPC los replicaría sin filtrado. **No se encontró impresión explícita del refresh token de Steam Lite en sus propios logs Rust**, pero la captura de procesos externos es una ruta diferente de exposición.

**Acción:** eliminar el espejo de stdout completo hacia logcat en Release, redacción de patrones sensibles antes de persistir/mostrar/copiar logs, retención acotada y controles para exportación de diagnósticos. Probar con cadenas *falsas* de tokens, no con credenciales reales.

### SEC-078-04 — P1 — Auto Backup / transferencias sin exclusiones de logs y telemetría

**Evidencia:** [`app/src/main/AndroidManifest.xml`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/AndroidManifest.xml#L9-L18) establece `allowBackup="true"`; [`app/src/main/res/xml/backup_rules.xml`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/res/xml/backup_rules.xml#L1-L13) y [`app/src/main/res/xml/data_extraction_rules.xml`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/res/xml/data_extraction_rules.xml#L1-L19) conservan reglas de plantilla; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryStore.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryStore.kt#L7-L44) guarda JSONL bajo `filesDir/telemetry` y RuntimeLog lo hace bajo `filesDir/logs`. **Matiz:** el archivo **cifrado** `steam_lite_session.bin` está en `noBackupFilesDir`, que Android excluye de Auto Backup; este hallazgo **no afirma** que el token cifrado se respalde.

**Impacto:** registros/cola y otros datos privados potencialmente sujetos a respaldo o transferencia, a falta de reglas específicas. No se ha inspeccionado una copia real.

**Acción:** definir reglas explícitas para cloud-backup y device-transfer (más equivalentes pre-API 31), excluir `logs/` y `telemetry/`, evaluar otras rutas locales, y probar backup/restauración antes de producción.

### SEC-078-05 — P1 condicional — release puede quedar firmado con clave Debug

**Evidencia:** [`app/build.gradle.kts`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/build.gradle.kts#L4-L22) determina `hasReleaseKeystore`; [`app/build.gradle.kts`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/build.gradle.kts#L120-L160) utiliza `signingConfigs.getByName("debug")` cuando falta keystore Release, incluso en `buildTypes.release`.

**Impacto:** se puede producir un artefacto etiquetado Release, pero firmado con certificado de desarrollo. No se ha afirmado que tal artefacto se haya distribuido. El flujo de firma y entrega debe estar verificado por separado de Play App Signing.

**Acción:** impedir builds publicables sin credencial de firma válida en el flujo de release; dejar variante Debug/benchmark explícita para pruebas. Validar certificado, `applicationId`, `versionCode` y firma del AAB/APK que se cargará.

### SEC-078-06 — P2 — retirar consentimiento no purga ni bloquea todos los envíos ya en cola

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryController.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/telemetry/TelemetryController.kt#L109-L180) comprueba consentimiento al registrar, pero `flush()` no lo vuelve a comprobar y `TelemetryStore` conserva `events.jsonl`; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/repo/SettingsRepository.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/repo/SettingsRepository.kt#L209-L214) solo cambia el booleano.

**Impacto:** datos en cola pueden permanecer al desactivar telemetría y el método de flush todavía admite un envío posterior. No se ha verificado un envío efectivo tras revocación.

**Acción:** bloquear nuevos envíos al revocar, cancelar transferencias que aún puedan cancelarse y borrar la cola cuando se retire consentimiento; verificar el comportamiento con test de concurrencia.

### SEC-078-07 — P2 — validez del QR y exposición en pantalla

**Evidencia:** [`native/steam-lite/src/auth.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/auth.rs#L353-L369) limita longitud y exige prefijo `https://`, pero **no valida host**. [`app/src/main/java/com/harvey/pcruntimeparaandroid/ui/steam/SteamLiteAuthenticationCard.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/ui/steam/SteamLiteAuthenticationCard.kt#L190-L200) convierte el QR recibido a bitmap para que el usuario lo escanee. No se halló evidencia de apertura automática en un WebView en este flujo.

**Impacto:** un QR suministrado por una fuente comprometida podría mostrar una URL HTTPS ajena. No se ha demostrado que el servidor Steam envíe un QR malicioso; requiere comprobación del dominio realmente utilizado por Steam Guard.

**Acción:** validar esquema y host oficial(es) tras registrar únicamente **dominios, nunca QR completos**, usando valores de prueba; considerar proteger exclusivamente la pantalla de autenticación contra capturas/miniaturas si es compatible con la experiencia.

### SEC-078-08 — P2 condicional — URL del proveedor de IA sin política HTTPS explícita

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/EngineAdvisor.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/EngineAdvisor.kt#L131-L135) concatena una base configurable; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/AiClient.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/ai/AiClient.kt#L43-L53) utiliza `URL(endpoint)` sin comprobación explícita de protocolo/host. El valor predeterminado configurado en Gradle es `https://api.deepseek.com`. `targetSdk=36` hace que el comportamiento normal del framework Android restrinja tráfico HTTP, pero **esto no sustituye validación de configuración y del artefacto final**.

**Acción:** exigir `https`, host explícitamente configurado y validación TLS normal; no enviar claves a URLs arbitrarias. Aún mejor: retirar claves propietarias del cliente (SEC-078-01).

### SEC-078-09 — P2 — instalador oficial de Steam: verificación de origen pero no de firma

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/steam/SteamClientManager.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/steam/SteamClientManager.kt#L49-L82) exige HTTPS, dominio `steamstatic.com` y limita tamaño; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/steam/SteamClientManager.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/steam/SteamClientManager.kt#L104-L126) solo verifica firma MZ del ejecutable, **no Authenticode** (también documentado en su comentario).

**Impacto:** el prefijo MZ no constituye verificación criptográfica del publicador. No hay evidencia de que el origen actual esté comprometido.

**Acción:** evaluar la verificación Authenticode/firma oficial antes de ofrecer ejecutar el instalador, con manejo claro de certificados y revocación; mantener comprobaciones de redirects/HTTPS ya presentes.

### SEC-078-10 — P1 condicional, repositorio del sitio — archivo .env público

**Evidencia:** existe `/.env` en la rama `main` del repositorio público `HarveyYasuo/harveyyasuo.github.io`. Una inspección limitada encontró entradas no vacías y nombres de variables compatibles con credenciales. **No se comprobó si son credenciales válidas ni su relación con AndroidPC. Ningún valor o secreto ha sido reproducido en esta auditoría.**

**Acción:** evaluar inmediatamente el alcance de cada variable en un entorno seguro; si son secretos reales, **revocar/rotar primero**, retirar el archivo de la rama publicada, inspeccionar historial Git/CI/publicación, y asegurar despliegues sin secretos. El borrado de un archivo no invalida secretos que ya hayan estado expuestos. **No realizar borrado destructivo ni reescritura de historial desde esta PR.**

### SEC-078-11 — P2 — secretos temporales en memoria JVM/JNI/Rust

**Evidencia:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteSessionVault.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteSessionVault.kt#L33-L93) convierte tokens a `String` y los devuelve mediante `Array<String>`; [`native/steam-lite/src/vault.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/vault.rs#L39-L119) hace copias JNI hacia `String` Rust; [`native/steam-lite/src/auth.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/auth.rs#L60-L75) almacena `DepotCredential` clonable en memoria. Las matrices de bytes descifradas se limpian explícitamente, pero las cadenas JVM y copias intermedias no son limpiables de modo confiable.

**Impacto:** exposiciones bajo un modelo de amenaza de compromiso del proceso/volcado de memoria, no equivalentes a un token escrito en texto plano a disco. No se ha obtenido ningún volcado.

**Acción:** minimizar clones y tiempo de vida de credenciales, evaluar `zeroize` para buffers Rust cuando sea viable, no registrar dumps en producción y auditar comportamiento post-logout.

## 2. Controles de Steam Lite observados (no confundir con garantía de seguridad)

- **Cifrado local:** [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteSessionVault.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteSessionVault.kt#L26-L121) — AES/GCM/NoPadding, clave de 256 bits en Android Keystore, IV aleatorio de 12 bytes, tag GCM de 128 bits, escritura atómica, límites de tamaño, `noBackupFilesDir`, eliminación de registro y alias.
- **Aislamiento de interfaz:** [`native/steam-lite/src/auth.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/auth.rs#L28-L75) y [`native/steam-lite/src/vault.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/vault.rs#L83-L119) — el refresh token no figura en `AuthSnapshot` ni en el JSON serializado, aunque el **QR de autenticación sí** se expone de forma transitoria a la UI para renderizarse.
- **Desvinculación y generación:** [`native/steam-lite/src/auth.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/auth.rs#L302-L318) invalida sesión/generación y cancela; [`app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteEngine.kt`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/java/com/harvey/pcruntimeparaandroid/data/steamlite/SteamLiteEngine.kt#L232-L249) enlaza esa operación con el borrado del almacén local.
- **Errores estables:** [`native/steam-lite/src/auth.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/auth.rs#L117-L131) usa códigos fijos; [`native/steam-lite/src/depot.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/depot.rs#L19-L28) y [`native/steam-lite/src/cdn_pilot.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/cdn_pilot.rs#L91-L140) usan marcadores/contadores sin imprimir tokens o claves.
- **Restricciones observadas de comunicación:** [`native/steam-lite/src/cdn_pilot.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/cdn_pilot.rs#L760-L816) selecciona servidores de CDN que anuncian HTTPS; [`native/steam-lite/src/lib.rs`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/native/steam-lite/src/lib.rs#L149-L171) inicializa el verificador TLS de la plataforma Android para Steamroom. No se capturó el tráfico ni se verificó la cadena de todas las dependencias Rust/Java; **no declarar TLS end-to-end certificado por esta auditoría**.
- **Permisos:** [`app/src/main/AndroidManifest.xml`](https://github.com/HarveyYasuo/AndroidPC/blob/feature/androidpc-privacy-links-078/app/src/main/AndroidManifest.xml#L1-L39) declara INTERNET, ACCESS_NETWORK_STATE y VIBRATE sin permisos sensibles de lectura global de archivos en el manifiesto base examinado. No sustituye inspección del **merged manifest** de dependencias.

## 3. Verificaciones pendientes para cerrar hallazgos

1. Inspeccionar **AAB Release real** (sin publicar): secretos en DEX/resources, identificadores Ads, manifest fusionado, `android:debuggable`, firma, network security config, dependencias nativas y permisos reales.
2. Ejecutar `./gradlew testDebugUnitTest` y `./gradlew assembleRelease` con el entorno Android SDK correcto; ejecutar `cargo test` para `native/steam-lite`, más pruebas instrumentadas del vault, borrado, restauración y revocación en Android 8/11/12/15+.
3. Probar QR y reconexión en red controlada sin capturar ni registrar credenciales reales: verificar TLS, dominios, rechazos de certificado, redirecciones y eliminación después de logout.
4. Inyectar **solo tokens falsos** en salidas simuladas de Wine y comprobar que no aparecen en logcat, `filesDir/logs`, telemetría, copias de seguridad ni archivos compartidos.
5. Test de consentimiento: desactivación con cola pendiente, red caída, upload concurrente, cancelación, retención y borrado definitivo.
6. Auditoría de SDKs transitivos (AdMob/UMP, rustls-platform-verifier, Steamroom, etc.) y reconciliación con Data Safety y política de privacidad pública. Especificar telemetría y asesor IA si continúan activos.
7. Validar que la vista de Steam no genere capturas de QR involuntarias y que el token no termine en logs de fallos, dumps o servicios de terceros.
8. No publicar Steam Lite CM/PICS/CDN hasta resolver además el **bloqueo contractual de Valve** documentado en `docs/VALVE_PERMISSION_REQUEST_078.md`.

## 4. Criterios objetivos de cierre

- [ ] AAB/CI rechaza cualquier clave secreta incrustada; credenciales presuntamente comprometidas rotadas.
- [ ] Telemetría desactivada o con endpoint propio verificado, minimización y revocación efectiva.
- [ ] Sin líneas de stdout no saneadas en logcat Release ni en exportaciones de diagnósticos.
- [ ] Copias cloud y transferencias excluyen logs/telemetría, verificadas por prueba real.
- [ ] Pipeline Release rechaza firma Debug y comprueba metadatos/certificados.
- [ ] Matriz de pruebas de Steam Guard / Keystore / logout / reconexión sin tokens reales en evidencias.
- [ ] Política de privacidad + Play Data Safety corresponden al **binario** y al backend realmente desplegados.
- [ ] Dependencias y transporte verificados en ejecución.
- [ ] Resolución contractual Valve **separada** de esta auditoría técnica.

## 5. Referencias de seguridad

- Android — Auto Backup: https://developer.android.com/identity/data/autobackup
- Android — Network Security Configuration: https://developer.android.com/privacy-and-security/security-config
- Android — Security Best Practices: https://developer.android.com/privacy-and-security/security-best-practices
- OWASP MASWE-0005 (sensitive logging): https://mas.owasp.org/MASWE/MASVS-STORAGE/MASWE-0005/
- OWASP MASWE-0001 (sensitive storage): https://mas.owasp.org/MASWE/MASVS-STORAGE/MASWE-0001/

**Estado:** auditoría estática documentada, corrección pendiente. Ninguna de las conclusiones implica vulneración confirmada de cuentas Steam; los hallazgos son condiciones observables del código y riesgos de producción sujetos a pruebas.


---

## Actualización de mitigación — 15 de noviembre de 2026

La auditoría original conserva los hallazgos históricos; el estado actual de
mitigación se documenta en [TELEMETRY_LOG_HARDENING_078.md](./TELEMETRY_LOG_HARDENING_078.md):

- **SEC-078-02: mitigación aplicada en código, pendiente QA.** La telemetría
  queda suspendida de manera explícita, sin transporte de red ni colección
  efectiva; los futuros serializadores minimizan datos.
- **SEC-078-03: mitigación parcial aplicada en código, pendiente QA.** Se
  elimina el espejo completo de salida Wine a logcat, se filtra la salida
  dirigida a UI/disco y la lectura de registros antiguos. Un filtro por
  patrones no garantiza eliminar cualquier posible secreto desconocido.
  Los registros históricos permanecen hasta borrado voluntario desde Ajustes.
- **SEC-078-04: reglas XML corregidas, pendiente prueba real.** Logs y cola de
  telemetría quedan excluidos de copias/transferencias configuradas.
- **SEC-078-06: mitigación aplicada para telemetría suspendida.** La desactivación
  purga la cola, y la versión actual no tiene emisor de red. No se ha auditado
  una hipotética reactivación ni las carreras de un cliente futuro.

**La calificación de salida sigue siendo BLOQUEADA.** Los demás hallazgos
—especialmente clave de DeepSeek en BuildConfig, firma Release sin keystore
propio, revisión del AAB real, exposición de secretos potenciales en el sitio
y contrato Valve— siguen pendientes. No interpretar estas mitigaciones
como una certificación de seguridad de AndroidPC.

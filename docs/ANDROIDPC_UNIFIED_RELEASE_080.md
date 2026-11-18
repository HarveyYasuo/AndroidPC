> **Actualización:** existe la candidata posterior `0.8.0-rc2` (versionCode 18), con preparación Wine y mouse optimizado. Ver [ANDROIDPC_STARTUP_POINTER_081.md](ANDROIDPC_STARTUP_POINTER_081.md). Este documento describe el estado previo `0.8.0-rc1`.

# AndroidPC 0.8.0-rc1 — candidata unificada para Google Play

**Estado: CANDIDATA, NO CERTIFICADA.**
Steam Lite es una función interna de **AndroidPC**, no una aplicación nueva ni un paquete independiente.

## Identidad e integración
- Una aplicación: `com.harvey.androidpc` (el mismo identificador de Google Play).
- `versionCode=17`; última versión del código de producción anterior `versionCode=16`.
- `versionName=0.8.0-rc1`, para señalar que falta validación integral.
- El acceso a Steam Lite sigue dentro del menú principal y comparte biblioteca Room, verificación de instalaciones, Wine/Box64 y ejecutor de juegos.
- Los siete modos de controles siguen incluidos: Clásico, Carbón, Neón, Bandas, Consola, Arcade y Cine.
- No se elimina ni migra destructivamente ninguna base Room, perfil, carpeta de juegos o sesión cifrada.

## Correcciones incluidas
- **Firma de Release:** si falta keystore de carga completo, ya no se reemplaza por la clave Debug. El script de release aborta si no hay configuración, comprueba firma JAR en el AAB y presencia de `libsteam_lite.so`.
- **Claves de DeepSeek:** Release y Benchmark contienen `DEEPSEEK_API_KEY=""`. Se permite la clave solo en Debug local (no distribuible); `EngineAdvisor` cae al algoritmo local sin clave. Una futura IA remota pública requiere backend y gestión de claves fuera de la app.
- **Interfaz de botones:** la barra Space ya no muestra un código hexadecimal fijo; los controles de ratón usan subtítulos cortos y elipsis para evitar recortes.
- **Textos Steam Lite:** reflejan que los títulos y las descargas autorizadas se gestionan dentro de AndroidPC, no en otra app.

## Cómo generar la compilación integrada (PowerShell)

1. Cambiar a `feature/androidpc-unified-release-080`.
2. Descargar el artifact `steam-lite-arm64-v0.7.8.zip` correspondiente a una compilación Rust verificable (p. ej. la CI de PR #28; el código Rust de esta rama se mantiene igual).
3. Configurar firma de carga de Google Play con `keystore.properties` (no versionado) o `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
4. Ejecutar:

```powershell
git fetch origin
git switch --track origin/feature/androidpc-unified-release-080
.\scripts\build-androidpc-unified-release.ps1 -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

El script corre pruebas JVM, compila APK Release y AAB Release, comprueba la biblioteca ARM64 y verifica firma. Requiere JDK, Android SDK 37, Gradle y dependencias locales. Si la rama ya existe localmente, usar `git switch feature/androidpc-unified-release-080` y `git pull --ff-only origin feature/androidpc-unified-release-080`. El AAB resultante se encuentra en `app/build/outputs/bundle/release/app-release.aab`.

**Importante:** un APK firmado con la clave de carga puede no reemplazar el APK de Google Play (firmado por Play App Signing). No desinstalar para sortear errores de firma ni borrar datos del usuario.

## Bloqueos de publicación pendientes

- [ ] Compilación AAB Release realmente terminada y prueba JVM con Android SDK 37.
- [ ] Ensayo en Android real: arranque limpio, actualización desde Play en canal interno, Wi-Fi/móvil, reinstalación NO destructiva, cifrado Steam Guard, biblioteca, depots, descarga y reanudación, Wine/Box64 y siete controles.
- [ ] Validar dependencias, AAB, manifiesto fusionado, arquitectura ARM64, alineación nativa de 16 KB y credenciales ausentes en DEX/resources.
- [ ] Confirmar Data Safety/Ads de Play Console y enlaces a política de privacidad con el **AAB real** (no los textos históricos de `docs/PUBLICACION_PLAY.md`).
- [ ] Reconciliar datos mínimos, consentimiento AdMob/UMP y funcionamiento de políticas.
- [ ] Evaluar respuesta escrita de Valve respecto de Steam CM/PICS/CDN, distribución con publicidad y marca. Ticket `HT-HFDF-M9JW-5VRY` enviado, respuesta pendiente. **No se presupone autorización.**
- [ ] Completar pruebas de regresión y revisar la ficha Play antes de considerar `0.8.0` estable.

## Gestión Git

Esta candidata se crea **sobre PR #28**, que a su vez depende de PR #27 y del conjunto de PR apiladas de Steam Lite. Evitar fusionar a `main` saltándose la revisión de dependencias entre ramas. Para ahorrar los minutos restantes de GitHub Actions, preparar y validar localmente antes de abrir otra PR que lance CI. La rama no se publica automáticamente ni cambia Google Play.

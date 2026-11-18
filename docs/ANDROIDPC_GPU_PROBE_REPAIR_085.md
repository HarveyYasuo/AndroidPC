# AndroidPC 0.8.0-rc5 — reparar verificadores GPU sin reinstalar Wine

**Paquete único:** `com.harvey.androidpc` (Steam Lite sigue integrado).
**Versión:** `0.8.0-rc5`, `versionCode=21`.
**Estado:** candidata de pruebas, sin compilación Android ni prueba física confirmada en esta rama.

## Motivo del bloqueo

En una instalación creada antes de `0.8.0-rc4`, puede existir Wine/Box64
sin los ejecutables `/usr/bin/vulkaninfo` y `/usr/bin/glxinfo`.
También puede ocurrir un **falso negativo**: `glxinfo` es un enlace
simbólico que solo se resuelve correctamente dentro de PRoot. La
candidata deja de usar `File.isFile` para rechazar el sondeo y ejecuta
los comandos directamente en el invitado.

En modo GPU estricto se rechaza cualquier intento de ejecutar un juego
si no se puede comprobar que Vulkan/OpenGL del **guest** use GPU real.
Esto es distinto de detectar `llvmpipe`: una herramienta ausente no
demuestra que no exista GPU, y una herramienta instalada no proporciona
por sí misma un controlador gráfico acelerado.

## Solución en la aplicación

1. Abrir **Motores y descargas**.
2. Pulsar **Preparar verificación GPU**.
3. AndroidPC comprueba ambos ejecutables dentro de PRoot (incluidos
   los enlaces simbólicos). Si faltan o no son ejecutables, ejecuta únicamente
   `apt-get install -y --no-install-recommends vulkan-tools mesa-utils`
   dentro del RootFS existente; si falla una vez, actualiza los índices
   de APT y reintenta. Requiere conexión y repositorios apt funcionales.
4. Al terminar, la app muestra **Herramientas GPU listas**. Volver a
   **Biblioteca** e intentar arrancar el juego.

La reparación no reinstala Wine/Box64/RootFS, no reinstala juegos,
no cambia la clave de Steam, no elimina prefijos ni repara el driver GPU.
No se ejecuta automáticamente una descarga al pulsar Jugar.

## Qué esperar después

- `[GPU] VULKAN: <nombre>` o `[GPU] OPENGL: <nombre>`:
  la herramienta de diagnóstico encontró un adaptador gráfico aceptado.
  Probar en dispositivo si realmente se usa durante la ejecución.
- `[GPU] ... llvmpipe/lavapipe`, `GPU no confirmada`:
  la política GPU obligatoria bloquea el juego. Hacen falta cambios
  adicionales en el controlador/puente gráfico utilizado por Wine.
  **No activar software fallback**.
- Falla APT: revisar conexión, DNS y fuentes `apt`; copiar las líneas
  de error del registro `gpu-probe-setup`, sin reinstalar juegos.

**Importante:** Xvfb puede exponer únicamente OpenGL por software.
Aun después de instalar `glxinfo`, es posible que la prueba OpenGL
rechace el entorno. Vulkan solo puede pasar si el controlador móvil
real es accesible desde el entorno usado por Wine. Esta reparación
no añade por sí misma un bridge de Vulkan Android↔Linux.

## Compilación local (sin CI)

```powershell
git fetch origin
git switch --track origin/feature/androidpc-gpu-probe-repair-085
.\gradlew.bat :app:compileDebugKotlin :app:compileReleaseKotlin :app:testDebugUnitTest --no-daemon

.\scripts\build-androidpc-unified-release.ps1 `
  -ArtifactZip "$env:USERPROFILE\Downloads\steam-lite-arm64-v0.7.8.zip"
```

Si la rama ya existe, usar `git switch feature/androidpc-gpu-probe-repair-085`
y `git pull --ff-only origin feature/androidpc-gpu-probe-repair-085`.
Verificar que `versionCode=21` sea mayor que el más alto registrado en
Google Play antes de crear una versión de prueba interna.

## Verificaciones pendientes

- [ ] Compilación Kotlin Debug y Release, JUnit.
- [ ] Ejecución real de la instalación de los diagnósticos con Internet.
- [ ] Comprobación de que los dos binarios existen después de instalar.
- [ ] Intento de ejecutar Avakin Life; rechazar llvmpipe, aceptar
      únicamente GPU hardware cuando realmente sea visible.
- [ ] Confirmar que ningún archivo Wine, prefijo, biblioteca o depot
      de Steam Lite es eliminado por el nuevo procedimiento.
- [ ] Pruebas de actualización sin desinstalar desde el paquete Play.
- [ ] Revisión de las cuestiones contractuales con Valve y Data Safety.

No publicar en producción hasta comprobar la ruta gráfica real.

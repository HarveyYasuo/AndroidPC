# Steam Lite 0.7.2 — estabilización de instalación y recuperación

## Contexto

Steam Lite es un prototipo aislado dentro de AndroidPC. La 0.7.1 ya
permitió comprobar en un dispositivo real la instalación de Avakin Life
(AppID 3165680, depot 3165681) con 62 archivos y 345.800.173 bytes,
sin volver a descargar ni copiar esos datos. **La ejecución de juegos
corresponde al WineManager y al runtime existente de AndroidPC**;
Steam Lite no implementa una segunda pila Wine/Box64 ni reemplaza
DeviceDetector, EngineCompatibilityEvaluator o GameScanner.

## Cambios de estabilización

### Recuperación de staging tras cierre del proceso

En 0.7.1, una interrupción abrupta durante `copying` podía dejar
`files/steam-lite-installations/<AppID>/.public-windows.stage`,
bloqueando el siguiente ensamblado.

En 0.7.2, al autorizar **Crear copia** después de volver a planificar:

1. Se revalidan las autorizaciones PICS, manifests y contenido de **todos**
   los depots seleccionados antes de usar el staging.
2. Se inspecciona el árbol de staging ya existente. Solo se aceptan
   rutas exactas de archivos del plan, sus directorios, archivos parciales
   conocidos y el pequeño registro de instalación.
3. Cada archivo completo del staging **se relee con búfer de 64 KiB**:
   debe coincidir en tamaño y SHA-1. Solo entonces puede reutilizarse.
4. Los archivos parciales reconocidos de rutas pendientes se descartan
   y se reconstruyen desde los depots verificados. No se considera válido
   un archivo incompleto.
5. Cualquier symlink, archivo ajeno, ruta ambigua o archivo completo
   modificado detiene la recuperación **sin borrar contenidos inesperados**.
6. El espacio requerido para el siguiente intento se calcula sobre los
   **bytes aún por copiar**, más una reserva de 256 MiB. Los archivos
   previamente publicados en staging no se contabilizan de nuevo.
7. Los nuevos contadores `filesReused` y `bytesReused` distinguen
   la recuperación de la copia nueva. El total se publica solo después
   de completar el proceso de verificación y publicación atómica.

Los datos originales de los depots y la instalación final ya publicada
no se sobrescriben. Una cancelación normal durante copia mantiene el
comportamiento de limpieza de staging anterior; la recuperación descrita
se destina principalmente a un cierre abrupto del proceso. Si falla
porque hay archivos inesperados o corruptos, **no se ejecuta una
eliminación automática destructiva**. La limpieza manual guiada de esos
casos sigue pendiente.

### Cancelación de verificación de integridad

La verificación SHA-1 de cada archivo completo consulta cancelación/
vigencia de sesión antes de cada lectura de 64 KiB. Esto reduce el
tiempo en que una verificación de archivos grandes puede ignorar una
cancelación de usuario. No convierte por sí solo la lectura en asíncrona
ni garantiza tiempo de respuesta de almacenamiento.

### Pruebas automatizadas

- Dos depots ficticios con un archivo idéntico compartido: deduplicación
  y tamaño total del plan.
- Recuperación de archivo ya verificado, borrado exclusivo de un parcial
  conocido, y presupuesto restante de almacenamiento.
- Rechazo de contenido inesperado, corrupto y symlinks sin eliminarlos.
- Interrupción del hashing de un archivo de varios bloques.
- Interrupción de revalidación de comprobantes, conservando los originales.
- Regresión de tests de autenticación, CDN, instalación, índice y PE.

Los tests sintéticos **no prueban todavía un ensamblado real multidepot**
en Android, ni la ejecución de juegos en Wine/Box64.

## Seguridad y límites

- Se mantiene Steam Guard, la autorización real de Steam, comprobación de
  manifest/depot exactos, validación SHA-1 y publicación sin reemplazo.
- No se descargan depots por suposición ni se eluden DRM o licencias.
- Los archivos instalados y los recibos siguen en almacenamiento privado.
- En el directorio temporal se permiten como máximo 100.000 entradas
  al escanearlo; se rechazan archivos especiales y enlaces simbólicos.
- La fase no cambia la selección de motores, drivers, perfil gráfico o
  ejecución: eso permanece en AndroidPC.

## Criterios de validación y prueba

1. `cargo fmt --check`, `cargo test` en host.
2. Compilar Rust ARM64/API26 y verificar símbolos JNI exportados.
3. Construir Kotlin/Compose con SDK 37 (si CI no tiene SDK, requiere
   compilación local antes de distribuir el APK).
4. En Android, conservar la instalación existente y repetir
   «Verificar instalación de 1 depot, sin copiar»; confirmar
   `existing_verified` sin duplicaciones.
5. Ensayo de interrupción y recuperación solamente en un **nuevo**
   ensayo autorizado, evitando borrar la instalación actual. Confirmar
   contadores de recuperados/copias nuevas y contenido final.
6. Ensayo multidepot real solo cuando la cuenta posea acceso autorizado
   a más de un depot relevante; confirmar duplicados y conflictos.

No fusionar a `main` hasta completar los controles de integración y
regresión de producción. La 0.7.2 es una **versión experimental**.

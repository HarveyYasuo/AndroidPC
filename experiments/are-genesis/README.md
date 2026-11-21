# ARE Genesis

ARE es un experimento independiente y una biblioteca Rust para registrar componentes adaptables. Las dos operaciones de demostración suman intensidades de una imagen de 8 bits o cuentan los píxeles con intensidad mayor que 127. El agente puede investigar en varias rondas, generar una implementación Wasm y corregirla si la validación la rechaza. El núcleo controla las pruebas, el intercambio de la instancia activa y la recuperación.

## Ejecutar en Windows

Requiere Rust 1.97 o superior y MSVC Build Tools con Windows SDK.

~~~powershell
cd experiments/are-genesis
cargo build --locked
.\target\debug\are.exe discover
.\target\debug\are.exe adapt --provider mock
.\target\debug\are.exe status
.\target\debug\are.exe benchmark
.\target\debug\are.exe export-report --out "$env:LOCALAPPDATA/ARE/Genesis/report"
.\target\debug\are.exe rollback
~~~

`adapt` ejecuta una misma entrada antes y después de decidir. El JSON muestra el PID, los dos módulos y sus resultados. Una segunda invocación de `status` abre SQLite y revalida el módulo confirmado. Si la activación se rechaza, el JSON conserva el motivo y el módulo que sigue en uso. El proveedor `mock` genera una variante reproducible de cuatro bytes por iteración y está identificado en todo informe.

La base vive por defecto en `%LOCALAPPDATA%\ARE\Genesis` en Windows, fuera del repositorio sincronizado. En otros sistemas utiliza el directorio de estado XDG o `~/.local/state/are-genesis`. `--state <directorio>` permite usar datos separados para pruebas. `--adapter simulated` cambia las observaciones a un perfil ARM sintético con otro identificador y otro checkpoint. El Wasm se ejecuta en el host real en ambos casos. El identificador del perfil se calcula con arquitectura, características técnicas, versión de SO y memoria total. Los contadores de memoria disponible y de proceso se consultan aparte.

Otros comandos son `run <archivo>` para una imagen cruda de hasta 65 536 bytes, `history --limit 10` para consultar experimentos y `diagnostics` para imprimir el informe local. `resume` vuelve a evaluar el objetivo interrumpido más reciente y lo enlaza con el experimento original. Acepta las mismas opciones de proveedor que `adapt`.

## Demostración con DeepSeek

Configura `ARE_API_KEY` en el entorno de PowerShell. Este ejemplo permite ingresar la clave sin mostrarla en la consola.

~~~powershell
$env:ARE_API_KEY = Read-Host -MaskInput 'Clave de DeepSeek para ARE'
$env:ARE_CHAT_URL = 'https://api.deepseek.com/chat/completions'
$env:ARE_MODEL = 'deepseek-flash'
$areState = Join-Path $env:LOCALAPPDATA 'ARE/Genesis/deepseek'
.\target\debug\are.exe --state $areState adapt --provider chat --allow-remote
.\target\debug\are.exe --state $areState export-report --out (Join-Path $areState 'report')
.\target\debug\are.exe --state $areState --component count-bright host-demo --provider chat --allow-remote --attempts 2
Remove-Item Env:ARE_API_KEY
~~~

El proveedor usa Chat Completions sin herramientas remotas. `--allow-remote` autoriza enviar el objetivo y las observaciones técnicas elegidas, como arquitectura y características de CPU, la línea base Wasm y resultados agregados de experimentos. Mantén el objetivo libre de información sensible. Las credenciales se leen de `ARE_API_KEY` para el encabezado de autenticación y no se guardan en la base ni en los informes. El proveedor remoto puede generar cargos. El modo simulado funciona sin red. [DeepSeek Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/)

## Registrar un componente y ejecutar el host

La aplicación construye un `Component` con identidad y versión, semántica de la operación, objetivo y restricciones, línea base WAT, referencia nativa y entradas independientes de validación y rendimiento. Entrega el registro a `Core::open`. La misma ABI acotada sirve a ambas demostraciones: un búfer de hasta 64 KiB y un resultado `u32`. Cada componente nuevo tiene su propio historial y checkpoint. El de suma conserva la clave de estado anterior.

Los `ObservationTool` registrados por el host ofrecen capacidades autorizadas de solo lectura. El plan puede pedir datos nuevos en hasta tres rondas por intento y decidir que la evidencia es insuficiente. Una propuesta rechazada deja un error técnico y, cuando está disponible, un contraejemplo acotado. Si el modelo solicita reintentar y queda presupuesto, la siguiente propuesta recibe ese fallo y el WAT anterior. Los casos registrados deben ser sintéticos o aptos para compartir si se usa un proveedor remoto.

Si se agotó el presupuesto y el modelo pidió seguir, `host-demo --retry-from <id>` retoma el último rechazo con propuesta o revisión del mismo componente y perfil. Recupera su objetivo, fallo y WAT desde SQLite. Un error posterior que termine antes de generar o revisar un candidato deja esa evidencia disponible.

`Core::live` entrega al host un manejador para ejecutar consultas mientras el agente investiga y valida. Solo el núcleo puede confirmar una adaptación. El manejador permite una reversión solicitada por el operador y recupera automáticamente una versión validada si una llamada contradice el oráculo. `host-demo` informa cuántas solicitudes terminaron durante la adaptación, la revisión de cada respuesta y el diagnóstico. El proveedor `mock` histórico está preparado para la suma. La prueba local del segundo componente usa un servidor simulado e identifica los fallos inyectados.

## Núcleo y validación

| Módulo | Responsabilidad |
| --- | --- |
| `core` | Orquesta observación, propuesta, validación, revisión, activación y recuperación. |
| `component` | Contrato y capacidades que registra la aplicación. |
| `runtime` | Instancia en servicio, activación sincronizada y recuperación. |
| `environment` | Inventario del host y adaptador sintético. En Windows consulta nombres de GPU mediante DXGI. |
| `provider` | Peticiones JSON, validación de respuestas y límites de llamadas, tiempo y tokens. |
| `experiment` | Comparación exacta con una referencia Rust y benchmark con mediciones pareadas. |
| `sandbox` | ABI Wasm, validación estructural, límites y ejecución sin servicios del host. |
| `memory` | Checkpoints, artefactos con SHA-256, historial y eventos de recuperación en SQLite. |
| `main` | CLI y exportación JSON/Markdown. |

El ABI entrega al módulo bytes desde el desplazamiento cero de una memoria Wasm de 64 KiB. El módulo exporta esa memoria y `run(i32) -> i32`. El supervisor limita tamaño, anidamiento, funciones y locales antes de instanciar. Rechaza importaciones y secciones como `start`, tablas y segmentos de datos. No enlaza WASI, red, sistema de archivos, hardware ni procesos. El límite por llamada es de dos millones de unidades de combustible y tres ticks de 10 ms. La ejecución se aísla con Wasmtime en el mismo proceso del host. El prototipo confía en la implementación del motor y aún carece de un proceso de aislamiento adicional para compilación. [Límites de ejecución de Wasmtime](https://docs.wasmtime.dev/api/wasmtime/struct.Config.html)

La salida se compara con el oráculo registrado en casos independientes (98 para la suma y 102 para el conteo). El benchmark calienta ambas variantes y alterna el orden durante nueve rondas con cargas elegidas por el host. Mide copia al invitado, configuración de límites y ejecución del módulo. Las demostraciones exigen una mediana al menos 10% menor, siete rondas más rápidas y combustible máximo igual o menor. Los resultados comparan módulos en el mismo perfil. No representan un aumento de rendimiento de AndroidPC ni incluyen el coste de la verificación Rust de cada llamada de servicio.

Una variante aprobada se instancia de nuevo y pasa una comprobación adicional. SQLite confirma artefacto, resultado y checkpoint en una transacción. Después el núcleo intercambia el módulo en el proceso vivo. La versión anterior queda disponible para `rollback`. Las llamadas en vivo comprueban el resultado con el oráculo y revierten ante una trampa o una diferencia. En el arranque se valida el hash y el comportamiento del artefacto activo. La sesión se recupera desde el último checkpoint confirmado, incluso si se terminó el proceso entre pasos.

El límite por sesión es de dos experimentos, con hasta tres rondas de investigación, una propuesta y una revisión por experimento. El proveedor solicita hasta 2 048 tokens de salida por petición y contabiliza el presupuesto de sesión con el uso reportado. Cuando falta el contador, carga 2 048 tokens como estimación y lo indica en el diagnóstico. La petición puede bloquear hasta 75 s el hilo de adaptación. Ctrl+C detiene la evaluación o impide activar el módulo una vez devuelta la petición en curso. No hay reintentos de transporte automáticos.

## Pruebas locales

~~~powershell
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked -- --test-threads=1
~~~

Las pruebas automatizadas usan proveedor simulado o una API HTTP de prueba en loopback. Incluyen respuestas inválidas, WAT inválido, importaciones prohibidas, un bucle sin fin, resultados incorrectos, activación, reversión y recuperación tras matar el proceso durante una petición. Los ejemplos del directorio `examples/` identifican de forma explícita el proveedor y el entorno que los generaron.

## Resultados observados en ARE 0.1.0

| Informe | Proveedor y entorno | Entrada | Mediana base | Mediana candidata | Resultado |
| --- | --- | ---: | ---: | ---: | --- |
| [DeepSeek](examples/deepseek/diagnostics.md) | Modelo real, Windows x86-64 | 8 191 bytes | 13 012 ns | 5 475 ns | Aceptado, 98 casos exactos |
| [Windows](examples/local/diagnostics.md) | Proveedor simulado, Windows x86-64 | 32 767 bytes | 42 312 ns | 13 675 ns | Aceptado, 98 casos exactos |
| [Perfil ARM](examples/simulated/diagnostics.md) | Proveedor y perfil simulados en Windows | 32 767 bytes | 42 687 ns | 13 812 ns | Aceptado, 98 casos exactos |

La ejecución real completó tres llamadas con 1 510 tokens reportados. La variante de DeepSeek redujo la mediana un 57,9%, ganó nueve de nueve rondas y usó 67 605 unidades de combustible frente a 114 680. El checkpoint se volvió a cargar en otro proceso. Una copia de la base de la sesión real también conservó la reversión al reiniciar. Cada fila se compara con su propia línea base, bajo su carga y su perfil.

## Adaptador AndroidPC en ARE 0.2.0

### Agente gráfico por ADB

El [manual de ARE Cloud](CLOUD.md) describe el coordinador local, las sesiones con credencial temporal y la conexión de los ejecutores ADB y Firebase QA.

`androidpc agent` usa el proveedor real para elegir una sonda de un conjunto acotado. El supervisor valida cada solicitud y solo invoca la instrumentación `com.harvey.androidpc.areqa.test` en el dispositivo ADB que indicó el operador. El APK de QA se compila con `-PandroidpcAreGpuTest=true`, que usa un paquete separado y una firma de depuración sin alterar la variante normal. La propiedad `-PandroidpcFirebaseGpuAssets=build/firebaseGpuAssets` permite incluir los archivos ya verificados de Turnip para la instrumentación local. No inicia una matriz en la nube.

~~~powershell
# Desde el repositorio, con los assets de QA ya preparados si se usa Turnip.
./gradlew.bat -PandroidpcAreGpuTest=true -PandroidpcFirebaseGpuAssets=build/firebaseGpuAssets :app:assembleQa :app:assembleQaAndroidTest
# Después de verificar los identificadores e instalar los dos APK aislados:
cd experiments/are-genesis
./target/debug/are.exe --state <directorio-qa> androidpc agent --adb <ruta-adb> --device <id-adb> --allow-driver panvk-kbase --allow-driver dd-turnip --allow-remote
~~~

Configura `ARE_CHAT_URL`, `ARE_MODEL` y, para DeepSeek, `ARE_API_KEY` como en la demostración general. Sin `--reuse` la sesión es ciega, incluso si hay informes locales. `--reuse <id>` solo habilita evidencia de esa sesión tras volver a comprobar la identidad Vulkan; los resultados gráficos requieren además coincidencia de runtime y controlador. Cada decisión y resultado se persiste en una tabla separada del historial de Logcat.

El inventario distingue binarios empaquetados, componentes instalados y entorno listo. Con `--allow-prepare`, el supervisor permite una sola operación `prepare_runtime` para completar la receta DXVK en `com.harvey.androidpc.areqa`. Usa los activos del catálogo, Ubuntu Noble por HTTPS con índices firmados y las marcas de los instaladores existentes. Omite los pasos válidos y comprueba PRoot ARM64, Box64, Wine y las dependencias de Xvfb antes de habilitar las pruebas gráficas. La operación puede descargar paquetes de Ubuntu. Los archivos grandes disponibles localmente se pueden empaquetar y verificar sin descargarlos otra vez.

~~~powershell
$assets = ./scripts/prepare-firebase-gpu-assets.ps1 -ForAre -WineArchivePath ./dist/drivers/wine10-android-35-p3.tgz
./gradlew.bat -PandroidpcAreGpuTest=true "-PandroidpcFirebaseGpuAssets=$assets" :app:assembleQa :app:assembleQaAndroidTest
~~~

Al ejecutar el agente, añade `--allow-prepare --minutes 32` para autorizar el aprovisionamiento de QA. Si se interrumpe, `--resume <id>` inicia una sesión enlazada y revalida el entorno actual. Los componentes instalados y las descargas parciales quedan en el paquete de QA. Vulkan nativo o un inventario listo son evidencia parcial. La confirmación independiente exige identidad física, lectura D3D11, 16 presentaciones y ambos colores en Xvfb. El backend ADB es el único implementado.

`androidpc assess` lee el Logcat de una instrumentación que ya se ejecutó y consulta el historial local. Identifica Vulkan de Android, preparación del runtime, Vulkan de PRoot, arranque del prefijo Wine, lectura de ambos colores en Direct3D 11, llamadas a `Present` y presentación efectiva en Xvfb. El resultado de `vkcube` y las capturas directas de X11 se registran como evidencia auxiliar.

~~~powershell
cd experiments/are-genesis
cargo build --locked
# Logcat completo descargado de Firebase. Usa el identificador real de los APK.
.\target\debug\are.exe androidpc assess .\logcat.txt --source firebase --build abb01f1 --record
.\target\debug\are.exe androidpc history
# Analizar el log disponible de la instrumentación ya ejecutada por ADB.
adb logcat -d -v threadtime -s 'AndroidPC-TestLab:I' '*:S' |
  .\target\debug\are.exe androidpc assess - --source adb --build abb01f1
~~~

El adaptador usa el último encabezado `Dispositivo …, API …` y su PID. El análisis físico necesita el tag `AndroidPC-TestLab` en formato `threadtime`. Un recorte con varios PID y sin encabezado requiere separar los registros. `--source excerpt` permite analizar fragmentos, incluidos mensajes sin prefijo de Logcat. `--source simulated` identifica evidencia sintética. La procedencia física y el build son declaraciones del operador. El adaptador conserva los campos técnicos y la huella de la entrada seleccionada al usar `--record`.

El importador admite hasta 8 MiB y analiza localmente las líneas de AndroidPC. Para archivos mayores, conserva solo el tag antes de importarlos. El lector también corrige la doble codificación de acentos que puede aparecer en exportaciones de la consola.

Una referencia exige una sesión con encabezado y resultado final del instrumento, señal explícita del framebuffer, todas las fases aprobadas y coincidencia entre el adaptador Direct3D, el dispositivo de PRoot y el proveedor Vulkan de Android. Las referencias se buscan por ID numérico de proveedor y chip, versión Vulkan de Android, nivel de API y mismo build de QA. Un ICD, nombre de GPU invitada o DXVK distinto descarta el caso anterior si la versión actual se conoce. La pantalla de un teléfono nuevo se confirma con su propia sonda. Cuando las referencias compatibles coinciden en el controlador, ARE puede sugerir probarlo primero.

El siguiente paso aparece en `next`. Si hay una falla explícita, dirige la comprobación a esa fase. Si el registro disponible es un fragmento que ya contiene resultados finales o capturas, sugiere recuperar el Logcat completo de la misma prueba. El adaptador opera localmente con reglas verificables y conserva habilitado el proveedor del experimento Wasm en los comandos originales.

### Validación disponible

| Extracto real | Resultado del adaptador |
| --- | --- |
| [OnePlus 10T](examples/androidpc/oneplus-10t-capturas.txt) | Las capturas de ambos colores coinciden. Para registrar una referencia recupera la ejecución completa. |
| [Pixel 8](examples/androidpc/pixel-8-cierre.txt) | Se observa el cierre exitoso. Faltan los pasos iniciales en el extracto. |
| [OnePlus 11](examples/androidpc/oneplus-11-presentacion.txt) | Se detecta el rechazo de la presentación DXVK y el control positivo de `vkcube`. La siguiente comprobación se concentra en Xvfb. |

Hay pruebas con sesiones sintéticas completas para comprobar la reutilización y la separación por chip, API, versión Vulkan y build. Las pruebas también cubren datos conflictivos, renderizadores de software, dispositivos con el mismo nombre, capturas auxiliares y registros con varios PID. Los fragmentos reales anteriores se conservaron sin completar campos ausentes.

### Una ejecución en un teléfono nuevo

Usa los APK de AndroidPC QA y de instrumentación preparados con los assets aislados para Firebase. La prueba abre la app, comprueba que los anuncios quedaron bloqueados y mide Vulkan en el dispositivo. El mensaje `ARE_ANDROIDPC_ROUTE` queda en Logcat como JSON y registra la ruta, su motivo, la ABI, el nivel de API y la identidad Vulkan.

| Ruta del JSON | Qué ejecuta |
| --- | --- |
| `known_model` | Conserva la prueba existente de los modelos conocidos. |
| `matching_reference` | Prueba el perfil del 10T en un teléfono de otro modelo cuando usa ARM64 nativo, API 34, Vulkan 1.1.128, proveedor `0x5143`, chip `0x07030002` y están presentes los archivos de QA. Prepara el runtime aislado y exige que PRoot vuelva a verificar Turnip y el chip antes de probar DXVK 3.0.2 y Xvfb. |
| `candidate_probe` | Para la Mali‑G57 MC2 observada en el Galaxy A14 5G, comprueba ARM64 nativo, API 34, Vulkan 1.1.177, proveedor `0x13b5` y chip `0x90930010`. Prueba el PanVK glibc del APK y exige que PRoot enumere ese chip con el controlador Mesa PanVK antes de ejecutar DXVK 3.0.2. |
| `discovery` | Termina después de registrar capacidades. En este recorrido un resultado verde significa que terminó el descubrimiento. |

`are androidpc assess` conserva la ruta en su informe. Una ruta de descubrimiento no puede convertirse en una referencia gráfica. Si se probó un perfil, ARE exige los resultados del sondeo y de la presentación en el mismo dispositivo. El perfil del 10T está fijado en el APK de QA de esta fase. Los perfiles adicionales se incorporarán a partir de pruebas físicas verificadas.

En `discovery`, las líneas `Vulkan Android` y `ARE_ANDROIDPC_ROUTE` bastan para completar el perfil técnico cuando coinciden. ARE toma el nivel de API de la ruta si falta el encabezado. Si encuentra una referencia exacta o un candidato respaldado por pruebas del controlador, genera `next.qa_probe` con el perfil, el controlador y las verificaciones pendientes en PRoot y DXVK/Xvfb. El Galaxy A04s Mali-G52 (`0x72120000`) tiene como candidato el PanVK kbase empaquetado, cuyo proyecto reportó pruebas en otro dispositivo Mali-G52. `--record` conserva el descubrimiento localmente y el plan queda pendiente de ejecución física. [Pruebas de PanVK kbase](https://github.com/zenithblue-oss/panvk-kbase-android/releases/tag/panvk-kbase-v26.3.1)

El 20 de noviembre de 2026, el Galaxy A14 5G físico con Android 14 (API 34) pasó la prueba `candidate_probe` de los APK de QA de `7666d4b`. El Logcat identifica la Mali‑G57 MC2 (`0x90930010`) y confirma al final los 16 `Present` de DXVK y ambos colores en Xvfb. Entre la selección del candidato y el cierre transcurrieron 6 min 36,484 s. La prueba solo llega a ese cierre después de verificar la GPU PanVK en PRoot. El APK reutilizó el controlador glibc ARM64 empaquetado y su hash fijo. [Pruebas de PanVK‑kbase v26.3.1](https://github.com/zenithblue-oss/panvk-kbase-android/releases/tag/panvk-kbase-v26.3.1)

Las dos líneas compartidas se guardaron en ARE como resultado parcial aprobado en presentación. Para registrar esa ejecución como referencia reutilizable, importa las líneas `AndroidPC-TestLab` de la misma prueba, desde `Dispositivo` hasta `4/4 DXVK presentó`.

## Contratos para extender la integración

| Adaptador | Contrato previsto |
| --- | --- |
| Windows, Android y Linux | `EnvironmentAdapter::discover` devuelve arquitectura, SO, capacidades de CPU, RAM y observaciones gráficas disponibles. Cada informe identifica el adaptador real o simulado. |
| GPU | Informe de API, familia de GPU, controlador y resultados de pruebas separadas de enumeración, renderizado y presentación. El adaptador usa APIs públicas del sistema. |
| AndroidPC y otros motores | Toma un perfil de prueba permitido y devuelve versiones, códigos de resultado, tiempo y evidencia de presentación. Las operaciones autorizadas las define el núcleo y se ejecutan en QA. |
| Cámara | Enumera combinaciones admitidas de tamaño, formato y frecuencia mediante la API del sistema. Una prueba de cámara requiere permiso explícito y devuelve métricas locales. |

El próximo paso es validar el recorrido de descubrimiento o reutilización en otro teléfono físico. Los adaptadores de Android y Linux requieren validación física. Conviene separar la compilación de Wasm en un proceso de mínimos privilegios antes de ampliar el lenguaje permitido y medir la latencia del servicio con la verificación incluida.

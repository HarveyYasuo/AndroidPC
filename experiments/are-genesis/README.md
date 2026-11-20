# ARE Genesis 0.1.0

ARE es un experimento independiente. El primer componente suma intensidades de una imagen de 8 bits. El agente puede elegir qué observar, generar una implementación Wasm y revisar su evaluación. El núcleo controla las pruebas y la activación.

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
Remove-Item Env:ARE_API_KEY
~~~

El proveedor usa Chat Completions sin herramientas remotas. `--allow-remote` autoriza enviar el objetivo y las observaciones técnicas elegidas, como arquitectura y características de CPU, la línea base Wasm y resultados agregados de experimentos. Mantén el objetivo libre de información sensible. Las credenciales se leen de `ARE_API_KEY` para el encabezado de autenticación y no se guardan en la base ni en los informes. El proveedor remoto puede generar cargos. El modo simulado funciona sin red. [DeepSeek Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/)

## Núcleo y validación

| Módulo | Responsabilidad |
| --- | --- |
| `core` | Orquesta observación, propuesta, validación, revisión, activación y recuperación. |
| `environment` | Inventario del host y adaptador sintético. En Windows consulta nombres de GPU mediante DXGI. |
| `provider` | Peticiones JSON, validación de respuestas y límites de llamadas, tiempo y tokens. |
| `experiment` | Comparación exacta con una referencia Rust y benchmark con mediciones pareadas. |
| `sandbox` | ABI Wasm, validación estructural, límites y ejecución sin servicios del host. |
| `memory` | Checkpoints, artefactos con SHA-256, historial y eventos de recuperación en SQLite. |
| `main` | CLI y exportación JSON/Markdown. |

El ABI entrega al módulo bytes desde el desplazamiento cero de una memoria Wasm de 64 KiB. El módulo exporta esa memoria y `run(i32) -> i32`. El supervisor limita tamaño, anidamiento, funciones y locales antes de instanciar. Rechaza importaciones y secciones como `start`, tablas y segmentos de datos. No enlaza WASI, red, sistema de archivos, hardware ni procesos. El límite por llamada es de dos millones de unidades de combustible y tres ticks de 10 ms. La ejecución se aísla con Wasmtime en el mismo proceso del host. El prototipo confía en la implementación del motor y aún carece de un proceso de aislamiento adicional para compilación. [Límites de ejecución de Wasmtime](https://docs.wasmtime.dev/api/wasmtime/struct.Config.html)

La salida se compara con la suma Rust en 98 casos de bordes, patrones y tamaños reproducibles. El benchmark mide lotes equivalentes, calienta ambas variantes y alterna el orden durante nueve rondas. Mide copia al invitado, configuración de límites y ejecución del módulo. Exige una mediana al menos 10% menor, siete rondas más rápidas y combustible máximo igual o menor. Los resultados comparan módulos en el mismo perfil. No representan un aumento de rendimiento de AndroidPC ni incluyen el coste de la verificación Rust de cada llamada de servicio.

Una variante aprobada se instancia de nuevo y pasa una comprobación adicional. SQLite confirma artefacto, resultado y checkpoint en una transacción. Después el núcleo intercambia el módulo en el proceso vivo. La versión anterior queda disponible para `rollback`. Las llamadas en vivo comprueban el resultado con el oráculo y revierten ante una trampa o una diferencia. En el arranque se valida el hash y el comportamiento del artefacto activo. La sesión se recupera desde el último checkpoint confirmado, incluso si se terminó el proceso entre pasos.

El límite por sesión es de dos experimentos, seis peticiones y 2 048 tokens de salida por petición. El presupuesto de sesión se contabiliza con el uso reportado. Cuando falta el contador, el núcleo carga 2 048 tokens como estimación conservadora y lo indica en el diagnóstico. Las peticiones son bloqueantes con un límite de 75 s. Ctrl+C detiene la evaluación o impide activar el módulo una vez devuelta la petición en curso. No hay reintentos de transporte automáticos.

## Pruebas locales

~~~powershell
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked -- --test-threads=1
~~~

Las pruebas automatizadas usan proveedor simulado o una API HTTP de prueba en loopback. Incluyen respuestas inválidas, WAT inválido, importaciones prohibidas, un bucle sin fin, resultados incorrectos, activación, reversión y recuperación tras matar el proceso durante una petición. Los ejemplos del directorio `examples/` identifican de forma explícita el proveedor y el entorno que los generaron.

## Resultados observados

| Informe | Proveedor y entorno | Entrada | Mediana base | Mediana candidata | Resultado |
| --- | --- | ---: | ---: | ---: | --- |
| [DeepSeek](examples/deepseek/diagnostics.md) | Modelo real, Windows x86-64 | 8 191 bytes | 13 012 ns | 5 475 ns | Aceptado, 98 casos exactos |
| [Windows](examples/local/diagnostics.md) | Proveedor simulado, Windows x86-64 | 32 767 bytes | 42 312 ns | 13 675 ns | Aceptado, 98 casos exactos |
| [Perfil ARM](examples/simulated/diagnostics.md) | Proveedor y perfil simulados en Windows | 32 767 bytes | 42 687 ns | 13 812 ns | Aceptado, 98 casos exactos |

La ejecución real completó tres llamadas con 1 510 tokens reportados. La variante de DeepSeek redujo la mediana un 57,9%, ganó nueve de nueve rondas y usó 67 605 unidades de combustible frente a 114 680. El checkpoint se volvió a cargar en otro proceso. Una copia de la base de la sesión real también conservó la reversión al reiniciar. Cada fila se compara con su propia línea base, bajo su carga y su perfil.

## Alcance para 0.2.0

La prueba inicial usa solo el contrato de suma. Para extenderla, el núcleo puede recibir observaciones tipadas de adaptadores revisados por los desarrolladores.

| Adaptador | Contrato previsto |
| --- | --- |
| Windows, Android y Linux | `EnvironmentAdapter::discover` devuelve arquitectura, SO, capacidades de CPU, RAM y observaciones gráficas disponibles. Cada informe identifica el adaptador real o simulado. |
| GPU | Informe de API, familia de GPU, controlador y resultados de pruebas separadas de enumeración, renderizado y presentación. El adaptador usa APIs públicas del sistema. |
| AndroidPC y otros motores | Toma un perfil de prueba permitido y devuelve versiones, códigos de resultado, tiempo y evidencia de presentación. Las operaciones autorizadas las define el núcleo y se ejecutan en QA. |
| Cámara | Enumera combinaciones admitidas de tamaño, formato y frecuencia mediante la API del sistema. Una prueba de cámara requiere permiso explícito y devuelve métricas locales. |

El primer paso para AndroidPC es conectar las pruebas existentes de Vulkan, PRoot, Wine/DXVK y presentación. Las observaciones podrán orientar qué probar en un teléfono nuevo. La selección de un perfil gráfico seguirá exigiendo evidencia funcional en el teléfono. Los adaptadores de Android y Linux requieren validación física. Conviene separar la compilación en un proceso de mínimos privilegios antes de ampliar el lenguaje permitido y medir la latencia del servicio con la verificación incluida.

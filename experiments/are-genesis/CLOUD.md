# ARE Cloud 0.4

ARE Cloud ejecuta el planificador y la memoria en la laptop. Cada ejecutor recibe una operación tipada de QA y devuelve un recibo. El coordinador autoriza opciones con las mismas reglas que `androidpc agent`. Las observaciones remotas se conservan como evidencia declarada por el ejecutor, con procedencia distinta de la validación física local.

```mermaid
flowchart LR
    Operador[Operador local] -->|CLI| DB[(SQLite)]
    Ejecutor[Ejecutor QA] -->|Token temporal y recibo| HTTP[Servidor de dispositivos]
    HTTP --> Supervisor[Supervisor ARE]
    Supervisor --> DB
    DB --> Supervisor
    Supervisor -->|Observaciones técnicas y acciones permitidas| DeepSeek[DeepSeek]
    Vault[Windows Credential Manager] -->|Credencial local| Supervisor
    Supervisor -->|Operación autorizada| HTTP
    HTTP --> Ejecutor
```

## Inicio y cierre en Windows

Desde `experiments/are-genesis`, compila con `cargo build --locked`. Ejecuta `are cloud serve` en una consola. Escucha en `127.0.0.1:8717` y `--port` permite cambiar el puerto. El argumento global `--state` selecciona la memoria de ARE. El servidor usa `--model deepseek-flash` por defecto. Cierra con `Ctrl+C`. Una sesión pendiente puede continuar después de reiniciar el proceso con el mismo estado y su token vigente.

```powershell
$are = '.\target\debug\are.exe'
& $are cloud credential status
& $are cloud credential register
& $are cloud credential check
& $are cloud serve
```

`register` y `replace` leen la clave de una consola sin eco. Escribe la clave solo en ese aviso interactivo. `revoke` elimina únicamente la credencial `ARE Genesis Cloud/DeepSeek` del usuario de Windows. La clave se lee del Credential Manager al planificar. `status` consulta el almacén local y `check` hace una única consulta HTTPS al catálogo de modelos, sin generación. Ambos muestran proveedor, modelo, autenticación, conectividad y error sanitizado. Si la credencial falta, devuelven `not_configured` sin hacer red. El servidor no lee `ARE_API_KEY`, y el formato de sesión no contiene una credencial de proveedor. Usa `--simulated` para iniciar el servidor con el planificador determinista y sin contactar DeepSeek. Si el servidor usa `--model`, indica el mismo valor en `credential check --model MODELO`. [API de modelos de DeepSeek](https://api-docs.deepseek.com/api/list-models/)

## Sesiones y protocolo v1

En otra consola crea una sesión con `are cloud session-create --provider adb --rounds 3 --minutes 7 --token-budget 5500 --allow-driver panvk-kbase`. `--allow-prepare` autoriza la receta de aprovisionamiento existente para ese experimento. Conserva el `device_token` como secreto temporal. Se muestra al crear la sesión y SQLite guarda su SHA-256. `adb-run` lee el token con un aviso oculto o con `--token-stdin` desde una tubería privada. `are cloud status ID` consulta el estado local y `are cloud cancel ID` revoca el trabajo pendiente. La administración usa la base local desde la CLI y carece de una ruta HTTP.

| Ruta | Solicitud | Respuesta |
|---|---|---|
| `GET /healthz` | Sin credencial | Versión y disponibilidad |
| `POST /v1/device/{id}/next` | `Authorization: Bearer …` y `{}` | Estado y, si existe, una operación temporal con secuencia, nonce y caducidad |
| `POST /v1/device/{id}/observe` | El mismo Bearer y un recibo con `schema`, `sequence`, `nonce`, `action` y `evidence` | Estado tras registrar el resultado |

Las operaciones se guardan antes de entregarse. Un reintento al consultar obtiene el mismo ticket pendiente. El coordinador consume el ticket al aceptar el recibo. Tokens caducados reciben HTTP 401 y los recibos repetidos, caducados o que cambian de operación reciben HTTP 409. Las solicitudes tienen un máximo de 16 KiB. Se limitan sesiones activas, concurrencia, duración, llamadas al modelo y tokens estimados por sesión. Una inferencia bloqueante conserva su plazo propio aunque se desconecte el cliente. Las operaciones que Android ya esté ejecutando terminan por cancelación local o por su watchdog.

Los recibos admiten campos técnicos acotados. El servidor descarta texto de Logcat, rutas y campos ajenos al esquema antes de guardar o consultar al modelo. La memoria aporta resultados previos de perfiles con ABI, proveedor GPU y versión Vulkan compatibles. La coincidencia más específica usa además dispositivo, API y versión numérica de kernel. Las experiencias se incluyen como antecedentes y requieren nueva validación. `memory_consultations` registra los candidatos hallados por ronda y si hay evidencia de que el proveedor procesó la consulta. Las sesiones con planificador simulado quedan fuera de la memoria que consulta DeepSeek. Un recibo remoto de D3D11 completo se clasifica como `presentation_reported`, con su procedencia, porque el servidor no puede atestiguar el dispositivo que lo generó.

`cloud adb-run` incluye `adb_validation` con los recibos que leyó directamente de la instrumentación local. Para registrar `verified_physical_d3d11_xvfb`, el cliente vuelve a comprobar la cadena observada en esa ejecución, exige DXVK 3.0.2 y requiere que el servidor haya aceptado la prueba. `cloud status` conserva la clasificación del coordinador y la revisión del planificador.

Cada solicitud a DeepSeek limita la respuesta a 384 tokens. El coordinador verifica el presupuesto de sesión antes de la llamada con una estimación conservadora de la entrada y el consumo reportado hasta entonces. Si un reinicio deja una llamada sin contabilizar, el coordinador no repite esa inferencia con el mismo presupuesto. Una operación ya emitida conserva su ticket hasta que caduque o el coordinador reciba el resultado.

## Memoria operativa

Cada sesión registra la hora de cada observación. Los informes conservan la operación, el resultado, la causa tipada cuando existe, las versiones, las huellas SHA-256 disponibles y las decisiones del modelo. `--memory-mode off` omite antecedentes. `advisory` presenta antecedentes con su procedencia. `verified` también permite que el modelo solicite aplazar un fallo exacto si el supervisor verifica la equivalencia.

La primera política de reutilización se limita al error del cargador predeterminado de Vulkan al enumerar dispositivos físicos. El coordinador compara el entorno Vulkan del host, la identidad numérica de la GPU, el inventario de PRoot y el digest del cargador invitado, los manifiestos ICD, sus bibliotecas y dependencias enlazadas. El informe de fallo debe incluir la misma huella que su inventario. Un cambio de huella, una medición incompleta, una prueba contradictoria más reciente o una antigüedad de 24 horas impiden usar ese antecedente para evitar la sonda. Los recibos remotos y los informes antiguos sin huellas quedan como orientación. El recolector mide los directorios y las dependencias observadas de la carga QA. No equivale a una auditoría de todos los módulos que un controlador pudiera cargar dinámicamente.

El agente identifica la evidencia con `reuse_id` y elige una prueba nueva de un controlador autorizado. El supervisor registra la fuente, la vigencia, la decisión y cualquier rechazo. Si el agente decide repetir el fallo equivalente cuando existe una alternativa, debe declarar un motivo explícito y justificarlo. La aceptación de una evidencia negativa no crea una observación positiva. Vulkan y D3D11 siguen exigiendo sus verificaciones actuales, incluidos el adaptador físico y, para DXVK, las lecturas D3D11, las presentaciones y los colores observados por Xvfb.

```powershell
are cloud memory-replay INFORME_ANTERIOR.json INFORME_DE_CONTROL.json
```

El replay aplica las tres políticas al mismo prefijo del informe de control. Las cifras de tokens y latencia del proveedor se leen de los informes que ya existen. La ejecución del replay consume cero tokens y registra su propia latencia local. En Cloud 0.2, la segunda sesión sí recibió la experiencia anterior y citó el fallo del ICD, pero lo volvió a probar. El antecedente describía el resultado y las dos sesiones coincidían en los identificadores, las versiones visibles y el inventario básico. Carecía de la causa tipada y de las huellas del firmware y del conjunto ICD para autorizar el aplazamiento. Por eso el replay de esos informes conserva cinco sondas en los tres modos. Las pruebas reproducibles con datos inyectados validan una diferencia de cinco a cuatro solo con equivalencia medida y comprueban que un cambio del digest restaura la sonda.

## Objetivo D3D11 de extremo a extremo

`--d3d11` activa un objetivo con requisitos de evidencia. DeepSeek decide qué sonda autorizada aporta información y puede omitir comprobaciones auxiliares. El supervisor habilita `dxvk_present` cuando el invitado ya identificó la GPU física y la sesión actual comprobó Box64 y Wine. Para un ICD fijado, el recibo de DXVK debe concordar con la huella observada en la ejecución Vulkan anterior. El cierre positivo exige Wineboot, el adaptador físico, la versión de DXVK observada, ambas lecturas D3D11, 16 llamadas a `Present` y ambos colores observados de forma independiente en Xvfb.

Cloud entrega el inventario de requisitos frescos por separado del historial y numera el menú de operaciones disponibles. Una selección fuera del menú queda registrada y se rechaza. Si la enumeración con un ICD fijado coincide con la GPU y ya resolvió sus dependencias, se retira la sonda de dependencias duplicada. La presentación Vulkan independiente queda disponible para aislar un fallo de presentación de la ruta D3D11.

Los recibos conservan éxitos parciales y la primera etapa que falló. Cambiar la configuración de presentación para un mismo ICD exige un fallo de `Present` o Xvfb después de Wineboot. Un fallo del ICD, de Wineboot o de la lectura D3D11 requiere otra hipótesis autorizada. El supervisor registra el resultado físico antes de ofrecer una revisión al modelo. La revisión puede interpretar las observaciones y proponer una hipótesis futura. Su texto carece de autoridad para cambiar el veredicto de la sonda.

`history-import INFORME.json` incorpora evidencia histórica como orientación. Puedes importar un informe del agente ADB previo y restaurar las sesiones Cloud 0.3 en un estado nuevo mediante `cloud restore`. El importador conserva los campos técnicos permitidos. El agente sigue necesitando evidencias frescas antes de confirmar la ruta.

Presupuesto propuesto para **una** sesión física autorizada en el A50:

| Límite | Valor |
|---|---:|
| Duración | 16 minutos |
| Solicitudes a DeepSeek | Hasta 9, con una ronda reservada para revisión |
| Experimentos | Hasta 8, con dos variantes de presentación por ICD como máximo |
| Presupuesto de sesión | 15.000 tokens estimados, incluidos 3.000 reservados para revisión |
| Límite estimado por solicitud | 5.400 tokens |
| Salida por solicitud | 384 tokens al planificar y 256 al revisar |

El límite preventivo usa bytes de entrada, margen de protocolo y consumo reportado. Puede detenerse por debajo de 15.000 tokens facturados cuando la siguiente solicitud estimada supera el margen. Cuando falta espacio para otra decisión, Cloud guarda el estado y puede usar la reserva para revisar. `session-resume ID` emite otra credencial temporal y conserva el gasto y las observaciones. Si requiere ampliar un límite, usa `--extra-rounds`, `--extra-experiments` y `--extra-tokens` dentro de una autorización explícita. El recorrido revalida los requisitos físicos a partir de una nueva época de observaciones. Si se canceló un experimento en curso, la reanudación espera su watchdog. Si hay una inferencia interrumpida cuyo consumo se desconoce, la sesión conserva ese bloqueo presupuestario para evitar repetirla.

Comandos para usar después de autorizar el presupuesto. Usa un estado preparado con antecedentes y el A50 por USB. Mantén el token temporal en la tubería privada.

```powershell
& $are --state $state cloud serve --port 8717 --model deepseek-flash
# En otra consola con las mismas variables:
$ticket = & $are --state $state cloud session-create --provider adb --memory-mode verified `
  --d3d11 --minutes 16 --rounds 9 --experiment-limit 8 --token-budget 15000 `
  --request-token-limit 5400 --review-reserve 3000 --allow-driver panvk-kbase --allow-driver dd-turnip | ConvertFrom-Json
$ticket.device_token | & $are --state $state cloud adb-run $ticket.session_id --adb $adb --device $device --token-stdin
& $are --state $state cloud status $ticket.session_id
```

## Ejecución por proveedor

| Proveedor | Flujo | Estado |
|---|---|---|
| `simulated` | Clientes HTTP locales con dos perfiles técnicos sintéticos | Implementado y cubierto en pruebas |
| `adb` | `are cloud adb-run ID --adb RUTA --device ID_ADB` reutiliza la instrumentación aislada | Implementado. El informe de cada piloto distingue sondas físicas y origen de las decisiones |
| `firebase-batch` | `are cloud batch-plan ID` genera argumentos de instrumentación y un ticket. `are cloud batch-record ID --ticket TICKET.json --log LOGCAT.txt` importa el recibo del lote | Adaptador local implementado. Carga, lanzamiento y obtención de resultados de la matriz se hacen en Test Lab y quedan pendientes de una prueba autorizada |
| `firebase-interactive` | `AreGpuTest#cloud` recibe `areCloudUrl`, `areCloudSession` y `areCloudToken`. Usa `areProvision=true` solo cuando está autorizada la preparación | Cliente HTTPS y protocolo implementados. Conectividad remota sin verificar |
| Developer Device Platform | Futuro proveedor que puede reutilizar el protocolo | Pendiente |

Test Lab documenta un máximo de 45 minutos para instrumentación física y 60 para virtual. En modo interactivo la instrumentación se acota a 44 minutos. El presupuesto de un lote Cloud incluye la espera entre la emisión del ticket y la importación. Una cola lenta puede agotar el ticket. Un test remoto deberá verificar que el dispositivo alcanza el origen HTTPS y comprobar el tiempo disponible antes de confirmar la integración. [Instrumentación en Firebase Test Lab](https://firebase.google.com/docs/test-lab/android/instrumentation-test) · [Conectividad de Firebase Test Lab](https://firebase.google.com/docs/test-lab/android/get-started)

## Túnel preparado para una prueba futura

Plantilla local para un túnel nombrado de Cloudflare en [`cloud-tunnel.example.yml`](cloud-tunnel.example.yml). Sustituye hostname, UUID y ruta de credenciales de despliegue antes de validarla. Conserva la autenticación por sesión de ARE. Las únicas rutas encaminadas son `next` y `observe`. El proceso `cloudflared` iría en la misma laptop y se conectaría por loopback al servidor.

```yaml
tunnel: TUNNEL_UUID
credentials-file: 'C:\replace-me\TUNNEL_UUID.json'
ingress:
  - hostname: qa.example.invalid
    path: '^/v1/device/[0-9a-f]{32}/(next|observe)$'
    service: http://127.0.0.1:8717
  - service: http_status:404
```

Cuando se autorice el despliegue, valida primero con `cloudflared tunnel ingress validate`. Comprueba que el hostname HTTPS reenvía solo esas rutas y que rechaza solicitudes sin token. Para cerrar el acceso detén `cloudflared`, elimina la publicación DNS del túnel si corresponde y cancela las sesiones activas. La rate limit del perímetro y la continuidad en Test Lab siguen pendientes de validación. [Configuración de ingress de Cloudflare](https://developers.cloudflare.com/tunnel/features/locally-managed-tunnels/configuration-file/)

Antes de la primera matriz queda comprobar una conexión HTTPS desde el ejecutor, la caducidad y revocación sobre el túnel y la reanudación después de una pérdida de red. El coordinador conserva el ticket, pero la instrumentación actual no guarda localmente un recibo si la red cae antes de enviarlo. Una nueva invocación puede repetir la sonda pendiente dentro de su ventana. La migración a Developer Device Platform necesitará un adaptador que emita la instrumentación y recoja los recibos usando este mismo contrato.

## Copias de seguridad

`are cloud export NUEVO_DIRECTORIO` crea un snapshot consistente de SQLite con los experimentos, checkpoints y artefactos WAT almacenados en la base. Retira los hashes de tokens, desactiva tickets restaurados y escribe un manifiesto SHA-256. `are --state ESTADO_NUEVO cloud restore RESPALDO` comprueba el manifiesto y la integridad estructural de SQLite antes de copiar. El destino debe estar libre de una base existente. Usa `are --state ESTADO_NUEVO cloud session-resume ID` para emitir un token nuevo para un checkpoint activo del respaldo, respetando su presupuesto restante. Los archivos exportados aparte de SQLite y Credential Manager quedan fuera del snapshot. Conserva el manifiesto por un canal de confianza para verificar autenticidad, además de integridad.

## Pruebas locales

```powershell
cargo test --locked -- --test-threads=1
cargo clippy --locked --all-targets -- -D warnings
```

Las pruebas cubren la credencial temporal de Windows, el protocolo HTTP con dos perfiles sintéticos, rechazo de tokens y operaciones, límites, repetición de recibos, reinicio del listener y exportación/restauración. La validación física del Galaxy A50 pertenece al agente ADB previo. Las matrices de Firebase, la publicación del túnel y el consumo del proveedor real en Cloud requieren una ejecución aparte.
Cloud 0.5 amplía el coordinador con [el piloto remoto y la transferencia entre GPUs](CLOUD-0.5.md).

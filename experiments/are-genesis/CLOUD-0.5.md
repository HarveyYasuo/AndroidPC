# ARE Cloud 0.5 · Piloto remoto y transferencia

La laptop conserva SQLite, el supervisor y la credencial de DeepSeek. El modelo elige entre sondas autorizadas. La instrumentación ejecuta esas operaciones en el sandbox QA. El adaptador de laboratorio reserva el dispositivo y relaciona su ejecución y artefactos con la sesión. El modelo carece de acceso directo a las API del proveedor.

~~~mermaid
flowchart LR
  O[CLI local] --> F[Adaptador Firebase o futuro Device Run]
  F --> P[Laboratorio físico]
  P --> Q[Instrumentación ARE QA]
  Q -->|HTTPS y token temporal| T[Cloudflare Tunnel opcional]
  T -->|Loopback| S[Supervisor ARE]
  A[Ejecutor ADB con destino autorizado] --> S
  S <--> M[SQLite y respaldos]
  S <--> D[DeepSeek]
  F -->|Estado y procedencia| M
~~~

| Ejecutor | Alcance y estado |
|---|---|
| ADB local | Usa las sondas existentes. Cloud 0.4 demostró D3D11 y presentación en el Galaxy A50 por USB. |
| Firebase Test Lab | Cloud Testing REST para catálogo y matriz, Tool Results para el paso de ejecución y Cloud Storage para el Logcat. Un dispositivo físico ejecuta una instrumentación QA y conserva su runtime durante las sondas HTTPS. Contrato probado con fixtures. El acceso HTTPS desde el laboratorio, el catálogo del proyecto y la recuperación física siguen por verificar. |
| Device Run | Preparado en la interfaz de laboratorio. Mapear Sessions → Jobs → Executions al catálogo, envío e inspección y recoger artefactos de Storage. Adaptador de red pendiente. |
| Device Streaming | Una reserva gestionada por el operador puede usar el ejecutor ADB si el SDK la presenta como destino autorizado. Integración planteada, aún sin prueba con ARE. |

Firebase Test Lab ejecutará pruebas hasta el **30 de septiembre de 2027**. Device Run está en Preview y requiere facturación habilitada. Device Streaming conserva una interfaz interactiva separada. [Migración de Test Lab](https://firebase.google.com/docs/test-lab/migrate-faq) · [Device Run Instrumentation](https://docs.cloud.google.com/developer-device-platform/device-run/android-instrument) · [Developer Device Platform](https://docs.cloud.google.com/developer-device-platform/overview)

## Seguridad y evidencia

El servidor escucha en loopback. La plantilla [cloud-tunnel.example.yml](cloud-tunnel.example.yml) deja pasar los endpoints versionados de operaciones y recibos. Cloudflared puede exponerlos por HTTPS mediante una conexión saliente sin abrir puertos en el router. El salto al coordinador se mantiene en la laptop. No se ha activado.

Cada sesión tiene un bearer temporal. SQLite guarda su digest y los respaldos invalidan los tokens. Cada operación se liga a la sesión, secuencia, nonce y autorización del supervisor. El último recibo idéntico se puede reenviar sin duplicar la observación. Un recibo alterado o anterior a la última confirmación produce un conflicto. La instrumentación reintenta hasta cuatro veces un transporte transitorio con el mismo mensaje. El servidor limita tamaño, tiempo y concurrencia. Los logs libres del dispositivo quedan fuera del contexto del modelo.

OAuth de Google solo se envía a los endpoints oficiales. La matriz contiene un token QA efímero visible para las cuentas con acceso a sus parámetros. Usa proyecto y buckets privados. El preflight valida SHA-256, firma, paquetes aislados y target de instrumentación. En Storage exige un hold temporal y comprueba los bytes de la generación publicada. Conserva el hold durante toda la prueba y limita quién puede retirarlo.

El resultado liga proyecto, matriz, dispositivo, APK, prefijo, paso de Tool Results y el marcador QA de la sesión. ARE conserva los recibos saneados, la huella del Logcat y las URI de los artefactos publicados. La procedencia de Google y la concordancia con la sesión no equivalen a atestación criptográfica del hardware. Una sesión Firebase entra en memoria después del cotejo del marcador y los recibos.

`cloud status` distingue los siete niveles de la especificación. Un fallo de captura puede conservar nivel 5 si verificó adaptador y backbuffers. El nivel 7 requiere una futura sonda para juego o aplicación, con FPS y estabilidad. `cloud compare` devuelve sondas, hipótesis y sus resultados, memoria ofrecida, rechazos, tokens, latencias y preparación medible. La comparación valida condiciones configuradas. Un solo par de sesiones no permite inferir una mejora estadística.

Las experiencias entre GPUs distintas se comparan por ABI, runtime, glibc, interfaz del kernel y extensiones cuando ambas observaciones las publican. Se comparten etapas y fallos pertinentes, sin nombres de controladores ni permisos para omitir sondas físicas. `off` oculta el historial y `advisory` aporta solo orientación. Un corte histórico común impide que A contamine B.

## Presupuesto y selección

Primera opción **Pixel 9a, API 35**. Google publica `tegu-35` como ejemplo físico en Device Run. Para Firebase, verifica el ID, API, ABI y capacidad de tu proyecto antes de usarlo. El Tensor G4 amplía la evaluación respecto del A50. La GPU efectiva se comprobará en una sonda fresca. Si falta ese perfil, elige otro modelo físico arm64 sin éxito registrado en ARE. [Catálogo de referencia de Device Run](https://docs.cloud.google.com/developer-device-platform/device-run/android-instrument) · [Pixel 9a](https://store.google.com/product/pixel_9a_specs)

| Concepto | Límite propuesto |
|---|---|
| Primer piloto | Una matriz, un dispositivo, un intento. Hasta 42 min de ejecución y sesión Cloud de 44 min. La cola y la descarga inicial pueden impedir completar el objetivo. |
| A/B posterior | Dos matrices en total. Ambas usan el mismo perfil, APK, presupuestos y corte histórico. El laboratorio puede asignar dos unidades físicas distintas del mismo modelo. |
| Firebase | Spark anuncia 5 pruebas físicas diarias por proyecto. Blaze publica 30 min físicos diarios sin cargo según cuota y USD 5/h después. Estimación a tarifa completa de USD 3,50 por matriz o USD 7 por A/B. |
| Device Run | Preview publica USD 0,083/min físico. Para 42 min serían unos USD 3,49 antes de cargos externos. |
| DeepSeek | Por sesión hasta 9 llamadas, 8 operaciones, 15.000 tokens estimados con 3.000 reservados para una revisión. Estimación punta sin caché de hasta USD 0,00750. |
| Reintentos y detención | Cero matrices adicionales automáticas. Parar por presupuesto, caducidad, falta de conectividad, rechazo del catálogo o preparación inviable. |
| Costes externos | Verifica dominio, plan Cloudflare, Storage y transferencia en tu cuenta. ARE acota su propio trabajo y no puede fijar el importe de la factura externa. |

[Firebase](https://firebase.google.com/docs/test-lab/usage-quotas-pricing) · [Device Run](https://cloud.google.com/products/developer-device-platform) · [DeepSeek](https://api-docs.deepseek.com/quick_start/pricing/) · [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/)

## Comandos para después de autorizar

Requiere los APK QA de Cloud 0.5, respaldo verificado de Cloud 0.4, un proyecto con acceso a Testing y Tool Results, buckets privados existentes y `gcloud`. Introduce los marcadores con identificadores reales. Usa un estado nuevo para el piloto.

La compilación local usa `-PandroidpcAreGpuTest=true -PandroidpcFirebaseGpuAssets=build/firebaseGpuAssetsWithWine` con las tareas `:app:assembleQa :app:assembleQaAndroidTest`. El script `scripts/prepare-firebase-gpu-assets.ps1 -ForAre -WineArchivePath RUTA_VERIFICADA` prepara los recursos a partir del catálogo fijado. Conserva las huellas del núcleo y los APK de cada piloto para reproducirlo.

~~~powershell
$are = (Resolve-Path 'experiments/are-genesis/target/debug/are.exe').Path
$app = (Resolve-Path 'app/build/outputs/apk/qa/app-qa.apk').Path
$test = (Resolve-Path 'app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk').Path
$java = 'C:\Program Files\Android\Android Studio\jbr\bin\java.exe'
$toolsDir = "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0"
$signer = "$toolsDir\lib\apksigner.jar"
$aapt = "$toolsDir\aapt.exe"
$state = "$env:LOCALAPPDATA\ARE\Genesis\pilot05"
$snapshot = 'C:\replace-me\verified-backup\sqlite'
$project = 'replace-me'
$apkBucket = 'replace-me'
$resultBucket = 'replace-me'
$origin = 'https://qa.example.invalid'
$spec = "$env:TEMP\are05-pilot.json"
& $are --state $state cloud restore $snapshot
gcloud auth application-default print-access-token |
  & $are --state $state cloud firebase catalog $project
~~~

Sustituye el modelo y API por el par que confirme el catálogo.

~~~powershell
$appSha = (Get-FileHash $app).Hash.ToLowerInvariant()
$testSha = (Get-FileHash $test).Hash.ToLowerInvariant()
$certLine = & $java -jar $signer verify --print-certs $app |
  Select-String '^Signer #1 certificate SHA-256 digest: ([0-9a-f]+)$'
if ($LASTEXITCODE -ne 0 -or @($certLine).Count -ne 1) { throw 'Firma QA inválida' }
$cert = $certLine.Matches[0].Groups[1].Value
@{
  schema = 1; project = $project; coordinator_https = $origin
  target = @{ model = 'tegu'; api = '35'; locale = 'en'; orientation = 'landscape' }
  timeout_seconds = 2520; apk_bucket = $apkBucket; result_bucket = $resultBucket
  app_sha256 = $appSha; test_sha256 = $testSha; certificate_sha256 = $cert
} | ConvertTo-Json -Depth 5 | Set-Content $spec
& $are --state $state cloud firebase plan $spec --app $app --test $test --java $java --apksigner-jar $signer --aapt $aapt
if ($LASTEXITCODE) { throw 'Plan o APK incorrectos' }

gcloud storage cp --if-generation-match=0 $app "gs://$apkBucket/are-apk/$appSha.apk"
gcloud storage objects update "gs://$apkBucket/are-apk/$appSha.apk" --temporary-hold
gcloud storage cp --if-generation-match=0 $test "gs://$apkBucket/are-apk/$testSha.apk"
gcloud storage objects update "gs://$apkBucket/are-apk/$testSha.apk" --temporary-hold
~~~

Inicia el coordinador y el túnel nombrado en consolas separadas después de autorizar el hostname público. Usa la plantilla con los marcadores sustituidos y el DNS aprobado.

~~~powershell
& $are --state $state cloud serve --port 8717 --model deepseek-flash
# En la consola de cloudflared
cloudflared tunnel --config C:\replace-me\qa-tunnel.yml ingress validate
cloudflared tunnel --config C:\replace-me\qa-tunnel.yml run TUNNEL_NAME
~~~

Ejecuta una vez con `advisory` para el piloto. Si más adelante se autorizan A y B, fija el mismo `$cutoff` antes de lanzar A y ejecuta el bloque primero con `off` y luego con `advisory`. Conserva los ID de sesión y evita transcribir sus tokens.

~~~powershell
if (-not $cutoff) { $cutoff = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
$mode = 'advisory'
$sessionArgs = @('--provider','firebase-managed','--d3d11','--minutes','44','--rounds','9',
  '--experiment-limit','8','--token-budget','15000','--request-token-limit','5400','--review-reserve','3000',
  '--allow-prepare','--allow-driver','panvk-kbase','--allow-driver','dd-turnip','--memory-mode',$mode,
  '--history-before-ms',$cutoff)
$ticket = & $are --state $state cloud session-create @sessionArgs | ConvertFrom-Json
$id = $ticket.session_id
$oauth = gcloud auth application-default print-access-token
if ($LASTEXITCODE) { throw 'No se pudo obtener OAuth' }
$uploadArgs = @('--app',$app,'--test',$test,'--java',$java,'--apksigner-jar',$signer,'--aapt',$aapt)
@($oauth, $ticket.device_token) |
  & $are --state $state cloud firebase submit $id $spec @uploadArgs --authorize-matrix
$oauth = $ticket = $null

gcloud auth application-default print-access-token |
  & $are --state $state cloud firebase inspect $id --collect
& $are --state $state cloud status $id

# Solo si se perdió la respuesta al enviar, recupera el ID desde la consola Firebase
gcloud auth application-default print-access-token |
  & $are --state $state cloud firebase inspect $id --recover-matrix matrix-ID --collect
# Para parar el coordinador, y cancela la matriz en la consola Firebase
& $are --state $state cloud cancel $id
# Tras las dos evaluaciones autorizadas
& $are --state $state cloud compare $idA $idB
& $are --state $state cloud export "$env:LOCALAPPDATA\ARE\Backups\cloud05-pilot-result"
~~~

El identificador de solicitud de Google se deriva de la sesión. La reserva se persiste antes del único POST. Tras una respuesta incierta, `inspect --recover-matrix` recupera la matriz existente por GET. Si el proveedor confirma que nunca la creó, registra el fallo antes de considerar una autorización nueva.

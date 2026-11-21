//! Local Firebase operator adapter. No Google credential is sent to an executor.
use crate::{
    device_lab::{Device, DeviceLab, Run, RunState, Target},
    memory::hash,
};
use anyhow::{Context, Result, ensure};
use clap::Subcommand;
use reqwest::{Method, Url, blocking::Client, redirect};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{self, BufRead, Read},
    path::{Path, PathBuf},
    process::Command as Process,
    time::Duration,
};

const QA_APP: &str = "com.harvey.androidpc.areqa";
const QA_TEST: &str = "com.harvey.androidpc.areqa.test";
const TARGET: &str = "class com.harvey.pcruntimeparaandroid.AreGpuTest#cloud";
const MAX_JSON: u64 = 4 * 1024 * 1024;
const MAX_LOG: u64 = 64 * 1024 * 1024;
const MAX_APK: u64 = 1024 * 1024 * 1024;

#[derive(Subcommand)]
pub enum Command {
    /// Validate a plan and both signed QA APKs offline.
    Plan {
        spec: PathBuf,
        #[arg(long)]
        app: PathBuf,
        #[arg(long)]
        test: PathBuf,
        #[arg(long)]
        java: PathBuf,
        #[arg(long)]
        apksigner_jar: PathBuf,
        #[arg(long)]
        aapt: PathBuf,
    },
    /// Read the model catalog using one Google OAuth access token on stdin.
    Catalog { project: String },
    /// Submit at most one matrix. Stdin contains Google OAuth then the temporary QA token.
    Submit {
        id: String,
        spec: PathBuf,
        #[arg(long)]
        app: PathBuf,
        #[arg(long)]
        test: PathBuf,
        #[arg(long)]
        java: PathBuf,
        #[arg(long)]
        apksigner_jar: PathBuf,
        #[arg(long)]
        aapt: PathBuf,
        #[arg(long)]
        authorize_matrix: bool,
    },
    /// Inspect a matrix and optionally collect its authenticated Google Storage artifacts.
    Inspect {
        id: String,
        #[arg(long)]
        collect: bool,
        /// Recover a matrix ID after a lost create response. Performs only GET requests.
        #[arg(long)]
        recover_matrix: Option<String>,
    },
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Plan {
    pub schema: u8,
    pub project: String,
    pub coordinator_https: String,
    pub target: Target,
    pub timeout_seconds: u16,
    pub apk_bucket: String,
    pub result_bucket: String,
    pub app_sha256: String,
    pub test_sha256: String,
    pub certificate_sha256: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct Checkpoint {
    pub plan: Plan,
    pub request_id: String,
    pub run: Option<Run>,
    pub verified_origin: bool,
}

impl Plan {
    pub(crate) fn load(path: &Path) -> Result<Self> {
        let plan: Self = serde_json::from_reader(File::open(path)?.take(16 * 1024))?;
        plan.validate()?;
        Ok(plan)
    }

    fn validate(&self) -> Result<()> {
        let origin = Url::parse(&self.coordinator_https).context("origen HTTPS inválido")?;
        ensure!(
            self.schema == 1
                && origin.scheme() == "https"
                && origin.host_str().is_some()
                && origin.username().is_empty()
                && origin.password().is_none()
                && origin.path() == "/"
                && origin.query().is_none()
                && origin.fragment().is_none(),
            "origen HTTPS o versión de plan inválidos"
        );
        for name in [
            &self.project,
            &self.apk_bucket,
            &self.result_bucket,
            &self.target.model,
            &self.target.api,
            &self.target.locale,
        ] {
            ensure!(
                valid_id(name),
                "identificador de proyecto, bucket o dispositivo inválido"
            );
        }
        ensure!(
            matches!(self.target.orientation.as_str(), "portrait" | "landscape")
                && (600..=2_520).contains(&self.timeout_seconds)
                && self.target.api.parse::<u8>().is_ok(),
            "orientación, API o tiempo fuera del contrato QA"
        );
        ensure!(
            [
                &self.app_sha256,
                &self.test_sha256,
                &self.certificate_sha256
            ]
            .into_iter()
            .all(|value| is_hex(value, 64))
                && self.app_sha256 != self.test_sha256,
            "hashes de artefactos o firma inválidos"
        );
        Ok(())
    }

    fn results(&self, session: &str) -> String {
        format!("gs://{}/are/{session}", self.result_bucket)
    }

    fn apk(&self, digest: &str) -> String {
        format!("gs://{}/are-apk/{digest}.apk", self.apk_bucket)
    }

    fn android_device(&self) -> Value {
        json!({"androidModelId":self.target.model,"androidVersionId":self.target.api,
              "locale":self.target.locale,"orientation":self.target.orientation})
    }

    fn body(&self, session: &str, token: &str, prepare: bool) -> Value {
        json!({
            "clientInfo":{"name":"ARE Cloud","clientInfoDetails":[{"key":"areSession","value":session}]},
            "environmentMatrix":{"androidDeviceList":{"androidDevices":[self.android_device()]}},
            "testSpecification":{"testTimeout":format!("{}s", self.timeout_seconds),
                "disableVideoRecording":true,"disablePerformanceMetrics":true,
                "androidInstrumentationTest":{"appApk":{"gcsPath":self.apk(&self.app_sha256)},
                    "testApk":{"gcsPath":self.apk(&self.test_sha256)},"appPackageId":QA_APP,
                    "testPackageId":QA_TEST,"testRunnerClass":"androidx.test.runner.AndroidJUnitRunner",
                    "testTargets":[TARGET],"orchestratorOption":"DO_NOT_USE_ORCHESTRATOR"},
                "testSetup":{"environmentVariables":[
                    {"key":"areCloudUrl","value":self.coordinator_https},
                    {"key":"areCloudSession","value":session},
                    {"key":"areCloudToken","value":token},
                    {"key":"areProvision","value":prepare.to_string()}]}},
            "resultStorage":{"googleCloudStorage":{"gcsPath":self.results(session)}},
            "failFast":true,"flakyTestAttempts":0
        })
    }

    pub(crate) fn summary(&self) -> Value {
        json!({"matrix_limit":1,"provider_test_attempts":1,"flaky_retries":0,"target":self.target,
            "test_timeout_seconds":self.timeout_seconds,
            "physical_device_estimate_usd":f64::from(self.timeout_seconds.div_ceil(60)) * 5.0 / 60.0,
            "app_object":self.apk(&self.app_sha256),"test_object":self.apk(&self.test_sha256),
            "requires_live_catalog_check":true,"requires_separate_matrix_authorization":true})
    }
}

pub(crate) fn request_id(session: &str) -> String {
    let d = hash(&format!("are-firebase-v1:{session}"));
    format!(
        "{}-{}-4{}-a{}-{}",
        &d[..8],
        &d[8..12],
        &d[13..16],
        &d[17..20],
        &d[20..32]
    )
}

pub(crate) fn is_hex(value: &str, n: usize) -> bool {
    value.len() == n
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn valid_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
        && !matches!(value, "." | "..")
}

pub(crate) fn verify_apks(
    plan: &Plan,
    app: &Path,
    test: &Path,
    java: &Path,
    signer: &Path,
    aapt: &Path,
) -> Result<()> {
    for (file, digest, package) in [
        (app, &plan.app_sha256, QA_APP),
        (test, &plan.test_sha256, QA_TEST),
    ] {
        let file = file.canonicalize()?;
        ensure!(
            digest_reader(File::open(&file)?, MAX_APK)? == *digest,
            "SHA-256 del APK distinto del plan"
        );
        let verified = Process::new(java)
            .arg("-jar")
            .arg(signer)
            .args(["verify", "--print-certs"])
            .arg(&file)
            .output()?;
        ensure!(verified.status.success(), "apksigner rechazó el APK");
        let text = std::str::from_utf8(&verified.stdout)?;
        let certs: Vec<_> = text
            .lines()
            .filter_map(|line| {
                line.split_once(" certificate SHA-256 digest: ")
                    .filter(|(name, _)| name.starts_with("Signer #"))
                    .map(|(_, digest)| digest.trim())
            })
            .collect();
        ensure!(
            certs == [&plan.certificate_sha256],
            "certificado QA distinto del plan"
        );
        let manifest = Process::new(aapt)
            .args(["dump", "badging"])
            .arg(&file)
            .output()?;
        ensure!(
            manifest.status.success()
                && std::str::from_utf8(&manifest.stdout)?
                    .lines()
                    .any(|line| line.starts_with(&format!("package: name='{package}'"))),
            "paquete QA incorrecto"
        );
        if package == QA_TEST {
            let tree = Process::new(aapt)
                .args(["dump", "xmltree"])
                .arg(&file)
                .arg("AndroidManifest.xml")
                .output()?;
            ensure!(
                tree.status.success()
                    && std::str::from_utf8(&tree.stdout)?
                        .lines()
                        .any(|line| line.contains("android:targetPackage")
                            && line.contains(&format!("\"{QA_APP}\""))),
                "target de instrumentación QA incorrecto"
            );
        }
    }
    Ok(())
}

fn digest_reader(reader: impl Read, limit: u64) -> Result<String> {
    let mut digest = Sha256::new();
    let count = io::copy(&mut reader.take(limit + 1), &mut digest)?;
    ensure!(count <= limit, "archivo de proveedor demasiado grande");
    Ok(format!("{:x}", digest.finalize()))
}

pub(crate) fn stdin_token(reader: &mut impl BufRead, limit: u64) -> Result<String> {
    let mut line = String::new();
    reader.take(limit + 2).read_line(&mut line)?;
    let token = line.trim_end_matches(['\r', '\n']);
    ensure!(
        !token.is_empty()
            && token.len() as u64 <= limit
            && token
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._~-".contains(&b)),
        "credencial temporal inválida"
    );
    Ok(token.to_owned())
}

#[derive(Clone, Copy)]
pub(crate) enum Service {
    Testing,
    Storage,
    ToolResults,
}

pub(crate) trait Google {
    fn request(
        &self,
        service: Service,
        method: Method,
        path: &[&str],
        query: &[(&str, &str)],
        body: Option<&Value>,
    ) -> Result<Box<dyn Read>>;
}

pub(crate) struct HttpGoogle {
    client: Client,
    token: String,
}

impl HttpGoogle {
    pub(crate) fn new(token: String) -> Result<Self> {
        let client = Client::builder()
            .no_proxy()
            .redirect(redirect::Policy::none())
            .connect_timeout(Duration::from_secs(8))
            .timeout(Duration::from_secs(180))
            .build()?;
        Ok(Self { client, token })
    }
}

impl Google for HttpGoogle {
    fn request(
        &self,
        service: Service,
        method: Method,
        path: &[&str],
        query: &[(&str, &str)],
        body: Option<&Value>,
    ) -> Result<Box<dyn Read>> {
        let host = match service {
            Service::Testing => "https://testing.googleapis.com",
            Service::Storage => "https://storage.googleapis.com",
            Service::ToolResults => "https://toolresults.googleapis.com",
        };
        let mut url = Url::parse(host)?;
        url.path_segments_mut().expect("HTTPS base").extend(path);
        let mut request = self
            .client
            .request(method, url)
            .query(query)
            .bearer_auth(&self.token);
        if let Some(value) = body {
            request = request.json(value);
        }
        let response = request
            .send()
            .map_err(|_| anyhow::anyhow!("falló el transporte a Google"))?;
        ensure!(
            response.status().is_success(),
            "Google respondió HTTP {}",
            response.status()
        );
        Ok(Box::new(response))
    }
}

pub(crate) struct Firebase<T> {
    google: T,
}

impl<T> Firebase<T> {
    pub(crate) fn new(google: T) -> Self {
        Self { google }
    }
}

impl<T: Google> Firebase<T> {
    pub(crate) fn preflight(&self, plan: &Plan) -> Result<()> {
        plan.validate()?;
        ensure!(
            self.catalog(&plan.project)?
                .iter()
                .any(|d| d.model == plan.target.model
                    && d.physical
                    && d.abis.iter().any(|abi| abi == "arm64-v8a"
                        || abi.split_once(':') == Some((plan.target.api.as_str(), "arm64-v8a")))
                    && d.versions.contains(&plan.target.api)
                    && d.available_versions.contains(&plan.target.api)),
            "modelo físico arm64/API sin capacidad publicada"
        );
        self.verify_uploaded(plan, &plan.app_sha256)?;
        self.verify_uploaded(plan, &plan.test_sha256)?;
        Ok(())
    }

    fn json(
        &self,
        service: Service,
        method: Method,
        path: &[&str],
        query: &[(&str, &str)],
        body: Option<&Value>,
    ) -> Result<Value> {
        let mut bytes = Vec::new();
        self.google
            .request(service, method, path, query, body)?
            .take(MAX_JSON + 1)
            .read_to_end(&mut bytes)?;
        ensure!(
            bytes.len() as u64 <= MAX_JSON,
            "respuesta JSON de proveedor demasiado grande"
        );
        Ok(serde_json::from_slice(&bytes)?)
    }

    fn storage(&self, bucket: &str, object: &str, query: &[(&str, &str)]) -> Result<Box<dyn Read>> {
        self.google.request(
            Service::Storage,
            Method::GET,
            &["storage", "v1", "b", bucket, "o", object],
            query,
            None,
        )
    }

    fn verify_uploaded(&self, plan: &Plan, digest: &str) -> Result<()> {
        let name = format!("are-apk/{digest}.apk");
        let metadata = self.json(
            Service::Storage,
            Method::GET,
            &["storage", "v1", "b", &plan.apk_bucket, "o", &name],
            &[],
            None,
        )?;
        let generation = metadata["generation"]
            .as_str()
            .context("generación del APK ausente")?;
        ensure!(
            metadata["name"] == name
                && metadata["bucket"] == plan.apk_bucket
                && metadata["temporaryHold"] == true
                && metadata["size"]
                    .as_str()
                    .and_then(|v| v.parse::<u64>().ok())
                    .is_some_and(|v| v > 0 && v <= MAX_APK),
            "APK de Storage fuera del contrato de integridad"
        );
        let file = self.storage(
            &plan.apk_bucket,
            &name,
            &[("alt", "media"), ("generation", generation)],
        )?;
        ensure!(
            digest_reader(file, MAX_APK)? == digest,
            "hash del APK de Storage distinto"
        );
        Ok(())
    }

    fn collect(&self, plan: &Plan, session: &str, matrix: &Value, run: &mut Run) -> Result<()> {
        let executions = matrix["testExecutions"]
            .as_array()
            .context("ejecución de Firebase ausente")?;
        ensure!(
            executions.len() == 1
                && executions[0]["matrixId"] == run.id
                && executions[0]["projectId"] == plan.project
                && executions[0]["environment"]["androidDevice"] == plan.android_device(),
            "la matriz contiene una ejecución o un dispositivo inesperados"
        );
        let step = &executions[0]["toolResultsStep"];
        let ids = ["projectId", "historyId", "executionId", "stepId"].map(|key| {
            step[key]
                .as_str()
                .filter(|v| valid_id(v))
                .context("identificador de Tool Results ausente")
        });
        let [project, history, execution, step] = ids;
        let project = project?;
        ensure!(
            project == plan.project,
            "proyecto de Tool Results inesperado"
        );
        let step_id = step?;
        let step = self.json(
            Service::ToolResults,
            Method::GET,
            &[
                "toolresults",
                "v1beta3",
                "projects",
                project,
                "histories",
                history?,
                "executions",
                execution?,
                "steps",
                step_id,
            ],
            &[],
            None,
        )?;
        ensure!(step["stepId"] == step_id, "paso de Tool Results inesperado");
        run.run_duration_ms = duration_ms(&step["runDuration"]);
        run.device_usage_ms = duration_ms(&step["deviceUsageDuration"]);
        if step.pointer("/outcome/inconclusiveDetail/abortedByUser") == Some(&json!(true)) {
            run.state = RunState::Cancelled;
        } else if step.pointer("/outcome/failureDetail/timedOut") == Some(&json!(true)) {
            run.state = RunState::Timeout;
        }
        let tool = &step["testExecutionStep"]["toolExecution"];
        let files = |key: &str| tool[key].as_array().map_or(&[][..], Vec::as_slice);
        let mut artifacts: Vec<_> = files("toolLogs")
            .iter()
            .map(|item| &item["fileUri"])
            .chain(
                files("toolOutputs")
                    .iter()
                    .map(|item| &item["output"]["fileUri"]),
            )
            .filter_map(Value::as_str)
            .filter_map(|uri| result_object(uri, &plan.result_bucket, session))
            .take(128)
            .collect();
        artifacts.sort_unstable();
        artifacts.dedup();
        let logs: Vec<_> = artifacts
            .iter()
            .filter(|(object, _)| {
                matches!(object.rsplit('/').next(), Some("logcat" | "logcat.txt"))
            })
            .collect();
        run.artifacts = artifacts
            .iter()
            .map(|(object, generation)| {
                let uri = format!("gs://{}/{object}", plan.result_bucket);
                match generation {
                    Some(generation) => format!("{uri}#{generation}"),
                    None => uri,
                }
            })
            .collect();
        if logs.is_empty() {
            return Ok(());
        }
        ensure!(
            logs.len() == 1,
            "la ejecución tiene más de un Logcat candidato"
        );
        let (object, generation) = *logs[0];
        let mut query = vec![("alt", "media")];
        if let Some(generation) = generation {
            query.push(("generation", generation));
        }
        let mut bytes = Vec::new();
        self.storage(&plan.result_bucket, object, &query)?
            .take(MAX_LOG + 1)
            .read_to_end(&mut bytes)?;
        ensure!(bytes.len() as u64 <= MAX_LOG, "Logcat supera 64 MiB");
        run.log_sha256 = Some(format!("{:x}", Sha256::digest(&bytes)));
        if let Some((reported_session, state)) = qa_finish(&String::from_utf8_lossy(&bytes)) {
            ensure!(
                reported_session == session,
                "el recibo QA pertenece a otra sesión"
            );
            run.qa_session = Some(reported_session.into());
            run.qa_state = Some(state.into());
        }
        Ok(())
    }
}

impl<T: Google> DeviceLab for Firebase<T> {
    type Plan = Plan;

    fn catalog(&self, project: &str) -> Result<Vec<Device>> {
        ensure!(valid_id(project), "proyecto Firebase inválido");
        let data = self.json(
            Service::Testing,
            Method::GET,
            &["v1", "testEnvironmentCatalog", "ANDROID"],
            &[("projectId", project)],
            None,
        )?;
        let models = data
            .pointer("/androidDeviceCatalog/models")
            .and_then(Value::as_array)
            .context("catálogo Android ausente")?;
        Ok(models
            .iter()
            .filter_map(|item| {
                let list = |key: &str| {
                    item[key]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter_map(Value::as_str)
                        .map(str::to_owned)
                        .collect::<Vec<_>>()
                };
                Some(Device {
                    model: item["id"].as_str()?.into(),
                    name: item["name"].as_str()?.into(),
                    physical: item["form"] == "PHYSICAL",
                    abis: list("supportedAbis"),
                    versions: list("supportedVersionIds"),
                    available_versions: item["perVersionInfo"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter(|v| {
                            matches!(
                                v["deviceCapacity"].as_str(),
                                Some(
                                    "DEVICE_CAPACITY_HIGH"
                                        | "DEVICE_CAPACITY_MEDIUM"
                                        | "DEVICE_CAPACITY_LOW"
                                        | "HIGH"
                                        | "MEDIUM"
                                        | "LOW"
                                )
                            )
                        })
                        .filter_map(|v| v["versionId"].as_str())
                        .map(str::to_owned)
                        .collect(),
                })
            })
            .collect())
    }

    fn submit(&self, plan: &Plan, session: &str, token: &str, prepare: bool) -> Result<String> {
        plan.validate()?;
        ensure!(
            is_hex(session, 32) && is_hex(token, 64),
            "credencial QA inválida"
        );
        let data = self.json(
            Service::Testing,
            Method::POST,
            &["v1", "projects", &plan.project, "testMatrices"],
            &[("requestId", &request_id(session))],
            Some(&plan.body(session, token, prepare)),
        )?;
        let id = data["testMatrixId"]
            .as_str()
            .filter(|id| valid_id(id))
            .context("Firebase no devolvió un ID válido")?;
        ensure!(
            data["projectId"] == plan.project,
            "proyecto de matriz inesperado"
        );
        Ok(id.into())
    }

    fn inspect(&self, plan: &Plan, session: &str, id: &str, collect: bool) -> Result<Run> {
        ensure!(
            valid_id(id) && is_hex(session, 32),
            "identificador de matriz o sesión inválido"
        );
        let matrix = self.json(
            Service::Testing,
            Method::GET,
            &["v1", "projects", &plan.project, "testMatrices", id],
            &[],
            None,
        )?;
        let test = &matrix["testSpecification"]["androidInstrumentationTest"];
        ensure!(
            matrix["testMatrixId"] == id
                && matrix["projectId"] == plan.project
                && matrix
                    .pointer("/resultStorage/googleCloudStorage/gcsPath")
                    .and_then(Value::as_str)
                    .is_some_and(|p| p.trim_end_matches('/') == plan.results(session))
                && matrix.pointer("/environmentMatrix/androidDeviceList/androidDevices")
                    == Some(&json!([plan.android_device()]))
                && test["testTargets"] == json!([TARGET])
                && test["appApk"]["gcsPath"] == plan.apk(&plan.app_sha256)
                && test["testApk"]["gcsPath"] == plan.apk(&plan.test_sha256),
            "el plan no coincide con la matriz de Firebase"
        );
        let state = match (matrix["state"].as_str(), matrix["outcomeSummary"].as_str()) {
            (Some("VALIDATING" | "PENDING"), _) => RunState::Queued,
            (Some("RUNNING"), _) => RunState::Running,
            (Some("FINISHED"), Some("SUCCESS")) => RunState::Complete,
            (Some("FINISHED"), Some("FAILURE")) => RunState::TestFailure,
            (Some("CANCELLED"), _) => RunState::Cancelled,
            (
                Some("FINISHED" | "INVALID" | "ERROR" | "INCONCLUSIVE" | "UNSUPPORTED_ENVIRONMENT"),
                _,
            ) => RunState::InfrastructureFailure,
            _ => anyhow::bail!("estado desconocido de Firebase"),
        };
        let mut run = Run {
            id: id.into(),
            state,
            artifacts: vec![],
            log_sha256: None,
            qa_state: None,
            qa_session: None,
            run_duration_ms: None,
            device_usage_ms: None,
        };
        if collect
            && matches!(
                state,
                RunState::Complete | RunState::TestFailure | RunState::InfrastructureFailure
            )
            && matrix
                .pointer("/testExecutions/0/toolResultsStep")
                .is_some()
        {
            self.collect(plan, session, &matrix, &mut run)?;
        }
        Ok(run)
    }
}

fn result_object<'a>(
    uri: &'a str,
    bucket: &str,
    session: &str,
) -> Option<(&'a str, Option<&'a str>)> {
    if uri.len() > 1024 || uri.contains('?') {
        return None;
    }
    let path = [
        "gs://",
        "https://storage.googleapis.com/",
        "http://storage.googleapis.com/",
    ]
    .into_iter()
    .find_map(|prefix| uri.strip_prefix(prefix))?;
    let (actual_bucket, path) = path.split_once('/')?;
    if actual_bucket != bucket || !path.starts_with(&format!("are/{session}/")) {
        return None;
    }
    match path.split_once('#') {
        Some((name, generation)) if generation.parse::<u64>().is_ok() => {
            Some((name, Some(generation)))
        }
        None => Some((path, None)),
        _ => None,
    }
}

fn duration_ms(value: &Value) -> Option<u64> {
    let seconds = value["seconds"].as_str()?.parse::<u64>().ok()?;
    let nanos = value["nanos"].as_u64().unwrap_or(0);
    (nanos < 1_000_000_000).then_some(
        seconds
            .saturating_mul(1000)
            .saturating_add(nanos / 1_000_000),
    )
}

fn qa_finish(log: &str) -> Option<(&str, &str)> {
    let mut receipts = log.lines().filter_map(|line| {
        let (tag, data) = line.rsplit_once("ARE-GPU-QA: ARE_CLOUD_OUTCOME ")?;
        if !tag
            .trim_end()
            .ends_with(|c: char| c.is_ascii_digit() || c == 'I')
            && !tag.trim().is_empty()
        {
            return None;
        }
        let (session, state) = data.trim().split_once(' ')?;
        (is_hex(session, 32)
            && matches!(
                state,
                "presentation_reported"
                    | "inconclusive"
                    | "paused_budget"
                    | "expired"
                    | "cancelled"
            ))
        .then_some((session, state))
    });
    let receipt = receipts.next()?;
    receipts.next().is_none().then_some(receipt)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{cell::RefCell, collections::VecDeque, io::Cursor};

    const SESSION: &str = "0123456789abcdef0123456789abcdef";

    type Exchange = (Method, Vec<String>, Vec<u8>);
    struct FakeGoogle(RefCell<VecDeque<Exchange>>);

    impl FakeGoogle {
        fn push(&self, method: Method, path: &[&str], bytes: Vec<u8>) {
            self.0.borrow_mut().push_back((
                method,
                path.iter().map(|part| (*part).into()).collect(),
                bytes,
            ));
        }
        fn reply(&self, method: Method, path: &[&str], value: Value) {
            self.push(method, path, value.to_string().into_bytes());
        }
    }

    impl Google for FakeGoogle {
        fn request(
            &self,
            _: Service,
            method: Method,
            path: &[&str],
            query: &[(&str, &str)],
            body: Option<&Value>,
        ) -> Result<Box<dyn Read>> {
            let (expected_method, expected_path, bytes) = self
                .0
                .borrow_mut()
                .pop_front()
                .context("unexpected request")?;
            assert_eq!(method, expected_method);
            assert_eq!(path, expected_path);
            if method == Method::POST {
                assert_eq!(query, [("requestId", request_id(SESSION).as_str())]);
                let request = body.unwrap();
                assert_eq!(request["failFast"], true);
                assert_eq!(request["flakyTestAttempts"], 0);
                assert_eq!(
                    request["testSpecification"]["androidInstrumentationTest"]["testTargets"],
                    json!([TARGET])
                );
                assert_eq!(
                    request["environmentMatrix"]["androidDeviceList"]["androidDevices"]
                        .as_array()
                        .unwrap()
                        .len(),
                    1
                );
                assert_eq!(
                    request["testSpecification"]["testSetup"]["environmentVariables"][1]["value"],
                    SESSION
                );
            }
            Ok(Box::new(Cursor::new(bytes)))
        }
    }

    fn plan() -> Plan {
        Plan {
            schema: 1,
            project: "fixture-project".into(),
            coordinator_https: "https://qa.example.invalid".into(),
            target: Target {
                model: "fixture-unknown".into(),
                api: "35".into(),
                locale: "en".into(),
                orientation: "portrait".into(),
            },
            timeout_seconds: 2400,
            apk_bucket: "apk-fixture".into(),
            result_bucket: "result-fixture".into(),
            app_sha256: hash("app"),
            test_sha256: hash("test"),
            certificate_sha256: hash("cert"),
        }
    }

    fn catalog(plan: &Plan) -> Value {
        json!({"androidDeviceCatalog":{"models":[{"id":plan.target.model,"name":"unseen device","form":"PHYSICAL",
            "supportedAbis":["35:arm64-v8a"],"supportedVersionIds":["35"],"perVersionInfo":[{"versionId":"35","deviceCapacity":"DEVICE_CAPACITY_MEDIUM"}]}]}})
    }

    #[test]
    fn firebase_fixture_verifies_inputs_and_links_one_matrix_to_its_exact_result() -> Result<()> {
        let plan = plan();
        let google = FakeGoogle(RefCell::new(VecDeque::new()));
        google.reply(
            Method::GET,
            &["v1", "testEnvironmentCatalog", "ANDROID"],
            catalog(&plan),
        );
        for (digest, contents) in [(&plan.app_sha256, "app"), (&plan.test_sha256, "test")] {
            let name = format!("are-apk/{digest}.apk");
            let path = ["storage", "v1", "b", "apk-fixture", "o", &name];
            google.reply(Method::GET, &path, json!({"name":name,"bucket":plan.apk_bucket,"generation":"123","temporaryHold":true,"size":contents.len().to_string()}));
            google.push(Method::GET, &path, contents.as_bytes().to_vec());
        }
        let path = ["v1", "projects", "fixture-project", "testMatrices"];
        google.reply(
            Method::POST,
            &path,
            json!({"projectId":"fixture-project","testMatrixId":"matrix-1"}),
        );
        let path = [
            "v1",
            "projects",
            "fixture-project",
            "testMatrices",
            "matrix-1",
        ];
        let mut matrix = plan.body(SESSION, "", true);
        matrix["projectId"] = json!("fixture-project");
        matrix["testMatrixId"] = json!("matrix-1");
        matrix["state"] = json!("PENDING");
        google.reply(Method::GET, &path, matrix.clone());
        matrix["state"] = json!("RUNNING");
        google.reply(Method::GET, &path, matrix.clone());
        matrix["state"] = json!("FINISHED");
        matrix["outcomeSummary"] = json!("SUCCESS");
        matrix["testExecutions"] = json!([{"matrixId":"matrix-1","projectId":"fixture-project","environment":{"androidDevice":plan.android_device()},
            "toolResultsStep":{"projectId":"fixture-project","historyId":"history","executionId":"exec","stepId":"step"}}]);
        google.reply(Method::GET, &path, matrix.clone());
        let log_object = format!("are/{SESSION}/pixel-35/logcat");
        google.reply(Method::GET, &["toolresults","v1beta3","projects","fixture-project","histories","history","executions","exec","steps","step"],
            json!({"stepId":"step","runDuration":{"seconds":"62","nanos":500_000_000},
                "testExecutionStep":{"toolExecution":{"toolLogs":[{"fileUri":format!("gs://result-fixture/{log_object}#42")},{"fileUri":"gs://other-bucket/logcat"}],
                    "toolOutputs":[{"output":{"fileUri":format!("https://storage.googleapis.com/result-fixture/are/{SESSION}/result.xml")}}]}}}));
        let log = format!(
            "11-21 10:11:12.123 100 101 I ARE-GPU-QA: ARE_CLOUD_OUTCOME {SESSION} presentation_reported\n"
        );
        google.push(
            Method::GET,
            &["storage", "v1", "b", "result-fixture", "o", &log_object],
            log.as_bytes().to_vec(),
        );
        matrix["environmentMatrix"]["androidDeviceList"]["androidDevices"][0]["androidVersionId"] =
            json!("34");
        google.reply(Method::GET, &path, matrix);
        let lab = Firebase::new(google);
        lab.preflight(&plan)?;
        let id = lab.submit(&plan, SESSION, &"1".repeat(64), true)?;
        assert_eq!(id, "matrix-1");
        assert_eq!(
            lab.inspect(&plan, SESSION, &id, false)?.state,
            RunState::Queued
        );
        assert_eq!(
            lab.inspect(&plan, SESSION, &id, false)?.state,
            RunState::Running
        );
        let result = lab.inspect(&plan, SESSION, &id, true)?;
        assert_eq!(result.state, RunState::Complete);
        assert_eq!(result.qa_state.as_deref(), Some("presentation_reported"));
        assert_eq!(result.log_sha256.as_deref(), Some(hash(&log).as_str()));
        assert_eq!(result.artifacts.len(), 2);
        assert_eq!(result.run_duration_ms, Some(62_500));
        assert!(lab.inspect(&plan, SESSION, &id, true).is_err());
        assert!(lab.google.0.borrow().is_empty());
        Ok(())
    }

    #[test]
    fn bad_apk_and_duplicate_log_markers_cannot_be_confirmed() {
        let plan = plan();
        let google = FakeGoogle(RefCell::new(VecDeque::new()));
        google.reply(
            Method::GET,
            &["v1", "testEnvironmentCatalog", "ANDROID"],
            catalog(&plan),
        );
        let name = format!("are-apk/{}.apk", plan.app_sha256);
        google.reply(Method::GET, &["storage","v1","b","apk-fixture","o",&name],
            json!({"name":name,"bucket":"apk-fixture","temporaryHold":false,"generation":"123","size":"3"}));
        assert!(Firebase::new(google).preflight(&plan).is_err());
        let marker = format!("I ARE-GPU-QA: ARE_CLOUD_OUTCOME {SESSION} presentation_reported\n");
        assert!(qa_finish(&marker.repeat(2)).is_none());
    }
}

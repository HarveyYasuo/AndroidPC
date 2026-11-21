//! The model selects only typed experiments. Drivers, packages and ADB arguments are supervisor-owned.
use crate::{
    memory::{Memory, hash, now_ms},
    provider::{ModelCall, Provider, Stage},
};
use anyhow::{Context, Result, ensure};
use clap::{Args, ValueEnum};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    io::Read,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

const PACKAGE: &str = "com.harvey.androidpc.areqa";
const INSTRUMENTATION: &str =
    "com.harvey.androidpc.areqa.test/androidx.test.runner.AndroidJUnitRunner";
const TEST: &str = "com.harvey.pcruntimeparaandroid.AreGpuTest#probe";
const PROTOCOL: u8 = 1;
const READ_LIMIT: u64 = 24 * 1024;

#[derive(Args)]
pub struct Options {
    /// ADB executable path. The agent cannot change it.
    #[arg(long)]
    adb: PathBuf,
    /// Explicitly authorized local ADB target.
    #[arg(long)]
    device: String,
    /// Approved pinned ICDs, in addition to the device's default ICD.
    #[arg(long, value_enum)]
    allow_driver: Vec<Driver>,
    /// Previous run to consult after confirming the current Vulkan identity.
    /// Omit this to run blind. Legacy QA/device history is never sent.
    #[arg(long, alias = "resume")]
    reuse: Option<String>,
    /// Permit one fixed catalog and Ubuntu preparation inside the isolated QA package.
    #[arg(long)]
    allow_prepare: bool,
    #[arg(long, default_value_t = 8, value_parser = clap::value_parser!(u8).range(3..=9))]
    rounds: u8,
    #[arg(long, default_value_t = 30, value_parser = clap::value_parser!(u16).range(1..=40))]
    minutes: u16,
    #[arg(long)]
    endpoint: Option<String>,
    #[arg(long)]
    model: Option<String>,
    #[arg(long)]
    allow_remote: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "snake_case")]
pub enum Driver {
    Default,
    PanvkKbase,
    DdTurnip,
}

impl Driver {
    pub(crate) fn id(self) -> &'static str {
        match self {
            Self::Default => "default",
            Self::PanvkKbase => "panvk_kbase",
            Self::DdTurnip => "dd_turnip",
        }
    }

    fn constraint(self) -> (&'static str, u64, &'static str) {
        match self {
            Self::Default => ("default loader ICD", 0, ""),
            Self::PanvkKbase => (
                "approved ARM64 glibc PanVK; needs mali_kbase",
                0x13b5,
                "mali0_test_rw=yes",
            ),
            Self::DdTurnip => (
                "approved ARM64 glibc DD-Turnip; needs KGSL",
                0x5143,
                "kgsl_test_rw=yes",
            ),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Probe {
    AndroidVulkan,
    ProotInventory,
    PrepareRuntime,
    IcdDependencies,
    GuestVulkan,
    Box64Wine,
    VulkanPresent,
    DxvkPresent,
    CompareResults,
}

impl Probe {
    pub(crate) fn id(self) -> &'static str {
        match self {
            Self::AndroidVulkan => "android_vulkan",
            Self::ProotInventory => "proot_inventory",
            Self::PrepareRuntime => "prepare_runtime",
            Self::IcdDependencies => "icd_dependencies",
            Self::GuestVulkan => "guest_vulkan",
            Self::Box64Wine => "box64_wine",
            Self::VulkanPresent => "vulkan_present",
            Self::DxvkPresent => "dxvk_present",
            Self::CompareResults => "compare_results",
        }
    }

    pub(crate) fn timeout(self) -> Duration {
        Duration::from_secs(match self {
            Self::PrepareRuntime => 1340,
            Self::DxvkPresent => 400,
            _ => 65,
        })
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Action {
    pub probe: Probe,
    pub driver: Driver,
    pub immediate: bool,
}

impl Action {
    pub(crate) fn new(probe: Probe, driver: Driver) -> Self {
        Self {
            probe,
            driver,
            immediate: false,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Decision {
    pub hypothesis: String,
    pub action: Option<Action>,
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) struct Observation {
    pub action: Action,
    pub evidence: Value,
}

#[derive(Debug, Serialize, Deserialize)]
struct Report {
    schema: u8,
    id: String,
    transport: String,
    provider: String,
    model: String,
    reuse_requested: Option<String>,
    memory_shared: bool,
    status: String,
    decisions: Vec<Decision>,
    calls: Vec<ModelCall>,
    observations: Vec<Observation>,
}

pub(crate) trait Backend {
    fn run(&self, action: Action, nonce: &str) -> Result<Value>;
}

pub(crate) struct Adb {
    pub executable: PathBuf,
    pub target: String,
}

impl Backend for Adb {
    fn run(&self, action: Action, nonce: &str) -> Result<Value> {
        let mut command = Command::new(&self.executable);
        command.args([
            "-s",
            &self.target,
            "shell",
            "am",
            "instrument",
            "-w",
            "-r",
            "-e",
            "class",
            TEST,
            "-e",
            "areNonce",
            nonce,
            "-e",
            "areOperation",
            action.probe.id(),
            "-e",
            "areDriver",
            action.driver.id(),
            "-e",
            "areImmediate",
            if action.immediate { "true" } else { "false" },
            "-e",
            "areProvision",
            if action.probe == Probe::PrepareRuntime {
                "true"
            } else {
                "false"
            },
            INSTRUMENTATION,
        ]);
        let mut child = command
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .context("no se pudo iniciar ADB")?;
        let stdout = child.stdout.take().context("sin stdout de ADB")?;
        let stderr = child.stderr.take().context("sin stderr de ADB")?;
        let stdout = thread::spawn(move || read_output(stdout));
        let stderr = thread::spawn(move || read_output(stderr));
        let deadline = Instant::now() + action.probe.timeout();
        let status = loop {
            if let Some(status) = child.try_wait()? {
                break status;
            }
            if Instant::now() >= deadline {
                let _ = child.kill();
                child.wait()?;
                // The host may cancel only this isolated QA package.
                let cleanup = Command::new(&self.executable)
                    .args(["-s", &self.target, "shell", "am", "force-stop", PACKAGE])
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .spawn();
                if let Ok(mut cleanup) = cleanup {
                    for _ in 0..40 {
                        if cleanup.try_wait()?.is_some() {
                            break;
                        }
                        thread::sleep(Duration::from_millis(25));
                    }
                    if cleanup.try_wait()?.is_none() {
                        let _ = cleanup.kill();
                        cleanup.wait()?;
                    }
                }
                anyhow::bail!("se agotó el tiempo de instrumentación en ADB");
            }
            thread::sleep(Duration::from_millis(25));
        };
        let output = stdout
            .join()
            .map_err(|_| anyhow::anyhow!("falló la lectura ADB"))??;
        let errors = stderr
            .join()
            .map_err(|_| anyhow::anyhow!("falló la lectura ADB"))??;
        ensure!(
            status.success(),
            "ADB rechazó la sonda: {}",
            compact(&errors, 240)
        );
        parse_receipt(&output, action, nonce)
    }
}

fn read_output(reader: impl Read) -> Result<String> {
    let mut bytes = Vec::new();
    reader.take(READ_LIMIT + 1).read_to_end(&mut bytes)?;
    ensure!(
        bytes.len() as u64 <= READ_LIMIT,
        "salida ADB fuera de límite"
    );
    Ok(String::from_utf8(bytes)?)
}

fn parse_receipt(output: &str, action: Action, nonce: &str) -> Result<Value> {
    let mut receipts = output
        .lines()
        .filter_map(|line| line.trim().strip_prefix("INSTRUMENTATION_STATUS: are_gpu="));
    let raw = receipts.next().with_context(|| {
        let diagnostic = output
            .lines()
            .filter(|line| {
                line.contains("Error")
                    || line.contains("Failure")
                    || line.contains("INSTRUMENTATION_FAILED")
            })
            .take(3)
            .collect::<Vec<_>>()
            .join(" ");
        format!(
            "ARE QA no devolvió evidencia: {}",
            compact(&diagnostic, 240)
        )
    })?;
    ensure!(
        receipts.next().is_none()
            && output
                .lines()
                .any(|line| line.trim() == "INSTRUMENTATION_CODE: -1"),
        "la instrumentación no devolvió un resultado completo y único"
    );
    let data: Value = serde_json::from_str(raw)?;
    ensure!(
        data["schema"] == PROTOCOL
            && data["nonce"] == nonce
            && data["operation"] == action.probe.id()
            && data["driver"] == action.driver.id()
            && data["immediate"] == action.immediate
            && matches!(
                data["outcome"].as_str(),
                Some("passed" | "failed" | "blocked" | "rejected")
            ),
        "resultado de instrumentación incompatible con la solicitud"
    );
    Ok(data)
}

pub fn execute(options: Options, directory: &Path) -> Result<Value> {
    ensure!(options.adb.is_file(), "adb no existe");
    ensure!(
        !options.device.is_empty()
            && options.device.len() <= 128
            && options
                .device
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._:-".contains(&b)),
        "identificador ADB inválido"
    );
    let endpoint = options
        .endpoint
        .or_else(|| std::env::var("ARE_CHAT_URL").ok())
        .context("configura ARE_CHAT_URL o --endpoint")?;
    let model = options
        .model
        .or_else(|| std::env::var("ARE_MODEL").ok())
        .context("configura ARE_MODEL o --model")?;
    let mut provider = Provider::chat(&endpoint, model, options.allow_remote)?;
    let memory = Memory::open(directory)?;
    let prior: Option<Report> = options
        .reuse
        .as_deref()
        .map(|id| {
            ensure!(
                id.len() == 16 && id.bytes().all(|ch| ch.is_ascii_hexdigit()),
                "ID de sesión inválido"
            );
            memory
                .gpu_agent_run(id)?
                .context("sesión anterior inexistente")
        })
        .transpose()?;
    let backend = Adb {
        executable: options.adb,
        target: options.device,
    };
    let id = nonce(&format!("{}:{}", std::process::id(), now_ms()));
    let report = Report {
        schema: PROTOCOL,
        id,
        transport: "adb".into(),
        provider: provider.label().into(),
        model: provider.model().into(),
        reuse_requested: options.reuse,
        memory_shared: false,
        status: "running".into(),
        decisions: Vec::new(),
        calls: Vec::new(),
        observations: Vec::new(),
    };
    supervise(
        &backend,
        &memory,
        &mut provider,
        report,
        prior.as_ref(),
        &options.allow_driver,
        (
            options.rounds,
            Duration::from_secs(u64::from(options.minutes) * 60),
            options.allow_prepare,
        ),
    )
}

fn supervise(
    backend: &impl Backend,
    memory: &Memory,
    provider: &mut Provider,
    mut report: Report,
    prior: Option<&Report>,
    drivers: &[Driver],
    budget: (u8, Duration, bool),
) -> Result<Value> {
    let started = Instant::now();
    memory.save_gpu_agent_run(&report.id, &report)?;
    for _ in 0..budget.0 {
        let remaining = budget.1.saturating_sub(started.elapsed());
        let mut actions = allowed_actions(&report.observations, drivers, remaining);
        if may_prepare(&report.observations, budget.2, remaining) {
            actions.push(Action::new(Probe::PrepareRuntime, Driver::Default));
        }
        if actions.is_empty() {
            break;
        }
        let reuse = prior.and_then(|prior| compatible_memory(&report.observations, prior));
        report.memory_shared |= reuse.is_some();
        let input = planning_input(
            &report.observations,
            &actions,
            drivers,
            json!(reuse),
            remaining,
        );
        let decision: Result<Decision> = provider.ask(Stage::GpuPlan, &input, &mut report.calls);
        let mut decision = match decision {
            Ok(decision) => decision,
            Err(error) => {
                report.status = "provider_error".into();
                report.decisions.push(Decision {
                    hypothesis: compact(&error.to_string(), 240),
                    action: None,
                });
                break;
            }
        };
        decision.hypothesis = compact(&decision.hypothesis, 320);
        let action = decision.action;
        report.decisions.push(decision);
        memory.save_gpu_agent_run(&report.id, &report)?;
        let Some(action) = action else { break };
        if !actions.contains(&action) {
            report.observations.push(Observation {
                action, evidence: json!({"outcome":"rejected","message":"el supervisor no autorizó esta operación en esta etapa"}),
            });
            memory.save_gpu_agent_run(&report.id, &report)?;
            continue;
        }
        if action.probe != Probe::CompareResults
            && action.probe.timeout() > budget.1.saturating_sub(started.elapsed())
        {
            report.status = "budget_exhausted".into();
            break;
        }
        let evidence = if action.probe == Probe::CompareResults {
            json!({"outcome":"passed","comparison":report.observations.iter().map(|entry|
                json!({"probe":entry.action.probe,"driver":entry.action.driver,"outcome":entry.evidence["outcome"],
                    "message":entry.evidence["message"]})).collect::<Vec<_>>()})
        } else {
            eprintln!("ARE GPU {} | {}", report.id, action.probe.id());
            let nonce = nonce(&format!("{}:{}", report.id, report.observations.len()));
            backend.run(action, &nonce).unwrap_or_else(|err| {
                json!({"outcome":"blocked","message":compact(&format!("{err:#}"), 420),"transport_error":true})
            })
        };
        let confirmed = confirms_presentation(action, &evidence);
        report.observations.push(Observation { action, evidence });
        memory.save_gpu_agent_run(&report.id, &report)?;
        if confirmed {
            report.status = "verified_physical_d3d11_xvfb".into();
            break;
        }
    }
    if report.status == "running" {
        report.status = "partial".into();
    }
    memory.save_gpu_agent_run(&report.id, &report)?;
    Ok(serde_json::to_value(report)?)
}

pub(crate) fn may_prepare(observed: &[Observation], permitted: bool, remaining: Duration) -> bool {
    permitted
        && remaining >= Probe::PrepareRuntime.timeout()
        && passed(observed, Probe::AndroidVulkan, Driver::Default)
            .is_some_and(|native| native["abi"] == "arm64-v8a")
        && observed.iter().any(|entry| {
            entry.action.probe == Probe::ProotInventory
                && entry.evidence["components"]["ready"] == false
        })
        && !observed
            .iter()
            .any(|entry| entry.action.probe == Probe::PrepareRuntime)
}

fn runtime_probe(observed: &[Observation]) -> Option<&Value> {
    passed(observed, Probe::PrepareRuntime, Driver::Default)
        .or_else(|| passed(observed, Probe::ProotInventory, Driver::Default))
}

pub(crate) fn allowed_actions(
    observations: &[Observation],
    drivers: &[Driver],
    remaining: Duration,
) -> Vec<Action> {
    let plain = Driver::Default;
    let mut actions = vec![
        Action::new(Probe::AndroidVulkan, plain),
        Action::new(Probe::ProotInventory, plain),
    ];
    if observations.len() >= 2 {
        actions.push(Action::new(Probe::CompareResults, plain));
    }
    if let (Some(native), Some(inventory)) = (
        passed(observations, Probe::AndroidVulkan, plain),
        runtime_probe(observations),
    ) && native["abi"] == "arm64-v8a"
    {
        let dxvk_ready = inventory["components"]["ready"] != false;
        if dxvk_ready {
            actions.push(Action::new(Probe::Box64Wine, plain));
        }
        for driver in [plain, Driver::PanvkKbase, Driver::DdTurnip] {
            let (_, vendor, node) = driver.constraint();
            if driver != plain
                && (!drivers.contains(&driver)
                    || native["vendor_id"] != vendor
                    || !inventory["inventory"]
                        .as_str()
                        .is_some_and(|raw| raw.split_whitespace().any(|field| field == node)))
            {
                continue;
            }
            if driver != plain {
                actions.push(Action::new(Probe::IcdDependencies, driver));
            }
            actions.push(Action::new(Probe::GuestVulkan, driver));
            if passed(observations, Probe::GuestVulkan, driver)
                .is_some_and(|result| result["physical_identity_matches"] == true)
            {
                actions.push(Action::new(Probe::VulkanPresent, driver));
                if dxvk_ready {
                    actions.push(Action::new(Probe::DxvkPresent, driver));
                    actions.push(Action {
                        probe: Probe::DxvkPresent,
                        driver,
                        immediate: true,
                    });
                }
            }
        }
    }
    actions.retain(|action| {
        !observations.iter().any(|entry| entry.action == *action)
            && (action.probe == Probe::CompareResults || action.probe.timeout() <= remaining)
    });
    actions
}

fn passed(observed: &[Observation], probe: Probe, driver: Driver) -> Option<&Value> {
    observed
        .iter()
        .find(|entry| {
            entry.action == Action::new(probe, driver) && entry.evidence["outcome"] == "passed"
        })
        .map(|entry| &entry.evidence)
}

pub(crate) fn confirms_presentation(action: Action, evidence: &Value) -> bool {
    action.probe == Probe::DxvkPresent
        && evidence["outcome"] == "passed"
        && evidence["physical_identity_matches"] == true
        && evidence["d3d11_readback_confirmed"] == true
        && evidence["present_count"] == 16
        && evidence["xvfb_colors_confirmed"] == true
}

fn compatible_memory(current: &[Observation], prior: &Report) -> Option<Value> {
    let native = |observations: &[Observation]| {
        passed(observations, Probe::AndroidVulkan, Driver::Default).cloned()
    };
    let (current_native, prior_native) = (native(current)?, native(&prior.observations)?);
    let keys = [
        "abi",
        "api",
        "kernel",
        "api_vulkan",
        "vendor_id",
        "device_id",
    ];
    if keys
        .iter()
        .any(|key| current_native[*key].is_null() || current_native[*key] != prior_native[*key])
    {
        return None;
    }
    let runtime = |observations: &[Observation]| runtime_probe(observations).cloned();
    let current_runtime = runtime(current);
    let prior_runtime = runtime(&prior.observations);
    let runtime_keys = [
        "inventory",
        "proot_version",
        "rootfs_version",
        "box64_version",
        "wine_version",
        "dxvk_version",
    ];
    let same_runtime = current_runtime
        .zip(prior_runtime)
        .is_some_and(|(current, previous)| {
            runtime_keys
                .iter()
                .all(|key| !current[*key].is_null() && current[*key] == previous[*key])
        });
    let same_driver = |old: &Observation| {
        passed(current, Probe::GuestVulkan, old.action.driver)
            .zip(passed(
                &prior.observations,
                Probe::GuestVulkan,
                old.action.driver,
            ))
            .is_some_and(|(current, prior)| {
                [
                    "artifact",
                    "driver_id",
                    "driver_version",
                    "advertised_extensions",
                ]
                .iter()
                .all(|key| !current[*key].is_null() && current[*key] == prior[*key])
            })
    };
    let missing = |entry: &Observation| {
        entry.action.probe == Probe::ProotInventory
            && entry.evidence["outcome"] == "blocked"
            && entry.evidence["rootfs"].is_boolean()
            && entry.evidence["proot"].is_boolean()
    };
    let observations: Vec<_> = prior
        .observations
        .iter()
        .filter(|entry| {
            entry.action.probe == Probe::AndroidVulkan
                || (same_runtime
                    && same_driver(entry)
                    && matches!(
                        entry.action.probe,
                        Probe::VulkanPresent | Probe::DxvkPresent
                    ))
                || (missing(entry)
                    && current
                        .iter()
                        .filter(|current| missing(current))
                        .any(|current| {
                            current.evidence["rootfs"] == entry.evidence["rootfs"]
                                && current.evidence["proot"] == entry.evidence["proot"]
                        }))
        })
        .map(model_observation)
        .collect();
    Some(
        json!({"id":prior.id,"status":"guidance_only","observations":observations,
        "runtime_revalidated":same_runtime,"requires_fresh_verification":true}),
    )
}

pub(crate) fn planning_input(
    observations: &[Observation],
    actions: &[Action],
    drivers: &[Driver],
    memory: Value,
    remaining: Duration,
) -> Value {
    let catalog: Vec<_> = [Driver::Default, Driver::PanvkKbase, Driver::DdTurnip]
        .into_iter()
        .filter(|driver| *driver == Driver::Default || drivers.contains(driver))
        .map(|driver| json!({"driver":driver,"requirements":driver.constraint().0}))
        .collect();
    json!({
        "objective":"Diagnose the first unverified graphics stage and, when possible, prove hardware D3D11/DXVK presentation in isolated Xvfb.",
        "observations":observations.iter().map(model_observation).collect::<Vec<_>>(),
        "available_actions":actions,"driver_catalog":catalog,"compatible_memory":memory,
        "remaining_seconds":remaining.as_secs(),
    })
}

fn model_observation(entry: &Observation) -> Value {
    let mut evidence = entry.evidence.clone();
    if let Some(fields) = evidence.as_object_mut() {
        fields.remove("nonce");
        fields.remove("host_graphics_sha256");
        fields.remove("default_vulkan_sha256");
        if let Some(logs) = fields.get_mut("logs").and_then(Value::as_array_mut) {
            logs.truncate(6);
        }
    }
    json!({"action":entry.action,"evidence":evidence})
}

fn compact(raw: &str, max: usize) -> String {
    raw.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .take(max)
        .collect()
}

fn nonce(seed: &str) -> String {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    hash(&format!("{seed}:{now}"))[..16].into()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn native(kernel: &str) -> Observation {
        Observation {
            action: Action::new(Probe::AndroidVulkan, Driver::Default),
            evidence: json!({"outcome":"passed","abi":"arm64-v8a","api":34,
                "kernel":kernel,"api_vulkan":"1.1.177","vendor_id":0x13b5,"device_id":123}),
        }
    }

    #[test]
    fn missing_runtime_requires_consent_and_success_unlocks_guest_probes() {
        let full_budget = Duration::from_secs(1_800);
        let prep = Action::new(Probe::PrepareRuntime, Driver::Default);
        let mut observed = vec![
            native("kernel"),
            Observation {
                action: Action::new(Probe::ProotInventory, Driver::Default),
                evidence: json!({"outcome":"blocked","failure_kind":"infrastructure",
                "components":{"ready":false,"rootfs":false,"proot":true}}),
            },
        ];
        assert!(!may_prepare(&observed, false, full_budget));
        assert!(!may_prepare(&observed, true, Duration::from_secs(65)));
        assert!(may_prepare(&observed, true, full_budget));
        let guest = Action::new(Probe::GuestVulkan, Driver::PanvkKbase);
        assert!(!allowed_actions(&observed, &[Driver::PanvkKbase], full_budget).contains(&guest));
        observed.push(Observation {
            action: prep,
            evidence: json!({
                "outcome":"passed","inventory":"mali0_test_rw=yes glibc=2.39",
                "components":{"ready":true}
            }),
        });
        assert!(!may_prepare(&observed, true, full_budget));
        assert!(allowed_actions(&observed, &[Driver::PanvkKbase], full_budget).contains(&guest));
    }

    #[test]
    fn supervisor_requires_driver_opt_in_interface_and_fresh_physical_probe() {
        let mut observations = vec![native("kernel")];
        let first = allowed_actions(
            &observations,
            &[Driver::PanvkKbase],
            Duration::from_secs(500),
        );
        assert!(first.iter().all(|a| a.driver == Driver::Default));
        observations.push(Observation {
            action: Action::new(Probe::ProotInventory, Driver::Default),
            evidence: json!({"outcome":"passed","inventory":"mali0_test_rw=yes glibc=2.39"}),
        });
        let pinned = Action::new(Probe::GuestVulkan, Driver::PanvkKbase);
        let end = Action::new(Probe::DxvkPresent, Driver::PanvkKbase);
        assert!(!allowed_actions(&observations, &[], Duration::from_secs(500)).contains(&pinned));
        let next = allowed_actions(
            &observations,
            &[Driver::DdTurnip, Driver::PanvkKbase],
            Duration::from_secs(500),
        );
        assert!(next.contains(&pinned));
        assert!(!next.contains(&end));
        assert!(next.iter().all(|a| a.driver != Driver::DdTurnip));
        observations.push(Observation {
            action: pinned,
            evidence: json!({
                "outcome":"passed","physical_identity_matches":true
            }),
        });
        assert!(
            allowed_actions(
                &observations,
                &[Driver::PanvkKbase],
                Duration::from_secs(500)
            )
            .contains(&end)
        );
        assert!(
            !allowed_actions(
                &observations,
                &[Driver::PanvkKbase],
                Duration::from_secs(399)
            )
            .contains(&end)
        );
    }

    #[test]
    fn mismatched_receipts_and_nominal_success_cannot_certify_presentation() {
        let action = Action::new(Probe::DxvkPresent, Driver::Default);
        let payload = json!({"schema":1,"nonce":"aabb","operation":"dxvk_present",
            "driver":"default","immediate":false,"outcome":"passed"});
        let stdout =
            format!("INSTRUMENTATION_STATUS: are_gpu={payload}\nINSTRUMENTATION_CODE: -1\n");
        assert!(parse_receipt(&stdout, action, "bbaa").is_err());
        assert!(parse_receipt(&stdout.replace("CODE: -1", "CODE: 0"), action, "aabb").is_err());
        assert!(!confirms_presentation(
            action,
            &parse_receipt(&stdout, action, "aabb").unwrap()
        ));
        let verified = json!({"outcome":"passed","physical_identity_matches":true,
            "d3d11_readback_confirmed":true,"present_count":16,"xvfb_colors_confirmed":true});
        assert!(confirms_presentation(action, &verified));
    }

    #[test]
    fn memory_checks_identity_and_never_promotes_partial_observations() {
        let absent = || Observation {
            action: Action::new(Probe::ProotInventory, Driver::Default),
            evidence: json!({"outcome":"blocked","rootfs":false,"proot":false}),
        };
        let prior = Report {
            schema: PROTOCOL,
            id: "prior".into(),
            transport: "adb".into(),
            provider: "fixture".into(),
            model: "fixture".into(),
            reuse_requested: None,
            memory_shared: false,
            status: "partial".into(),
            decisions: Vec::new(),
            calls: Vec::new(),
            observations: vec![native("kernel"), absent()],
        };
        assert!(compatible_memory(&[], &prior).is_none());
        assert!(compatible_memory(&[native("updated")], &prior).is_none());
        let same = compatible_memory(&[native("kernel"), absent()], &prior).unwrap();
        assert_eq!(same["observations"].as_array().unwrap().len(), 2);
        assert_eq!(same["requires_fresh_verification"], true);
        assert_eq!(same["runtime_revalidated"], false);
    }
}

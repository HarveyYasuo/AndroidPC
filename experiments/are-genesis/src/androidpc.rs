//! AndroidPC QA evidence adapter. It reads existing observations and never starts a test or installs a driver.
use crate::memory::{Memory, hash, now_ms};
use anyhow::{Context, Result, ensure};
use clap::{Subcommand, ValueEnum};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    borrow::Cow,
    fs::File,
    io::{self, Read},
    path::{Path, PathBuf},
};

const TAG: &str = "AndroidPC-TestLab:";
const MAX_LOG: u64 = 8 * 1024 * 1024;
const GREEN: &str = "#00ff00";
const MAGENTA: &str = "#ff00ff";

#[derive(Subcommand)]
pub enum Command {
    /// Dirige sondas físicas locales desde un agente real.
    Agent(crate::gpu_agent::Options),
    /// Lee una ejecución del log y elige qué comprobar a continuación.
    Assess {
        /// Logcat de instrumentación con -v threadtime, o - para stdin.
        log: PathBuf,
        #[arg(long, value_enum, default_value_t = Origin::Excerpt)]
        source: Origin,
        /// Identificador Git o SHA-256 del par de APK de QA, declarado por el operador.
        #[arg(long)]
        build: Option<String>,
        /// Guarda solo el informe, con deduplicación por ejecución.
        #[arg(long)]
        record: bool,
    },
    /// Muestra los informes locales registrados.
    History {
        #[arg(long, default_value_t = 10, value_parser = clap::value_parser!(u16).range(1..=100))]
        limit: u16,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "snake_case")]
pub enum Origin {
    Firebase,
    Adb,
    Excerpt,
    Simulated,
}

impl Origin {
    fn declared_physical(self) -> bool {
        matches!(self, Self::Firebase | Self::Adb)
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum State {
    #[default]
    Unobserved,
    Passed,
    Failed,
    Conflicting,
}

impl State {
    fn observe(&mut self, passed: bool) {
        *self = match (*self, passed) {
            (Self::Unobserved | Self::Passed, true) => Self::Passed,
            (Self::Unobserved | Self::Failed, false) => Self::Failed,
            _ => Self::Conflicting,
        };
    }
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct Stages {
    android_vulkan: State,
    runtime_setup: State,
    proot_vulkan: State,
    wine_prefix: State,
    d3d11_readback: State,
    d3d11_present_calls: State,
    xvfb_presentation: State,
}

impl Stages {
    fn ordered(&self) -> [(&'static str, State); 7] {
        [
            ("android_vulkan", self.android_vulkan),
            ("runtime_setup", self.runtime_setup),
            ("proot_vulkan", self.proot_vulkan),
            ("wine_prefix", self.wine_prefix),
            ("d3d11_readback", self.d3d11_readback),
            ("d3d11_present_calls", self.d3d11_present_calls),
            ("xvfb_presentation", self.xvfb_presentation),
        ]
    }

    fn complete(&self) -> bool {
        self.ordered()
            .iter()
            .all(|(_, state)| *state == State::Passed)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
struct AndroidGpu {
    name: String,
    vendor_id: u32,
    device_id: u32,
    vulkan_api: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
struct GuestGpu {
    renderer: String,
    driver: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct Capture {
    color: String,
    window_exact: bool,
    root_exact: bool,
}

#[derive(PartialEq, Eq)]
struct D3dAdapter {
    name: String,
    vendor: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum QaMode {
    KnownModel,
    MatchingReference,
    CandidateProbe,
    Discovery,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum QaReason {
    ApprovedModel,
    #[serde(rename = "turnip_730_api34")]
    Turnip730Api34,
    #[serde(rename = "panvk_g57_api34")]
    PanvkG57Api34,
    AbiUnsupported,
    AndroidVulkanUnconfirmed,
    NoMatchingReference,
    ReferenceAssetsMissing,
}

#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct QaRoute {
    schema: u8,
    mode: QaMode,
    reason: QaReason,
    abi: Option<String>,
    android_api: u16,
    hardware_vulkan: bool,
    vendor_id: Option<u32>,
    device_id: Option<u32>,
    vulkan_api: Option<String>,
}

impl QaRoute {
    fn matches_turnip_reference(&self) -> bool {
        self.matches_vulkan_gpu(0x5143, 0x07030002, "1.1.128")
    }

    fn matches_panvk_candidate(&self) -> bool {
        self.matches_vulkan_gpu(0x13b5, 0x90930010, "1.1.177")
    }

    fn matches_vulkan_gpu(&self, vendor: u32, device: u32, vulkan_api: &str) -> bool {
        self.abi.as_deref() == Some("arm64-v8a")
            && self.android_api == 34
            && self.hardware_vulkan
            && self.vendor_id == Some(vendor)
            && self.device_id == Some(device)
            && self.vulkan_api.as_deref() == Some(vulkan_api)
    }

    fn consistent_with(&self, report: &Report) -> bool {
        if self.schema != 1
            || self.android_api == 0
            || self
                .abi
                .as_deref()
                .is_some_and(|abi| technical_text(abi).is_none())
            || self
                .vulkan_api
                .as_deref()
                .is_some_and(|api| version(api).is_none())
            || report
                .android_api
                .is_some_and(|api| api != self.android_api)
            || report.android_gpu.as_ref().is_some_and(|gpu| {
                !self.hardware_vulkan
                    || self.vendor_id != Some(gpu.vendor_id)
                    || self.device_id != Some(gpu.device_id)
                    || self.vulkan_api.as_deref() != Some(gpu.vulkan_api.as_str())
            })
        {
            return false;
        }
        let native = self.abi.as_deref() == Some("arm64-v8a");
        match (self.mode, self.reason) {
            (QaMode::KnownModel, QaReason::ApprovedModel) => native && self.android_api == 34,
            (QaMode::MatchingReference, QaReason::Turnip730Api34) => {
                self.matches_turnip_reference()
                    && report
                        .guest_gpu
                        .as_ref()
                        .is_none_or(|gpu| gpu.driver == "DD-Turnip Linux v0.8.0")
                    && report
                        .dxvk
                        .as_deref()
                        .is_none_or(|version| version == "3.0.2")
            }
            (QaMode::CandidateProbe, QaReason::PanvkG57Api34) => {
                self.matches_panvk_candidate()
                    && report
                        .android_gpu
                        .as_ref()
                        .is_none_or(|gpu| gpu.name.eq_ignore_ascii_case("Mali-G57 MC2"))
                    && report.guest_gpu.as_ref().is_none_or(|gpu| {
                        gpu.driver == "PanVK-kbase del APK"
                            && gpu.renderer.eq_ignore_ascii_case("Mali-G57 MC2")
                    })
                    && report
                        .dxvk
                        .as_deref()
                        .is_none_or(|version| version == "3.0.2")
            }
            (QaMode::Discovery, reason)
                if !report.smoke_pass_marker
                    && !report.framebuffer_pass_marker
                    && report.stages.ordered()[1..]
                        .iter()
                        .all(|(_, state)| *state == State::Unobserved) =>
            {
                match reason {
                    QaReason::AbiUnsupported => !native,
                    QaReason::AndroidVulkanUnconfirmed => native && !self.hardware_vulkan,
                    QaReason::NoMatchingReference => {
                        native && self.hardware_vulkan && !self.matches_turnip_reference()
                    }
                    QaReason::ReferenceAssetsMissing => {
                        self.matches_turnip_reference() || self.matches_panvk_candidate()
                    }
                    _ => false,
                }
            }
            _ => false,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct Report {
    id: String,
    source: Origin,
    qa_build: Option<String>,
    model: Option<String>,
    android_api: Option<u16>,
    hardware_profile: Option<String>,
    tagged_session: bool,
    #[serde(default)]
    qa_route: Option<QaRoute>,
    #[serde(default)]
    qa_route_invalid: bool,
    android_gpu: Option<AndroidGpu>,
    guest_gpu: Option<GuestGpu>,
    dxvk: Option<String>,
    d3d_adapter_matches_guest: bool,
    stages: Stages,
    captures: Vec<Capture>,
    native_vulkan_control_changed: bool,
    smoke_pass_marker: bool,
    framebuffer_pass_marker: bool,
    reference_eligible: bool,
}

pub fn execute(command: Command, directory: &Path) -> Result<Value> {
    match command {
        Command::Agent(options) => crate::gpu_agent::execute(options, directory),
        Command::Assess {
            log,
            source,
            build,
            record,
        } => {
            let build = validate_build(build)?;
            let report = parse(&read_log(&log)?, source, build)?;
            let memory = Memory::open(directory)?;
            let references = known_references(&memory, &report)?;
            let action = next_action(&report, &references);
            let recorded = if record {
                memory.record_androidpc(
                    &report.id,
                    report.hardware_profile.as_deref(),
                    report.qa_build.as_deref(),
                    report.reference_eligible,
                    now_ms(),
                    &report,
                )?
            } else {
                false
            };
            Ok(json!({
                "schema": 1, "report": report, "record_requested": record, "new_record": recorded,
                "next": action, "prior_device_references": references,
            }))
        }
        Command::History { limit } => {
            let memory = Memory::open(directory)?;
            Ok(serde_json::to_value(memory.androidpc_history(limit)?)?)
        }
    }
}

fn validate_build(value: Option<String>) -> Result<Option<String>> {
    if let Some(value) = value {
        ensure!(
            (7..=64).contains(&value.len()) && value.bytes().all(|ch| ch.is_ascii_hexdigit()),
            "el identificador de build debe tener entre 7 y 64 caracteres hexadecimales"
        );
        Ok(Some(value.to_ascii_lowercase()))
    } else {
        Ok(None)
    }
}

fn read_log(path: &Path) -> Result<String> {
    let reader: Box<dyn Read> = if path == Path::new("-") {
        Box::new(io::stdin().lock())
    } else {
        Box::new(File::open(path).context("no se pudo abrir el log AndroidPC")?)
    };
    let mut bytes = Vec::new();
    reader.take(MAX_LOG + 1).read_to_end(&mut bytes)?;
    ensure!(
        bytes.len() as u64 <= MAX_LOG,
        "el log supera 8 MiB; exporta solo AndroidPC-TestLab"
    );
    // Logcat is UTF-8. Lossy decoding leaves typed markers intact if an unrelated line is damaged.
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

#[derive(Clone, Copy)]
struct Message<'a> {
    pid: Option<u32>,
    raw: &'a str,
    body: &'a str,
}

fn tagged(line: &str) -> Option<Message<'_>> {
    let (prefix, body) = line.split_once(TAG)?;
    let mut fields = prefix.split_whitespace().rev();
    // threadtime closes its prefix with PID TID PRIORITY before the tag.
    if !matches!(fields.next()?, "V" | "D" | "I" | "W" | "E" | "F") {
        return None;
    }
    fields.next()?.parse::<u32>().ok()?;
    let pid = fields.next()?.parse().ok()?;
    Some(Message {
        pid: Some(pid),
        raw: line,
        body: body.trim(),
    })
}

fn start(message: &str) -> Option<(String, u16)> {
    let (model, api) = message
        .strip_prefix("Dispositivo ")?
        .rsplit_once(", API ")?;
    let api = api.parse::<u16>().ok().filter(|api| *api > 0)?;
    Some((technical_text(model)?, api))
}

fn messages(text: &str, source: Origin) -> Result<(Vec<Message<'_>>, bool)> {
    let mut entries: Vec<_> = text.lines().filter_map(tagged).collect();
    if entries.is_empty() && !source.declared_physical() {
        entries = text
            .lines()
            .map(|line| Message {
                pid: None,
                raw: line,
                body: line.trim(),
            })
            .collect();
    }
    ensure!(
        !entries.is_empty(),
        "faltan líneas del tag AndroidPC-TestLab en formato threadtime; usa --source excerpt para extractos planos"
    );
    if let Some(index) = entries
        .iter()
        .rposition(|entry| start(entry.body).is_some())
    {
        let pid = entries[index].pid;
        return Ok((
            entries[index..]
                .iter()
                .copied()
                .filter(|entry| entry.pid == pid)
                .collect(),
            pid.is_some(),
        ));
    }
    let pid = entries[0].pid;
    ensure!(
        entries.iter().all(|entry| entry.pid == pid),
        "el log no tiene encabezado de ejecución y mezcla varios PID"
    );
    Ok((entries, false))
}

fn parse(text: &str, source: Origin, build: Option<String>) -> Result<Report> {
    let (messages, tagged_session) = messages(text, source)?;
    let (model, api) = start(messages[0].body).unzip();
    let header = format!("{source:?}|{}", build.as_deref().unwrap_or_default());
    let mut digest_input = header;
    for message in &messages {
        digest_input.push('\n');
        digest_input.push_str(message.raw);
    }
    let mut report = Report {
        id: hash(&digest_input),
        source,
        qa_build: build,
        model,
        android_api: api,
        hardware_profile: None,
        tagged_session,
        qa_route: None,
        qa_route_invalid: false,
        android_gpu: None,
        guest_gpu: None,
        dxvk: None,
        d3d_adapter_matches_guest: false,
        stages: Stages::default(),
        captures: Vec::new(),
        native_vulkan_control_changed: false,
        smoke_pass_marker: false,
        framebuffer_pass_marker: false,
        reference_eligible: false,
    };
    let mut adapter = None;
    let mut green = false;
    let mut magenta = false;
    let mut saw_marker = false;
    for entry in messages {
        let decoded = decode_export_message(entry.body);
        let message = decoded.as_ref();
        if let Some(raw) = message.strip_prefix("ARE_ANDROIDPC_ROUTE ") {
            saw_marker = true;
            match serde_json::from_str::<QaRoute>(raw) {
                Ok(route)
                    if report
                        .qa_route
                        .as_ref()
                        .is_none_or(|previous| *previous == route) =>
                {
                    report.qa_route = Some(route);
                }
                _ => report.qa_route_invalid = true,
            }
            continue;
        }
        if let Some(raw) = host_line(message) {
            saw_marker = true;
            if let Some(gpu) = host_gpu(raw) {
                report.stages.android_vulkan.observe(true);
                if report
                    .android_gpu
                    .as_ref()
                    .is_some_and(|current| *current != gpu)
                {
                    report.stages.android_vulkan = State::Conflicting;
                }
                report.android_gpu = Some(gpu);
            } else {
                report.stages.android_vulkan.observe(false);
            }
            continue;
        }
        if message == "3/4 Runtime preparado con el instalador de AndroidPC" {
            report.stages.runtime_setup.observe(true);
            saw_marker = true;
        } else if message.starts_with("[RUNTIME-SETUP] Runtime incompleto.") {
            report.stages.runtime_setup.observe(false);
            saw_marker = true;
        }

        let diagnostic = message
            .strip_prefix("[GPU-DIAG] ")
            .or_else(|| message.strip_prefix("[PANVK] "));
        if let Some(body) = diagnostic {
            saw_marker = true;
            if let Some(gpu) = proot_gpu(body) {
                report.stages.proot_vulkan.observe(true);
                if report
                    .guest_gpu
                    .as_ref()
                    .is_some_and(|current| *current != gpu)
                {
                    report.stages.proot_vulkan = State::Conflicting;
                }
                report.guest_gpu = Some(gpu);
            } else if body.ends_with(" verificada en PRoot.") || proot_probe_failed(body) {
                report.stages.proot_vulkan.observe(false);
            }
            if let Some(result) = dxvk_version(body) {
                if report
                    .dxvk
                    .as_ref()
                    .is_some_and(|current| *current != result)
                {
                    report.stages.d3d11_readback = State::Conflicting;
                }
                report.dxvk = Some(result);
            }
            match body {
                "PANVK_D3D11_WINEBOOT_OK" => report.stages.wine_prefix.observe(true),
                "D3D11_READBACK rgb=#00ff00" => green = true,
                "D3D11_READBACK rgb=#ff00ff" => magenta = true,
                "D3D11_PRESENT_OK frames=16" => report.stages.d3d11_present_calls.observe(true),
                "PANVK_D3D11_PIXELS_OK" => report.framebuffer_pass_marker = true,
                _ => {
                    if body.starts_with("Falló la inicialización del prefijo Wine: ") {
                        report.stages.wine_prefix.observe(false);
                    }
                    if body.starts_with("RECHAZADO: Direct3D 11/DXVK (exit=25).")
                        && body.contains("PANVK_D3D11_PIXEL_MISMATCH")
                    {
                        report.stages.xvfb_presentation.observe(false);
                    }
                    if body.starts_with("RECHAZADO: Direct3D 11/DXVK (exit=26).") {
                        report.stages.d3d11_present_calls.observe(false);
                    }
                    if let Some(raw) = body.strip_prefix("D3D11_ADAPTER name=") {
                        if let Some(observed) = d3d_adapter(raw) {
                            if adapter.as_ref().is_some_and(|current| *current != observed) {
                                report.stages.d3d11_readback = State::Conflicting;
                            }
                            adapter = Some(observed);
                        } else {
                            report.stages.d3d11_readback.observe(false);
                        }
                    }
                }
            }
            if report.captures.len() < 8
                && let Some(capture) = read_capture(body)
            {
                report.captures.push(capture);
            }
            if body.starts_with("vkcube (mismo ICD, modo inmediato, Xvfb separado): exit=0.")
                && body.contains("PANVK_X11_FRAME_CHANGED")
            {
                report.native_vulkan_control_changed = true;
            }
        }
        if message == "4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores" {
            saw_marker = true;
            report.smoke_pass_marker = true;
            report.stages.xvfb_presentation.observe(true);
        }
    }
    ensure!(
        saw_marker,
        "no se encontraron resultados gráficos de AndroidPC en la ejecución seleccionada"
    );

    if green && magenta {
        report.stages.d3d11_readback.observe(true);
    }
    if report.framebuffer_pass_marker {
        report.stages.xvfb_presentation.observe(true);
    }

    report.d3d_adapter_matches_guest =
        report
            .guest_gpu
            .as_ref()
            .zip(adapter.as_ref())
            .is_some_and(|(guest, adapter)| {
                guest.renderer.eq_ignore_ascii_case(&adapter.name)
                    && report
                        .android_gpu
                        .as_ref()
                        .is_none_or(|gpu| gpu.vendor_id == adapter.vendor)
            });
    if report.d3d_adapter_matches_guest && report.stages.d3d11_present_calls == State::Passed {
        // The AndroidPC smoke script runs wineboot before launching the D3D11 executable.
        report.stages.wine_prefix.observe(true);
    }
    if report
        .qa_route
        .as_ref()
        .is_some_and(|route| !route.consistent_with(&report))
    {
        report.qa_route_invalid = true;
    }
    if !report.qa_route_invalid {
        if let Some(route) = &report.qa_route {
            report.android_api.get_or_insert(route.android_api);
        }
        if report.stages.android_vulkan == State::Passed
            && let Some((gpu, sdk)) = report.android_gpu.as_ref().zip(report.android_api)
        {
            report.hardware_profile = Some(format!(
                "{:08x}:{:08x}:{}:{}",
                gpu.vendor_id, gpu.device_id, sdk, gpu.vulkan_api
            ));
        }
    }
    report.reference_eligible = report.source.declared_physical()
        && report.tagged_session
        && !report.qa_route_invalid
        && report
            .qa_route
            .as_ref()
            .is_none_or(|route| route.mode != QaMode::Discovery)
        && report.hardware_profile.is_some()
        && report.qa_build.is_some()
        && report.dxvk.is_some()
        && report.d3d_adapter_matches_guest
        && report.smoke_pass_marker
        && report.framebuffer_pass_marker
        && report.stages.complete();
    Ok(report)
}

fn decode_export_message(message: &str) -> Cow<'_, str> {
    // Some console exports interpret UTF-8 as Latin-1 and then save it as UTF-8.
    // Reverse that transformation only when all bytes form a valid UTF-8 message.
    if message.contains('Ã') {
        let bytes = message
            .chars()
            .map(u8::try_from)
            .collect::<Result<Vec<_>, _>>();
        if let Ok(bytes) = bytes
            && let Ok(decoded) = String::from_utf8(bytes)
        {
            return Cow::Owned(decoded);
        }
    }
    Cow::Borrowed(message)
}

fn host_line(line: &str) -> Option<&str> {
    let rest = line.strip_prefix("2/4 ")?;
    let rest = rest.strip_prefix("Anuncios bloqueados. ").unwrap_or(rest);
    rest.strip_prefix("Vulkan Android: ")
}

fn host_gpu(raw: &str) -> Option<AndroidGpu> {
    let values = raw.strip_prefix("HARDWARE|")?.split('|');
    let mut kind = None;
    let mut name = None;
    let mut vendor = None;
    let mut device = None;
    let mut api = None;
    for (key, value) in values.filter_map(|item| item.split_once('=')) {
        match key {
            "type" => kind = Some(value),
            "name" => name = technical_text(value),
            "vendor" => vendor = integer(value),
            "device" => device = integer(value),
            "api" => api = version(value),
            _ => {}
        }
    }
    let name = name?;
    if !matches!(kind, Some("1" | "2")) || software(&name) {
        return None;
    }
    Some(AndroidGpu {
        name,
        vendor_id: vendor.filter(|id| *id > 0)?,
        device_id: device.filter(|id| *id > 0)?,
        vulkan_api: api?,
    })
}

fn proot_gpu(raw: &str) -> Option<GuestGpu> {
    let (driver, renderer) = raw
        .strip_suffix(" verificada en PRoot.")?
        .split_once(": ")?;
    let driver = technical_text(driver)?;
    let renderer = technical_text(renderer)?;
    if software(&driver) || software(&renderer) {
        return None;
    }
    Some(GuestGpu { driver, renderer })
}

fn proot_probe_failed(body: &str) -> bool {
    body.starts_with("PanVK G57 en PRoot rechazado: ")
        || body
            .strip_prefix("vulkaninfo (ICD predeterminado): exit=")
            .and_then(|rest| rest.split_whitespace().next())
            .and_then(|code| code.parse::<i32>().ok())
            .is_some_and(|code| code != 0)
}

fn d3d_adapter(raw: &str) -> Option<D3dAdapter> {
    let (name, data) = raw.split_once(" vendor=")?;
    let (vendor, flags) = data.split_once(" flags=")?;
    let (flags, _) = flags.split_once(" feature=")?;
    let name = technical_text(name)?;
    let vendor = integer(vendor)?;
    if vendor == 0 || integer(flags)? & 2 != 0 || software(&name) {
        return None;
    }
    Some(D3dAdapter { name, vendor })
}

fn dxvk_version(raw: &str) -> Option<String> {
    if let Some(value) = raw
        .strip_prefix("DXVK x64 activo (")
        .and_then(|value| value.strip_suffix(")."))
    {
        return version(value);
    }
    let value = raw
        .strip_prefix("info:")
        .unwrap_or(raw)
        .trim_start()
        .strip_prefix("DXVK: ")?
        .trim();
    version(value.strip_prefix('v').unwrap_or(value))
}

fn read_capture(raw: &str) -> Option<Capture> {
    let (color, rest) = raw
        .strip_prefix("Captura X11: esperado=")?
        .split_once(" ventana=")?;
    let (window, root) = rest.split_once(" raíz=")?;
    if !matches!(color, GREEN | MAGENTA) {
        return None;
    }
    let exact = format!("25/25 (centro={color})");
    Some(Capture {
        color: color.into(),
        window_exact: window == exact,
        root_exact: root == exact,
    })
}

fn technical_text(value: &str) -> Option<String> {
    let value = value.trim();
    (!value.is_empty()
        && value.len() <= 100
        && value.chars().all(|ch| {
            ch.is_alphanumeric()
                || matches!(
                    ch,
                    ' ' | '-' | '_' | '.' | '+' | '(' | ')' | '/' | '[' | ']'
                )
        }))
    .then(|| value.to_owned())
}

fn software(value: &str) -> bool {
    let lower = value.to_ascii_lowercase();
    [
        "llvmpipe",
        "lavapipe",
        "swiftshader",
        "softpipe",
        "swrast",
        "software",
        "mesa cpu",
    ]
    .iter()
    .any(|name| lower.contains(name))
        || lower
            .split(|ch: char| !ch.is_ascii_alphanumeric())
            .any(|part| matches!(part, "warp" | "lvp"))
}

fn integer(value: &str) -> Option<u32> {
    if let Some(hex) = value
        .strip_prefix("0x")
        .or_else(|| value.strip_prefix("0X"))
    {
        u32::from_str_radix(hex, 16).ok()
    } else {
        value.parse().ok()
    }
}

fn version(value: &str) -> Option<String> {
    if value.len() > 32 {
        return None;
    }
    let parts: Vec<_> = value.split('.').collect();
    (parts.len() == 3 && parts.iter().all(|part| part.parse::<u16>().is_ok()))
        .then(|| value.to_owned())
}

fn known_references(memory: &Memory, report: &Report) -> Result<Vec<Value>> {
    let (Some(profile), Some(build)) = (&report.hardware_profile, &report.qa_build) else {
        return Ok(Vec::new());
    };
    if !report.source.declared_physical() {
        return Ok(Vec::new());
    }
    let mut references = Vec::new();
    for payload in memory.androidpc_reference_payloads(profile, build, &report.id)? {
        let prior: Report = serde_json::from_str(&payload)?;
        if !prior.reference_eligible
            || report
                .guest_gpu
                .as_ref()
                .is_some_and(|guest| prior.guest_gpu.as_ref() != Some(guest))
            || report
                .dxvk
                .as_ref()
                .is_some_and(|version| prior.dxvk.as_ref() != Some(version))
        {
            continue;
        }
        references.push(json!({
            "id": prior.id, "source": prior.source, "model": prior.model,
            "driver": prior.guest_gpu.map(|gpu| gpu.driver), "dxvk": prior.dxvk,
            "scope": "referencia para priorizar pruebas; valida la presentación en el teléfono evaluado",
        }));
        if references.len() == 5 {
            break;
        }
    }
    Ok(references)
}

fn discovery_probe(
    report: &Report,
    route: &QaRoute,
    reference_driver: Option<&str>,
) -> Option<Value> {
    let (profile, gpu) = report
        .hardware_profile
        .as_ref()
        .zip(report.android_gpu.as_ref())?;
    let (driver, evidence) = match reference_driver {
        Some(driver) => (driver, json!({"kind": "verified_local_reference"})),
        // The pinned release tested this GPU family on a Galaxy A31. Use the numeric
        // chip ID to scope the proposed probe, and require fresh evidence on this device.
        None if (gpu.vendor_id, gpu.device_id) == (0x13b5, 0x72120000) => (
            "PanVK-kbase del APK",
            json!({
                "kind": "driver_release_device_test",
                "source_url": "https://github.com/zenithblue-oss/panvk-kbase-android/releases/tag/panvk-kbase-v26.3.1",
            }),
        ),
        None => return None,
    };
    Some(json!({
        "stage": "proot_vulkan", "action": "probe_guest_driver_in_isolated_qa",
        "try_reference_driver_first": reference_driver,
        "qa_probe": {
            "profile": profile, "abi": route.abi, "gpu": gpu.name,
            "driver": driver, "evidence": evidence,
            "required_checks": ["proot_hardware_vulkan_same_gpu", "d3d11_dxvk_xvfb_both_colors"],
        },
    }))
}

fn next_action(report: &Report, references: &[Value]) -> Value {
    if report.qa_route_invalid {
        return json!({"stage": "provenance", "action": "review_qa_route_evidence", "try_reference_driver_first": null});
    }
    let reference_driver = references
        .first()
        .and_then(|row| row["driver"].as_str())
        .filter(|driver| {
            references
                .iter()
                .all(|row| row["driver"].as_str() == Some(*driver))
        });
    if let Some(route) = report
        .qa_route
        .as_ref()
        .filter(|route| route.mode == QaMode::Discovery)
    {
        if route.reason == QaReason::NoMatchingReference {
            match report.stages.android_vulkan {
                State::Conflicting => {
                    return json!({"stage": "android_vulkan", "action": "separate_conflicting_observations", "try_reference_driver_first": null});
                }
                State::Unobserved => {
                    return json!({"stage": "android_vulkan", "action": "collect_android_vulkan_identity", "try_reference_driver_first": null});
                }
                State::Failed => {
                    return json!({"stage": "android_vulkan", "action": "verify_android_hardware_vulkan", "try_reference_driver_first": null});
                }
                State::Passed => {}
            }
            if let Some(probe) = discovery_probe(report, route, reference_driver) {
                return probe;
            }
        }
        let (stage, action) = match route.reason {
            QaReason::AbiUnsupported => ("android_vulkan", "select_native_arm64_device"),
            QaReason::AndroidVulkanUnconfirmed => {
                ("android_vulkan", "verify_android_hardware_vulkan")
            }
            QaReason::ReferenceAssetsMissing => ("runtime_setup", "use_reference_qa_assets"),
            _ => ("proot_vulkan", "identify_compatible_guest_driver"),
        };
        return json!({"stage": stage, "action": action, "try_reference_driver_first": null});
    }
    let order = report.stages.ordered();
    let unresolved = order
        .iter()
        .find(|(_, state)| *state == State::Conflicting)
        .or_else(|| order.iter().find(|(_, state)| *state == State::Failed))
        .or_else(|| order.iter().find(|(_, state)| *state == State::Unobserved));
    let (stage, action) = match unresolved {
        Some((stage, State::Conflicting)) => (*stage, "separate_conflicting_observations"),
        Some((stage, State::Unobserved))
            if report.smoke_pass_marker
                || (!report.tagged_session && !report.captures.is_empty()) =>
        {
            (*stage, "collect_full_run_log")
        }
        Some((stage, State::Unobserved | State::Failed)) => (
            *stage,
            match *stage {
                "android_vulkan" => "verify_android_hardware_vulkan",
                "runtime_setup" => "verify_runtime_setup",
                "proot_vulkan" => "verify_guest_hardware_vulkan",
                "wine_prefix" => "verify_isolated_wineboot",
                "d3d11_readback" | "d3d11_present_calls" => "run_d3d11_smoke",
                _ => "inspect_xvfb_presentation",
            },
        ),
        _ if report.reference_eligible => ("xvfb_presentation", "retain_verified_qa_result"),
        _ if !report.d3d_adapter_matches_guest => {
            ("d3d11_readback", "verify_dxvk_adapter_identity")
        }
        _ if report.dxvk.is_none() => ("d3d11_readback", "identify_dxvk_version"),
        _ if !report.smoke_pass_marker => {
            ("xvfb_presentation", "collect_instrumentation_completion")
        }
        _ if !report.framebuffer_pass_marker => ("xvfb_presentation", "collect_framebuffer_result"),
        _ if !report.source.declared_physical() || !report.tagged_session => {
            ("provenance", "collect_tagged_physical_run")
        }
        _ => ("provenance", "identify_qa_build"),
    };
    let priority_driver = if matches!(
        action,
        "verify_runtime_setup" | "verify_guest_hardware_vulkan"
    ) {
        reference_driver
    } else {
        None
    };
    json!({"stage": stage, "action": action, "try_reference_driver_first": priority_driver})
}

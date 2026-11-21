use anyhow::{Context, Result, ensure};
use are_genesis::{
    MAX_INPUT_BYTES, androidpc,
    core::{CORE_VERSION, Core, MODULE_RUNTIME},
    demo,
    environment::{EnvironmentAdapter, LocalEnvironment, SimulatedEnvironment},
    provider::Provider,
};
use clap::{Args, Parser, Subcommand, ValueEnum};
use serde_json::{Value, json};
use std::{
    fs::{self, File},
    io::{self, Read, Write},
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

#[derive(Parser)]
#[command(
    name = "are",
    version,
    about = "ARE Genesis · adaptación experimental de módulos WebAssembly"
)]
struct Cli {
    #[arg(long, global = true)]
    state: Option<PathBuf>,
    #[arg(long, global = true, value_enum, default_value_t = Adapter::Local)]
    adapter: Adapter,
    #[arg(long, global = true, value_enum, default_value_t = ComponentKind::Sum)]
    component: ComponentKind,
    #[command(subcommand)]
    command: Action,
}

#[derive(Clone, Copy, ValueEnum)]
enum Adapter {
    Local,
    Simulated,
}

#[derive(Clone, Copy, ValueEnum)]
enum ComponentKind {
    Sum,
    CountBright,
}

#[derive(Subcommand)]
enum Action {
    /// Servidor y operaciones locales de ARE Cloud.
    Cloud {
        #[command(subcommand)]
        command: are_genesis::cloud::Command,
    },
    /// Analiza resultados de instrumentación de AndroidPC.
    Androidpc {
        #[command(subcommand)]
        command: androidpc::Command,
    },
    /// Consulta local de capacidades.
    Discover,
    /// Verifica y muestra el checkpoint activo.
    Status,
    /// Ejecuta una sesión de adaptación y muestra el componente antes y después.
    Adapt {
        #[arg(long)]
        goal: Option<String>,
        #[command(flatten)]
        options: ModelOptions,
    },
    /// Mantiene un host de demostración atendiendo solicitudes durante la adaptación.
    HostDemo {
        #[arg(long)]
        goal: Option<String>,
        /// Retoma el último rechazo si el modelo solicitó seguir corrigiéndolo.
        #[arg(long, conflicts_with = "goal")]
        retry_from: Option<i64>,
        #[command(flatten)]
        options: ModelOptions,
    },
    /// Repite el objetivo interrumpido más reciente sobre el estado recuperado.
    Resume {
        #[command(flatten)]
        options: ModelOptions,
    },
    /// Compara la versión activa con la línea base incorporada.
    Benchmark,
    /// Suma los píxeles de un archivo binario de hasta 65 536 bytes.
    Run { file: PathBuf },
    /// Obtiene el diagnóstico local estructurado.
    Diagnostics,
    /// Muestra las decisiones persistidas.
    History {
        #[arg(long, default_value_t = 10, value_parser = clap::value_parser!(u16).range(1..=100))]
        limit: u16,
    },
    /// Revierte al checkpoint anterior, o a la línea base.
    Rollback,
    /// Exporta el diagnóstico en JSON y Markdown.
    ExportReport {
        #[arg(long)]
        out: PathBuf,
    },
}

#[derive(Clone, Copy, ValueEnum)]
enum Mode {
    Mock,
    Chat,
}

#[derive(Args)]
struct ModelOptions {
    #[arg(long, value_enum, default_value_t = Mode::Mock)]
    provider: Mode,
    #[arg(long)]
    endpoint: Option<String>,
    #[arg(long)]
    model: Option<String>,
    #[arg(long)]
    allow_remote: bool,
    #[arg(long, default_value_t = 1, value_parser = clap::value_parser!(u8).range(1..=2))]
    attempts: u8,
}

impl ModelOptions {
    fn connect(&self) -> Result<Provider> {
        match self.provider {
            Mode::Mock => Ok(Provider::Mock),
            Mode::Chat => {
                let endpoint = self
                    .endpoint
                    .clone()
                    .or_else(|| std::env::var("ARE_CHAT_URL").ok())
                    .context("indica --endpoint o ARE_CHAT_URL")?;
                let model = self
                    .model
                    .clone()
                    .or_else(|| std::env::var("ARE_MODEL").ok())
                    .context("indica --model o ARE_MODEL")?;
                Provider::chat(&endpoint, model, self.allow_remote)
            }
        }
    }
}

fn main() {
    let outcome = execute(Cli::parse()).and_then(|data| -> Result<()> {
        serde_json::to_writer_pretty(io::stdout().lock(), &data)?;
        io::stdout().write_all(b"\n")?;
        Ok(())
    });
    if let Err(error) = outcome {
        eprintln!("ARE: {error:#}");
        std::process::exit(1);
    }
}

fn execute(cli: Cli) -> Result<Value> {
    if let Action::Cloud { command } = cli.command {
        let state = cli.state.map_or_else(default_state, Ok)?;
        return are_genesis::cloud::execute(command, &state);
    }
    if let Action::Androidpc { command } = cli.command {
        let state = cli.state.map_or_else(default_state, Ok)?;
        return androidpc::execute(command, &state);
    }
    let environment = match cli.adapter {
        Adapter::Local => LocalEnvironment.discover(),
        Adapter::Simulated => SimulatedEnvironment.discover(),
    }?;
    if matches!(cli.command, Action::Discover) {
        return Ok(
            json!({"environment":environment,"profile":environment.profile(),
            "core_version":CORE_VERSION,"module_runtime":MODULE_RUNTIME}),
        );
    }
    let cancelled = Arc::new(AtomicBool::new(false));
    let signal = cancelled.clone();
    ctrlc::set_handler(move || signal.store(true, Ordering::Relaxed))?;
    let state = cli.state.map_or_else(default_state, Ok)?;
    let component = match cli.component {
        ComponentKind::Sum => demo::sum(),
        ComponentKind::CountBright => demo::count_bright(),
    };
    let default_goal = component.default_goal;
    let mut core = Core::open(&state, environment, cancelled, component)?;
    match cli.command {
        Action::Discover | Action::Androidpc { .. } | Action::Cloud { .. } => unreachable!(),
        Action::Status => core.status(),
        Action::Adapt { goal, options } => core.adapt(
            goal.as_deref().unwrap_or(default_goal),
            &mut options.connect()?,
            options.attempts,
            None,
        ),
        Action::HostDemo {
            goal,
            retry_from,
            options,
        } => demo::serve_during_adaptation(
            &mut core,
            goal.as_deref().unwrap_or(default_goal),
            &mut options.connect()?,
            options.attempts,
            retry_from,
        ),
        Action::Resume { options } => {
            if let Some((id, goal)) = core.interrupted_objective()? {
                core.adapt(&goal, &mut options.connect()?, options.attempts, Some(id))
            } else {
                Ok(json!({"resumed":false,"status":core.status()?}))
            }
        }
        Action::Benchmark => core.benchmark_active(),
        Action::Run { file } => {
            let mut bytes = Vec::new();
            File::open(file)?
                .take((MAX_INPUT_BYTES + 1) as u64)
                .read_to_end(&mut bytes)?;
            ensure!(
                bytes.len() <= MAX_INPUT_BYTES,
                "entrada mayor que 65 536 bytes"
            );
            let response = core.live().run(&bytes)?;
            let mut result = json!({"pixels":bytes.len(),"result":response,
                "status":core.status()?});
            if matches!(cli.component, ComponentKind::Sum) {
                result["sum"] = response.value.into();
            }
            Ok(result)
        }
        Action::Diagnostics => core.diagnostics(),
        Action::History { limit } => Ok(serde_json::to_value(core.history(limit.into())?)?),
        Action::Rollback => {
            core.live().rollback()?;
            core.status()
        }
        Action::ExportReport { out } => {
            let report = core.diagnostics()?;
            fs::create_dir_all(&out)?;
            fs::write(
                out.join("diagnostics.json"),
                serde_json::to_vec_pretty(&report)?,
            )?;
            fs::write(out.join("diagnostics.md"), markdown(&report))?;
            Ok(json!({"json":out.join("diagnostics.json"),"markdown":out.join("diagnostics.md")}))
        }
    }
}

fn default_state() -> Result<PathBuf> {
    #[cfg(windows)]
    let location =
        std::env::var_os("LOCALAPPDATA").map(|path| PathBuf::from(path).join("ARE/Genesis"));
    #[cfg(not(windows))]
    let location = std::env::var_os("XDG_STATE_HOME")
        .map(|path| PathBuf::from(path).join("are-genesis"))
        .or_else(|| {
            std::env::var_os("HOME")
                .map(|path| PathBuf::from(path).join(".local/state/are-genesis"))
        });
    location.context("no se encontró un directorio local de estado; indica --state")
}

fn markdown(report: &Value) -> String {
    let mut output = format!(
        "# Diagnóstico ARE Genesis\n\n- Núcleo {}\n- Motor {}\n- Perfil {}\n- Entorno {} / {} ({})\n- Componente activo {}\n\n",
        CORE_VERSION,
        MODULE_RUNTIME,
        cell(&report["status"]["profile"]),
        cell(&report["environment"]["os"]),
        cell(&report["environment"]["architecture"]),
        cell(&report["environment"]["adapter"]),
        cell(&report["status"]["effective_module"]),
    );
    output.push_str("Las medianas comparan módulo y base dentro de la misma ejecución. Las simulaciones están identificadas por su adaptador o proveedor.\n\n");
    output.push_str("| Experimento | Proveedor | Resultado | Base (ns) | Candidato (ns) | Motivo |\n| --- | --- | --- | ---: | ---: | --- |\n");
    if let Some(rows) = report["experiments"].as_array() {
        for row in rows {
            output.push_str(&format!(
                "| {} | {} | {} | {} | {} | {} |\n",
                cell(&row["id"]),
                cell(&row["provider"]),
                cell(&row["status"]),
                cell(&row["benchmark"]["baseline_median_ns"]),
                cell(&row["benchmark"]["candidate_median_ns"]),
                cell(&row["reason"])
            ));
        }
    }
    output.push_str(&format!("\n## Métricas del núcleo\n\n- RSS del proceso en la consulta: {} bytes\n- CPU acumulada: {} ms\n- Tiempo de arranque y recuperación: {} ms\n",
        cell(&report["process"]["rss_bytes"]), cell(&report["process"]["accumulated_cpu_ms"]), cell(&report["status"]["startup_ms"])));
    output
}

fn cell(value: &Value) -> String {
    match value {
        Value::Null => "—".into(),
        Value::String(text) => text
            .replace('\\', "\\\\")
            .replace('|', "\\|")
            .replace('[', "\\[")
            .replace(']', "\\]")
            .replace(['\r', '\n'], " ")
            .replace('<', "&lt;")
            .replace('>', "&gt;"),
        _ => value.to_string(),
    }
}

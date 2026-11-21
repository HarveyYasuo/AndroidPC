//! Local coordinator. Its HTTP listener exposes the device protocol only.
use crate::{
    cloud_credentials, cloud_learning, cloud_route,
    device_lab::{DeviceLab, Run, RunState},
    gpu_agent::{self, Action, Decision, Driver, Observation, Probe},
    memory::{Memory, hash, now_ms},
    provider::{CloudBudgetExceeded, ModelCall, Provider, Stage},
};
use anyhow::{Context, Result, ensure};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path as RoutePath, Request, State},
    http::{HeaderMap, StatusCode},
    middleware::{self, Next},
    response::Response,
    routing::{get, post},
};
use clap::{Subcommand, ValueEnum};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    net::{Ipv4Addr, SocketAddr},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use subtle::ConstantTimeEq;

const MAX_ACTIVE: i64 = 12;
const MAX_BODY: usize = 16 * 1024;
const SCHEMA: u8 = 1;
const DEFAULT_TOKEN_BUDGET: u64 = 8_000;

fn default_token_budget() -> u64 {
    DEFAULT_TOKEN_BUDGET
}

#[derive(Subcommand)]
pub enum Command {
    Serve {
        #[arg(long, default_value_t = 8717)]
        port: u16,
        /// Explicitly run the deterministic local fixture, without DeepSeek.
        #[arg(long)]
        simulated: bool,
        #[arg(long, default_value = cloud_credentials::DEFAULT_MODEL)]
        model: String,
    },
    Credential {
        #[command(subcommand)]
        command: cloud_credentials::Command,
    },
    SessionCreate {
        #[arg(long, value_enum, default_value_t = DeviceProvider::Simulated)]
        provider: DeviceProvider,
        #[arg(long, default_value_t = 5, value_parser = clap::value_parser!(u8).range(1..=9))]
        rounds: u8,
        #[arg(long, default_value_t = 30, value_parser = clap::value_parser!(u16).range(2..=44))]
        minutes: u16,
        #[arg(long, value_enum)]
        allow_driver: Vec<Driver>,
        #[arg(long)]
        allow_prepare: bool,
        /// Upper budget for the input estimate and model output over this session.
        #[arg(long, default_value_t = DEFAULT_TOKEN_BUDGET, value_parser = clap::value_parser!(u64).range(2_048..=18_000))]
        token_budget: u64,
        #[arg(long, value_enum, default_value_t = cloud_learning::Mode::Verified)]
        memory_mode: cloud_learning::Mode,
        /// Include only historical sessions closed or imported on or before this UTC epoch millisecond.
        #[arg(long)]
        history_before_ms: Option<u64>,
        #[command(flatten)]
        route: cloud_route::Options,
    },
    Status {
        id: String,
    },
    Cancel {
        id: String,
    },
    /// Reissue a token for a session restored from a backup.
    SessionResume {
        id: String,
        #[arg(long, default_value_t = 30, value_parser = clap::value_parser!(u16).range(2..=44))]
        minutes: u16,
        #[arg(long,default_value_t=0,value_parser=clap::value_parser!(u8).range(0..=9))]
        extra_rounds: u8,
        #[arg(long,default_value_t=0,value_parser=clap::value_parser!(u8).range(0..=8))]
        extra_experiments: u8,
        #[arg(long,default_value_t=0,value_parser=clap::value_parser!(u64).range(0..=18_000))]
        extra_tokens: u64,
    },
    AdbRun {
        id: String,
        #[arg(long, default_value_t = 8717)]
        port: u16,
        #[arg(long)]
        adb: PathBuf,
        #[arg(long)]
        device: String,
        /// Read the ephemeral token from a private pipe rather than a terminal prompt.
        #[arg(long)]
        token_stdin: bool,
    },
    BatchPlan {
        id: String,
        #[arg(long, default_value_t = 8717)]
        port: u16,
    },
    BatchRecord {
        id: String,
        #[arg(long, default_value_t = 8717)]
        port: u16,
        #[arg(long)]
        ticket: PathBuf,
        #[arg(long)]
        log: PathBuf,
    },
    Export {
        directory: PathBuf,
    },
    Restore {
        directory: PathBuf,
    },
    /// Compare the same historical decision under three memory policies without provider calls.
    MemoryReplay {
        prior: PathBuf,
        current: PathBuf,
    },
    /// Import an older local GPU report as advisory evidence only.
    HistoryImport {
        report: PathBuf,
    },
    /// Operate a Firebase physical matrix from the trusted local CLI.
    Firebase {
        #[command(subcommand)]
        command: crate::cloud_firebase::Command,
    },
    /// Compare two completed or interrupted research sessions from local SQLite.
    Compare {
        without_memory: String,
        with_memory: String,
    },
}

/// Providers specify transport and trust provenance, never credentials or an arbitrary command.
#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "snake_case")]
pub enum DeviceProvider {
    Simulated,
    Adb,
    FirebaseBatch,
    FirebaseInteractive,
    FirebaseManaged,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct Lease {
    pub sequence: u8,
    pub nonce: String,
    pub expires_ms: u64,
    pub action: Action,
    #[serde(default)]
    pub issued_ms: u64,
}

#[derive(Serialize, Deserialize)]
struct Session {
    provider: DeviceProvider,
    expires_ms: u64,
    rounds: u8,
    requests: u8,
    #[serde(default = "default_token_budget")]
    token_budget: u64,
    allow_driver: Vec<Driver>,
    allow_prepare: bool,
    state: String,
    #[serde(default)]
    simulated_planner: Option<bool>,
    #[serde(default)]
    planning_until_ms: u64,
    pending: Option<Lease>,
    decisions: Vec<Decision>,
    observations: Vec<Observation>,
    model_calls: Vec<ModelCall>,
    #[serde(default)]
    memory_consultations: Vec<MemoryConsultation>,
    #[serde(default)]
    memory_mode: cloud_learning::Mode,
    #[serde(default)]
    observation_times_ms: Vec<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    route: Option<cloud_route::Route>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    receipt_ack: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    firebase: Option<crate::cloud_firebase::Checkpoint>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    history_before_ms: Option<u64>,
    #[serde(default)]
    started_ms: u64,
    #[serde(default)]
    observation_durations_ms: Vec<Option<u64>>,
    #[serde(default)]
    finished_ms: Option<u64>,
}

#[derive(Serialize, Deserialize)]
struct MemoryConsultation {
    round: u8,
    candidate_sessions: usize,
    same_hardware: usize,
    sent_to_model: bool,
    #[serde(default)]
    comparisons: Vec<Value>,
    #[serde(default)]
    offered_reuse: Option<cloud_learning::Reuse>,
    #[serde(default)]
    accepted_reuse: Option<cloud_learning::Reuse>,
    #[serde(default)]
    repeat_reason: Option<cloud_learning::RepeatReason>,
    #[serde(default)]
    policy_rejection: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    fresh_requirements: Option<Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    offered_choices: Option<Vec<Action>>,
}

impl Session {
    fn current_observations(&self) -> &[Observation] {
        let start = self.route.as_ref().map_or(0, |route| route.fresh_from);
        self.observations.get(start..).unwrap_or_default()
    }

    fn finish_route(&mut self) {
        self.state = if let Some(route) = &self.route {
            if route.proof_observation.is_some() {
                self.presentation_state()
            } else if route.stop_reason.as_deref().is_some_and(|reason| {
                matches!(
                    reason,
                    "planning_budget" | "round_limit" | "experiment_limit" | "time_limit"
                )
            }) {
                "paused_budget"
            } else {
                "inconclusive"
            }
        } else {
            "complete"
        }
        .into();
    }

    fn presentation_state(&self) -> &'static str {
        if self.provider == DeviceProvider::Simulated || self.simulated_planner == Some(true) {
            "simulated_complete"
        } else {
            "presentation_reported"
        }
    }
    fn record(&mut self, observation: Observation, observed_ms: u64) {
        self.observation_times_ms.resize(self.observations.len(), 0);
        self.observation_durations_ms
            .resize(self.observations.len() + 1, None);
        if let Some(lease) = &self.pending
            && lease.action == observation.action
            && lease.issued_ms > 0
        {
            self.observation_durations_ms[self.observations.len()] =
                Some(observed_ms.saturating_sub(lease.issued_ms));
        }
        self.observations.push(observation);
        self.observation_times_ms.push(observed_ms);
    }
    fn status(&self, clock: u64) -> &str {
        if self.state == "active" && clock >= self.expires_ms {
            "expired"
        } else {
            &self.state
        }
    }
    fn response(&self, clock: u64) -> Value {
        json!({"schema":SCHEMA,"state":self.status(clock),"pending":self.pending.as_ref().filter(|_| self.status(clock)=="active")})
    }
}

struct Store(Connection);

impl Store {
    fn open(directory: &Path) -> Result<Self> {
        // On a new directory, initialize existing ARE migrations and release its legacy CLI lock.
        if !directory.join("experience.sqlite3").is_file() {
            drop(Memory::open(directory)?);
        }
        let db = Connection::open(directory.join("experience.sqlite3"))?;
        db.busy_timeout(Duration::from_secs(2))?;
        db.execute_batch(
            "PRAGMA synchronous = FULL;
            CREATE TABLE IF NOT EXISTS cloud_sessions_v1 (
                id TEXT PRIMARY KEY NOT NULL, token_hash TEXT NOT NULL, expires_ms INTEGER NOT NULL,
                active INTEGER NOT NULL, payload TEXT NOT NULL, touched_ms INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS cloud_advisory_gpu_v1 (
                id TEXT PRIMARY KEY NOT NULL, observations TEXT NOT NULL, imported_ms INTEGER NOT NULL
            );",
        )?;
        Ok(Self(db))
    }

    fn update<T>(
        &mut self,
        id: &str,
        token: Option<&str>,
        apply: impl FnOnce(&mut Session) -> ApiResult<T>,
    ) -> ApiResult<T> {
        let tx = self
            .0
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(ApiError::internal)?;
        let row = tx
            .query_row(
                "SELECT token_hash, payload FROM cloud_sessions_v1 WHERE id=?1",
                [id],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
            )
            .optional()
            .map_err(ApiError::internal)?;
        let (digest, payload) = row.ok_or(ApiError::UNAUTHORIZED)?;
        if let Some(token) = token
            && !bool::from(hash(token).as_bytes().ct_eq(digest.as_bytes()))
        {
            return Err(ApiError::UNAUTHORIZED);
        }
        let mut session: Session = serde_json::from_str(&payload).map_err(ApiError::internal)?;
        let was_active = session.state == "active";
        let result = apply(&mut session)?;
        if was_active && session.state != "active" {
            session.finished_ms = Some(now_ms());
        }
        tx.execute(
            "UPDATE cloud_sessions_v1 SET active=?1,payload=?2,touched_ms=?3,expires_ms=?4 WHERE id=?5",
            params![
                session.state == "active",
                serde_json::to_string(&session).map_err(ApiError::internal)?,
                now_ms() as i64,
                session.expires_ms as i64,
                id
            ],
        )
        .map_err(ApiError::internal)?;
        tx.commit().map_err(ApiError::internal)?;
        Ok(result)
    }

    fn guidance(
        &self,
        id: &str,
        session: &Session,
        clock: u64,
    ) -> Result<cloud_learning::Guidance> {
        let mut guidance = cloud_learning::Guidance::default();
        if session.memory_mode == cloud_learning::Mode::Off {
            return Ok(guidance);
        }
        let cutoff = session.history_before_ms.unwrap_or(clock) as i64;
        if session.route.is_some() {
            let mut statement=self.0.prepare("SELECT id,observations FROM cloud_advisory_gpu_v1 WHERE imported_ms<=?1 ORDER BY imported_ms DESC LIMIT 1")?;
            let mut rows = statement.query([cutoff])?;
            while let Some(row) = rows.next()? {
                let id = row.get::<_, String>(0)?;
                let prior: Vec<Observation> = serde_json::from_str(&row.get::<_, String>(1)?)?;
                guidance.consider(
                    session.memory_mode,
                    session.current_observations(),
                    cloud_learning::Prior {
                        id: &id,
                        observations: &prior,
                        observed_ms: &[],
                        local_adb: false,
                    },
                    clock,
                );
            }
        }
        let mut statement = self.0.prepare("SELECT id,payload FROM cloud_sessions_v1 WHERE id != ?1 AND active=0 AND touched_ms<=?2 ORDER BY touched_ms DESC LIMIT 24")?;
        let mut rows = statement.query(params![id, cutoff])?;
        while let Some(row) = rows.next()? {
            let id = row.get::<_, String>(0)?;
            let prior: Session = serde_json::from_str(&row.get::<_, String>(1)?)?;
            if (prior.provider == DeviceProvider::Simulated)
                != (session.provider == DeviceProvider::Simulated)
                || prior.simulated_planner != session.simulated_planner
            {
                continue;
            }
            if matches!(
                prior.provider,
                DeviceProvider::FirebaseInteractive | DeviceProvider::FirebaseManaged
            ) && !prior
                .firebase
                .as_ref()
                .is_some_and(|run| run.verified_origin)
            {
                continue;
            }
            guidance.consider(
                session.memory_mode,
                session.current_observations(),
                cloud_learning::Prior {
                    id: &id,
                    observations: &prior.observations,
                    observed_ms: &prior.observation_times_ms,
                    local_adb: session.provider == DeviceProvider::Adb
                        && prior.provider == DeviceProvider::Adb,
                },
                clock,
            );
        }
        guidance.finish();
        Ok(guidance)
    }
}

#[derive(Debug)]
struct ApiError(StatusCode, &'static str);
type ApiResult<T> = std::result::Result<T, ApiError>;

impl ApiError {
    const UNAUTHORIZED: Self = Self(StatusCode::UNAUTHORIZED, "unauthorized");
    const BAD: Self = Self(StatusCode::BAD_REQUEST, "invalid_receipt");
    const EXPIRED: Self = Self(StatusCode::GONE, "expired");
    const CONFLICT: Self = Self(StatusCode::CONFLICT, "stale_or_replayed");
    fn internal(_: impl std::fmt::Display) -> Self {
        Self(StatusCode::INTERNAL_SERVER_ERROR, "coordinator_error")
    }
}

impl axum::response::IntoResponse for ApiError {
    fn into_response(self) -> axum::response::Response {
        (self.0, Json(json!({"schema":SCHEMA,"error": self.1}))).into_response()
    }
}

struct Coordinator {
    store: Mutex<Store>,
    simulated: bool,
    model: String,
    #[cfg(test)]
    fixture_endpoint: Option<String>,
    planning: tokio::sync::Semaphore,
    requests: Arc<tokio::sync::Semaphore>,
}

fn random_hex<const N: usize>() -> Result<String> {
    let mut bytes = [0; N];
    getrandom::fill(&mut bytes)
        .map_err(|_| anyhow::anyhow!("no se pudo obtener aleatoriedad del sistema"))?;
    Ok(bytes.iter().map(|byte| format!("{byte:02x}")).collect())
}

fn bearer(headers: &HeaderMap, id: &str) -> ApiResult<String> {
    fn hex(input: &str, length: usize) -> bool {
        input.len() == length && input.bytes().all(|c| c.is_ascii_hexdigit())
    }
    let token = headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "));
    match token {
        Some(token) if hex(id, 32) && hex(token, 64) => Ok(token.to_owned()),
        _ => Err(ApiError::UNAUTHORIZED),
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Receipt {
    schema: u8,
    sequence: u8,
    nonce: String,
    action: Action,
    evidence: Value,
}

async fn health() -> Json<Value> {
    Json(json!({"schema":SCHEMA,"status":"ok"}))
}

async fn observe(
    State(host): State<Arc<Coordinator>>,
    RoutePath(id): RoutePath<String>,
    headers: HeaderMap,
    Json(receipt): Json<Receipt>,
) -> ApiResult<Json<Value>> {
    let token = bearer(&headers, &id)?;
    let permit = host
        .requests
        .clone()
        .try_acquire_owned()
        .map_err(|_| ApiError(StatusCode::TOO_MANY_REQUESTS, "busy"))?;
    let report = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let clock = now_ms();
        host.store
            .lock()
            .map_err(ApiError::internal)?
            .update(&id, Some(&token), |session| {
                if receipt.schema != SCHEMA {
                    return Err(ApiError::BAD);
                }
                if clock >= session.expires_ms {
                    return Err(ApiError::EXPIRED);
                }
                let digest = hash(&serde_json::to_string(&receipt).map_err(ApiError::internal)?);
                if session.state != "cancelled" && session.receipt_ack.as_ref() == Some(&digest) {
                    return Ok(session.response(clock));
                }
                let lease = session.pending.as_ref().ok_or(ApiError::CONFLICT)?;
                if session.status(clock) != "active"
                    || lease.expires_ms <= clock
                    || lease.sequence != receipt.sequence
                    || lease.nonce != receipt.nonce
                    || lease.action != receipt.action
                {
                    return Err(ApiError::CONFLICT);
                }
                let mut evidence =
                    crate::cloud_evidence::clean(&receipt.evidence).ok_or(ApiError::BAD)?;
                if matches!(
                    receipt.action.probe,
                    Probe::GuestVulkan | Probe::VulkanPresent | Probe::DxvkPresent
                ) {
                    let identity = session.current_observations().iter().find(|item| {
                        item.action.probe == Probe::AndroidVulkan
                            && item.evidence["outcome"] == "passed"
                    });
                    let matches = identity.is_some_and(|host| {
                        ["vendor_id", "device_id"].iter().all(|key| {
                            host.evidence[*key].is_u64() && host.evidence[*key] == evidence[*key]
                        })
                    });
                    evidence["physical_identity_matches"] =
                        json!(matches && evidence["physical_identity_matches"] == true);
                }
                if session.route.is_some()
                    && cloud_route::confirms(
                        session.current_observations(),
                        receipt.action,
                        &evidence,
                    )
                {
                    let route = session
                        .route
                        .as_mut()
                        .context("ruta perdida")
                        .map_err(ApiError::internal)?;
                    route.proof_observation = Some(session.observations.len());
                    route.review_pending = true;
                    route.stop_reason = Some("physical_chain_observed".into());
                } else if session.route.is_some()
                    && receipt.action.probe == Probe::DxvkPresent
                    && evidence["outcome"] == "passed"
                {
                    evidence["outcome"] = json!("rejected");
                    evidence["failure_stage"] = json!("proof_validation");
                } else if session.route.is_none()
                    && gpu_agent::confirms_presentation(receipt.action, &evidence)
                {
                    session.state = session.presentation_state().into();
                }
                session.record(
                    Observation {
                        action: receipt.action,
                        evidence,
                    },
                    clock,
                );
                session.pending = None;
                session.receipt_ack = Some(digest);
                Ok(session.response(clock))
            })
    })
    .await
    .map_err(ApiError::internal)??;
    Ok(Json(report))
}

async fn next(
    State(host): State<Arc<Coordinator>>,
    RoutePath(id): RoutePath<String>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let token = bearer(&headers, &id)?;
    if body != json!({}) {
        return Err(ApiError::BAD);
    }
    let permit = host
        .requests
        .clone()
        .try_acquire_owned()
        .map_err(|_| ApiError(StatusCode::TOO_MANY_REQUESTS, "busy"))?;
    let report = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        host.next(&id, &token)
    })
    .await
    .map_err(ApiError::internal)??;
    Ok(Json(report))
}

impl Coordinator {
    fn next(&self, id: &str, token: &str) -> ApiResult<Value> {
        let slot = self.planning.try_acquire();
        let clock = now_ms();
        let mut store = self.store.lock().map_err(ApiError::internal)?;
        let snapshot = store.update(id, Some(token), |session| {
            if clock >= session.expires_ms {
                return Err(ApiError::EXPIRED);
            }
            if session.provider == DeviceProvider::FirebaseManaged && session.firebase.is_none() {
                return Err(ApiError(StatusCode::CONFLICT, "matrix_not_reserved"));
            }
            if session.status(clock) != "active" {
                return Ok(Err(session.response(clock)));
            }
            if session
                .simulated_planner
                .is_some_and(|mode| mode != self.simulated)
            {
                return Err(ApiError(StatusCode::CONFLICT, "planning_mode_changed"));
            }
            if let Some(lease) = session.pending.as_ref() {
                if lease.expires_ms > clock {
                    return Ok(Err(session.response(clock)));
                }
                session.record(
                    Observation {
                        action: lease.action,
                        evidence: json!({"outcome":"blocked","failure_kind":"timeout"}),
                    },
                    clock,
                );
                session.pending = None;
            }
            if session.requests >= session.rounds {
                if let Some(route) = &mut session.route {
                    route
                        .stop_reason
                        .get_or_insert_with(|| "round_limit".into());
                    session.finish_route();
                } else {
                    session.state = "budget_exhausted".into();
                }
                return Ok(Err(session.response(clock)));
            }
            if session.planning_until_ms > clock || slot.is_err() {
                return Ok(Err(json!({"schema":SCHEMA,"state":"waiting"})));
            }
            session.requests += 1;
            session.simulated_planner = Some(self.simulated);
            session.planning_until_ms = clock + 90_000;
            Ok(Ok(
                serde_json::to_string(&session).map_err(ApiError::internal)?
            ))
        })?;
        let snapshot = match snapshot {
            Ok(snapshot) => snapshot,
            Err(reply) => return Ok(reply),
        };
        let mut session: Session = serde_json::from_str(&snapshot).map_err(ApiError::internal)?;
        let guidance = store
            .guidance(id, &session, clock)
            .map_err(ApiError::internal)?;
        let same_hardware = guidance
            .histories
            .iter()
            .filter(|entry| entry["same_hardware"] == true)
            .count();
        let candidate_sessions = guidance.histories.len();
        drop(store);

        let remaining = Duration::from_millis(session.expires_ms.saturating_sub(clock + 1_000));
        let mut choices = gpu_agent::allowed_actions(
            session.current_observations(),
            &session.allow_driver,
            remaining,
        );
        choices.retain(|action| action.probe != Probe::CompareResults);
        if gpu_agent::may_prepare(
            session.current_observations(),
            session.allow_prepare,
            remaining,
        ) {
            choices.push(Action::new(Probe::PrepareRuntime, Driver::Default));
        }
        let default_probe = cloud_learning::default_probe();
        let scope = cloud_learning::scope(session.current_observations());
        let deferred = session
            .memory_consultations
            .iter()
            .filter_map(|entry| entry.accepted_reuse.as_ref())
            .any(|reuse| {
                clock < reuse.valid_until_ms && scope.as_ref() == Some(&reuse.scope_sha256)
            });
        if deferred && cloud_learning::has_alternative(&choices) {
            choices.retain(|action| *action != default_probe);
        }
        if session.route.is_some() {
            cloud_route::constrain(&mut choices, session.current_observations());
        }
        let review_reason = session
            .route
            .as_ref()
            .and_then(|route| {
                if route.review_pending {
                    Some(route.stop_reason.as_deref().unwrap_or("review_pending"))
                } else if session.observations.len() >= usize::from(route.experiment_limit) {
                    Some("experiment_limit")
                } else if session.requests >= session.rounds {
                    Some("round_limit")
                } else if choices.is_empty() {
                    Some("no_authorized_action")
                } else {
                    None
                }
            })
            .map(str::to_owned);
        let offered_reuse = guidance.option.filter(|_| {
            choices.contains(&default_probe) && cloud_learning::has_alternative(&choices)
        });
        let memory = json!({"historical":guidance.histories,"reuse_option":offered_reuse.as_ref().map(|item|
            json!({"id":item.id,"operation":default_probe,"verified_equivalence":true,"finding":"no_physical_device",
                "source_session":item.source_session,"valid_until_ms":item.valid_until_ms})),
            "prior_rejection":session.memory_consultations.last().and_then(|entry| entry.policy_rejection.as_ref())});
        let previous_calls = session.model_calls.len();
        let fresh_requirements = session.route.as_ref().map(|route| {
            cloud_route::requirements(
                session.current_observations(),
                route.proof_observation.is_some(),
            )
        });
        let decision = if let Some(reason) = review_reason.as_deref() {
            let review = self.review(&mut session, reason);
            return self.store.lock().map_err(ApiError::internal)?.update(
                id,
                Some(token),
                |current| {
                    if current.status(now_ms()) != "active" || current.requests != session.requests
                    {
                        return Ok(current.response(now_ms()));
                    }
                    current.planning_until_ms = 0;
                    current.model_calls = session.model_calls;
                    let route = current
                        .route
                        .as_mut()
                        .context("ruta perdida")
                        .map_err(ApiError::internal)?;
                    route.stop_reason = Some(reason.into());
                    route.review = review.ok();
                    route.review_pending = false;
                    current.finish_route();
                    Ok(current.response(now_ms()))
                },
            );
        } else {
            self.decide(&mut session, &choices, memory, remaining)
        };
        let sent_to_model = !self.simulated
            && session.model_calls.len() > previous_calls
            && session
                .model_calls
                .last()
                .is_some_and(|call| call.total_tokens.is_some() || call.outcome == "ok");

        let clock = now_ms();
        let response =
            self.store
                .lock()
                .map_err(ApiError::internal)?
                .update(id, Some(token), |current| {
                    if current.status(clock) != "active" || current.requests != session.requests {
                        return Ok(current.response(clock));
                    }
                    current.planning_until_ms = 0;
                    current.model_calls = session.model_calls;
                    let mut consultation = MemoryConsultation {
                        round: current.requests,
                        candidate_sessions,
                        same_hardware,
                        sent_to_model,
                        comparisons: guidance.comparisons,
                        offered_reuse,
                        accepted_reuse: None,
                        repeat_reason: None,
                        policy_rejection: None,
                        offered_choices: fresh_requirements.as_ref().map(|_| choices.clone()),
                        fresh_requirements,
                    };
                    match decision {
                        Ok(mut decision) => {
                            decision.hypothesis = decision
                                .hypothesis
                                .chars()
                                .filter(|c| !c.is_control())
                                .take(240)
                                .collect();
                            consultation.repeat_reason = decision.repeat_reason;
                            let action = match cloud_learning::authorize(
                                &decision,
                                &choices,
                                consultation.offered_reuse.as_ref(),
                            ) {
                                Ok(reuse) => {
                                    consultation.accepted_reuse =
                                        reuse.filter(|value| clock < value.valid_until_ms);
                                    if decision.reuse_id.is_some()
                                        && consultation.accepted_reuse.is_none()
                                    {
                                        consultation.policy_rejection =
                                            Some("reuse_expired".into());
                                    }
                                    decision.action
                                }
                                Err(reason) => {
                                    consultation.policy_rejection = Some(reason.into());
                                    None
                                }
                            };
                            if let Some(action) =
                                action.filter(|_| consultation.policy_rejection.is_none())
                            {
                                let expires_ms = clock + action.probe.timeout().as_millis() as u64;
                                if expires_ms <= current.expires_ms {
                                    let expires_ms =
                                        if current.provider == DeviceProvider::FirebaseBatch {
                                            current.expires_ms
                                        } else {
                                            expires_ms
                                        };
                                    current.pending = Some(Lease {
                                        sequence: current.requests,
                                        nonce: random_hex::<8>().map_err(ApiError::internal)?,
                                        expires_ms,
                                        action,
                                        issued_ms: clock,
                                    });
                                } else {
                                    consultation.accepted_reuse = None;
                                    if let Some(route) = &mut current.route {
                                        route.stop_reason = Some("time_limit".into());
                                        route.review_pending = true;
                                    } else {
                                        current.state = "budget_exhausted".into();
                                    }
                                }
                            } else if decision.action.is_none()
                                && consultation.policy_rejection.is_none()
                            {
                                if let Some(route) = &mut current.route {
                                    route.stop_reason = Some("model_no_useful_action".into());
                                    route.review_pending = true;
                                } else {
                                    current.state = "complete".into();
                                }
                            }
                            current.decisions.push(Decision {
                                hypothesis: decision.hypothesis,
                                action: decision.action,
                            });
                        }
                        Err(error) => {
                            if let Some(route) = &mut current.route {
                                if error.is::<CloudBudgetExceeded>() {
                                    route.stop_reason = Some("planning_budget".into());
                                    route.review_pending = true;
                                } else if error.is::<cloud_route::UnlistedChoice>() {
                                    consultation.policy_rejection = Some(error.to_string());
                                } else {
                                    current.state = "provider_error".into();
                                }
                            } else {
                                current.state = "provider_error".into();
                            }
                        }
                    }
                    current.memory_consultations.push(consultation);
                    if current.state == "active" && current.pending.is_none() {
                        Ok(json!({"schema":SCHEMA,"state":"waiting"}))
                    } else {
                        Ok(current.response(clock))
                    }
                })?;
        eprintln!(
            "{}",
            json!({"event":"cloud_planned","state":response["state"],"round":session.requests})
        );
        Ok(response)
    }

    fn decide(
        &self,
        session: &mut Session,
        choices: &[Action],
        memory: Value,
        remaining: Duration,
    ) -> Result<cloud_learning::Decision> {
        if choices.is_empty() || self.simulated {
            return Ok(cloud_learning::Decision {
                hypothesis: if self.simulated {
                    "Deterministic QA fixture"
                } else {
                    "No authorized operation remains"
                }
                .into(),
                action: choices.first().copied(),
                reuse_id: None,
                repeat_reason: None,
            });
        }
        let (token_limit, request_cap) =
            session
                .route
                .as_ref()
                .map_or((session.token_budget, None), |route| {
                    (
                        session.token_budget.saturating_sub(route.review_reserve),
                        Some(route.request_token_limit),
                    )
                });
        let mut provider = self.provider_for(session, token_limit, request_cap, 384)?;
        if let Some(route) = &session.route {
            let menu: Vec<_> = choices
                .iter()
                .enumerate()
                .map(|(index, action)| json!({"choice":index+1,"operation":action}))
                .collect();
            let input = json!({"fresh_requirements":cloud_route::requirements(session.current_observations(),route.proof_observation.is_some()),
                "offered_choices":menu,"current_evidence":cloud_route::facts(session.current_observations()),
                "prior_checkpoint_advisory":cloud_route::facts(&session.observations[..route.fresh_from.min(session.observations.len())]).into_iter().rev().take(2).collect::<Vec<_>>(),
                "historical_advisory":memory,"remaining_seconds":remaining.as_secs()});
            let choice: cloud_route::Choice =
                provider.ask(Stage::CloudRoutePlan, &input, &mut session.model_calls)?;
            Ok(choice.resolve(choices)?)
        } else {
            let input = gpu_agent::planning_input(
                &session.observations,
                choices,
                &session.allow_driver,
                memory,
                remaining,
            );
            provider.ask(Stage::CloudGpuPlan, &input, &mut session.model_calls)
        }
    }

    fn provider_for(
        &self,
        session: &Session,
        token_limit: u64,
        request_cap: Option<u64>,
        output: u32,
    ) -> Result<Provider> {
        // Interrupted attempts are still charged to the per-session planning budget.
        let previous_cost = session
            .model_calls
            .iter()
            .map(|call| {
                call.total_tokens.unwrap_or_else(|| {
                    if call.outcome == CloudBudgetExceeded.to_string() {
                        0
                    } else {
                        session.token_budget
                    }
                })
            })
            .fold(0u64, u64::saturating_add);
        let missed =
            u64::from(session.requests.saturating_sub(1)) > session.model_calls.len() as u64;
        let spent = if missed {
            session.token_budget
        } else {
            previous_cost
        };
        #[cfg(test)]
        let fixture = self.fixture_endpoint.as_deref();
        #[cfg(not(test))]
        let fixture: Option<&str> = None;
        let mut provider = match fixture {
            #[cfg(test)]
            Some(endpoint) => Provider::fixture_cloud(endpoint, spent, token_limit)?,
            _ => {
                let key = cloud_credentials::load()?.context("credencial Cloud sin configurar")?;
                Provider::cloud_deepseek(self.model.clone(), key, spent, token_limit)?
            }
        };
        if let Some(cap) = request_cap {
            provider.cap_cloud_request(cap, output);
        }
        Ok(provider)
    }

    fn review(&self, session: &mut Session, reason: &str) -> Result<cloud_route::Review> {
        if self.simulated {
            return Ok(cloud_route::Review {
                conclusion: "Interpretación del perfil sintético de QA".into(),
                next_hypothesis: None,
            });
        }
        let route = session.route.as_ref().context("ruta perdida")?;
        let mut provider = self.provider_for(
            session,
            session.token_budget,
            Some(route.request_token_limit.min(route.review_reserve)),
            256,
        )?;
        let input = json!({"proof_observed":route.proof_observation.is_some(),"stop_reason":reason,
            "latest_fresh_observations":cloud_route::facts(session.current_observations()).into_iter().rev().take(4).collect::<Vec<_>>()});
        let mut review: cloud_route::Review =
            provider.ask(Stage::CloudRouteReview, &input, &mut session.model_calls)?;
        fn clean(text: &str) -> String {
            text.chars().filter(|c| !c.is_control()).take(240).collect()
        }
        review.conclusion = clean(&review.conclusion);
        review.next_hypothesis = review.next_hypothesis.as_deref().map(clean);
        Ok(review)
    }
}

async fn audit_protocol(request: Request, next: Next) -> Response {
    let response = next.run(request).await;
    if !response.status().is_success() {
        eprintln!(
            "{}",
            json!({"event":"cloud_protocol_rejection","http_status":response.status().as_u16()})
        );
    }
    response
}

fn router(host: Arc<Coordinator>) -> Router {
    Router::new()
        .route("/healthz", get(health))
        .route("/v1/device/{id}/next", post(next))
        .route("/v1/device/{id}/observe", post(observe))
        .layer(DefaultBodyLimit::max(MAX_BODY))
        .layer(tower_http::timeout::TimeoutLayer::with_status_code(
            StatusCode::GATEWAY_TIMEOUT,
            Duration::from_secs(85),
        ))
        .layer(middleware::from_fn(audit_protocol))
        .with_state(host)
}

pub fn execute(command: Command, directory: &Path) -> Result<Value> {
    match command {
        Command::Credential { command } => cloud_credentials::execute(command),
        Command::Serve {
            port,
            simulated,
            model,
        } => {
            if !simulated {
                ensure!(
                    cloud_credentials::load()?.is_some(),
                    "registra primero la credencial de ARE Cloud"
                );
            }
            let host = Arc::new(Coordinator {
                store: Mutex::new(Store::open(directory)?),
                simulated,
                model,
                #[cfg(test)]
                fixture_endpoint: None,
                planning: tokio::sync::Semaphore::new(2),
                requests: Arc::new(tokio::sync::Semaphore::new(12)),
            });
            let runtime = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .max_blocking_threads(12)
                .enable_all()
                .build()?;
            runtime.block_on(async move {
                let address = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
                let listener = tokio::net::TcpListener::bind(address).await?;
                eprintln!("{}", json!({"event":"cloud_listening","address":listener.local_addr()?.to_string(),"simulated_planner":simulated}));
                axum::serve(listener, router(host)).with_graceful_shutdown(async { let _ = tokio::signal::ctrl_c().await; }).await?;
                Ok(json!({"status":"stopped"}))
            })
        }
        Command::SessionCreate {
            provider,
            rounds,
            minutes,
            allow_driver,
            allow_prepare,
            token_budget,
            memory_mode,
            history_before_ms,
            route,
        } => {
            let route = if route.d3d11 {
                ensure!(
                    rounds >= 6 && minutes >= 9,
                    "D3D11 requiere como mínimo 6 rondas incluida la revisión y 9 minutos"
                );
                ensure!(
                    token_budget > route.review_reserve.saturating_add(2_048),
                    "el presupuesto debe cubrir el plan y la revisión reservada"
                );
                Some(cloud_route::Route::new(route))
            } else {
                None
            };
            let mut store = Store::open(directory)?;
            let tx = store
                .0
                .transaction_with_behavior(TransactionBehavior::Immediate)?;
            let clock = now_ms();
            ensure!(
                history_before_ms.is_none_or(|cutoff| cutoff <= clock),
                "el corte histórico debe ser anterior o igual al momento actual"
            );
            let active: i64 = tx.query_row(
                "SELECT count(*) FROM cloud_sessions_v1 WHERE active=1 AND expires_ms>?1",
                [clock as i64],
                |r| r.get(0),
            )?;
            ensure!(active < MAX_ACTIVE, "límite de sesiones activas alcanzado");
            let id = random_hex::<16>()?;
            let token = random_hex::<32>()?;
            let expires_ms = clock + u64::from(minutes) * 60_000;
            let session = Session {
                provider,
                expires_ms,
                rounds,
                requests: 0,
                token_budget,
                allow_driver,
                allow_prepare,
                state: "active".into(),
                simulated_planner: None,
                planning_until_ms: 0,
                pending: None,
                decisions: vec![],
                model_calls: vec![],
                observations: vec![],
                memory_consultations: vec![],
                memory_mode,
                observation_times_ms: vec![],
                route,
                receipt_ack: None,
                firebase: None,
                history_before_ms,
                started_ms: clock,
                observation_durations_ms: vec![],
                finished_ms: None,
            };
            tx.execute(
                "INSERT INTO cloud_sessions_v1 VALUES (?1,?2,?3,1,?4,?5)",
                params![
                    id,
                    hash(&token),
                    expires_ms as i64,
                    serde_json::to_string(&session)?,
                    clock as i64
                ],
            )?;
            tx.commit()?;
            Ok(
                json!({"schema":SCHEMA,"session_id":id,"device_token":token,"expires_ms":expires_ms,"provider":provider}),
            )
        }
        Command::Status { id } => status_report(&load_session(&Store::open(directory)?, &id)?),
        Command::Cancel { id } => Store::open(directory)?
            .update(&id, None, |session| {
                if session.status(now_ms()) == "active" {
                    if let Some(lease) = session.pending.take() {
                        if let Some(route) = &mut session.route {
                            route.resume_after_ms = route.resume_after_ms.max(lease.expires_ms);
                        }
                        session.record(
                            Observation {
                                action: lease.action,
                                evidence: json!({"outcome":"blocked","failure_kind":"cancelled"}),
                            },
                            now_ms(),
                        );
                    }
                    session.state = "cancelled".into();
                }
                Ok(session.response(now_ms()))
            })
            .map_err(|err| anyhow::anyhow!(err.1)),
        Command::SessionResume {
            id,
            minutes,
            extra_rounds,
            extra_experiments,
            extra_tokens,
        } => {
            let mut store = Store::open(directory)?;
            let tx = store
                .0
                .transaction_with_behavior(TransactionBehavior::Immediate)?;
            let clock = now_ms();
            let payload: String = tx
                .query_row(
                    "SELECT payload FROM cloud_sessions_v1 WHERE id=?1",
                    [&id],
                    |row| row.get(0),
                )
                .context("sesión inexistente")?;
            let mut session: Session = serde_json::from_str(&payload)?;
            ensure!(
                session.provider != DeviceProvider::FirebaseManaged,
                "recupera la matriz Firebase existente mediante inspect, una nueva ejecución requiere otra sesión"
            );
            let resumable = if session.route.is_some() {
                matches!(
                    session.status(clock),
                    "restored_inactive"
                        | "paused_budget"
                        | "inconclusive"
                        | "cancelled"
                        | "expired"
                ) || (session.state == "presentation_reported"
                    && session
                        .route
                        .as_ref()
                        .is_some_and(|route| route.review.is_none()))
            } else {
                session.state == "restored_inactive"
                    && extra_rounds == 0
                    && extra_experiments == 0
                    && extra_tokens == 0
            };
            ensure!(
                resumable,
                "el estado no contiene un checkpoint reanudable para esta sesión"
            );
            ensure!(
                session.rounds.saturating_add(extra_rounds) <= 18
                    && session.token_budget.saturating_add(extra_tokens) <= 36_000,
                "la extensión supera el límite acumulado"
            );
            session.rounds += extra_rounds;
            session.token_budget += extra_tokens;
            ensure!(
                session.requests < session.rounds,
                "autoriza más rondas para continuar desde el checkpoint"
            );
            if let Some(lease) = session.pending.take() {
                session.record(
                    Observation {
                        action: lease.action,
                        evidence: json!({"outcome":"blocked","failure_kind":"timeout"}),
                    },
                    clock,
                );
            }
            if let Some(route) = &mut session.route {
                ensure!(
                    clock >= route.resume_after_ms,
                    "espera a que venza el watchdog de la sonda QA en curso"
                );
                ensure!(
                    route.experiment_limit.saturating_add(extra_experiments) <= 16,
                    "la extensión supera el límite de experimentos"
                );
                route.experiment_limit += extra_experiments;
                if route.proof_observation.is_none() {
                    ensure!(
                        session.observations.len() < usize::from(route.experiment_limit),
                        "autoriza más experimentos para continuar desde el checkpoint"
                    );
                    route.fresh_from = session.observations.len();
                    route.stop_reason = None;
                }
                route.review_pending = route.proof_observation.is_some();
                route.review = None;
            }
            session.planning_until_ms = 0;
            session.receipt_ack = None;
            session.finished_ms = None;
            let active: i64 = tx.query_row(
                "SELECT count(*) FROM cloud_sessions_v1 WHERE active=1 AND expires_ms>?1",
                [clock as i64],
                |row| row.get(0),
            )?;
            ensure!(active < MAX_ACTIVE, "límite de sesiones activas alcanzado");
            let token = random_hex::<32>()?;
            session.expires_ms = clock + u64::from(minutes) * 60_000;
            session.state = "active".into();
            tx.execute("UPDATE cloud_sessions_v1 SET token_hash=?1,expires_ms=?2,active=1,payload=?3,touched_ms=?4 WHERE id=?5",
                params![hash(&token),session.expires_ms as i64,serde_json::to_string(&session)?,clock as i64,id])?;
            tx.commit()?;
            Ok(
                json!({"schema":SCHEMA,"session_id":id,"device_token":token,"expires_ms":session.expires_ms,"provider":session.provider}),
            )
        }
        Command::AdbRun {
            id,
            port,
            adb,
            device,
            token_stdin,
        } => {
            ensure_provider(directory, &id, DeviceProvider::Adb)?;
            crate::cloud_device::adb(port, &id, adb, device, token_stdin)
        }
        Command::BatchPlan { id, port } => {
            ensure_provider(directory, &id, DeviceProvider::FirebaseBatch)?;
            crate::cloud_device::batch_plan(port, &id)
        }
        Command::BatchRecord {
            id,
            port,
            ticket,
            log,
        } => {
            ensure_provider(directory, &id, DeviceProvider::FirebaseBatch)?;
            crate::cloud_device::batch_record(port, &id, &ticket, &log)
        }
        Command::Export { directory: backup } => crate::cloud_backup::export(directory, &backup),
        Command::Restore { directory: backup } => crate::cloud_backup::restore(directory, &backup),
        Command::MemoryReplay { prior, current } => memory_replay(&prior, &current),
        Command::HistoryImport { report } => {
            use std::{fs::File, io::Read};
            let source: Value = serde_json::from_reader(File::open(report)?.take(1_000_000))?;
            let record = source.get("record").unwrap_or(&source);
            let entries = record["observations"]
                .as_array()
                .filter(|entries| !entries.is_empty() && entries.len() <= 24)
                .context("informe GPU sin observaciones acotadas")?;
            let observations: Vec<Observation> = entries
                .iter()
                .map(|value| -> Result<Observation> {
                    let mut entry: Observation = serde_json::from_value(value.clone())?;
                    entry.evidence = crate::cloud_evidence::clean(&entry.evidence)
                        .context("evidencia histórica inválida")?;
                    Ok(entry)
                })
                .collect::<Result<_>>()?;
            ensure!(
                observations
                    .iter()
                    .any(|item| item.action.probe == Probe::AndroidVulkan
                        && item.evidence["outcome"] == "passed"),
                "falta identidad Vulkan en el informe"
            );
            let payload = serde_json::to_string(&observations)?;
            let id = hash(&payload);
            let store = Store::open(directory)?;
            let inserted = store.0.execute(
                "INSERT OR IGNORE INTO cloud_advisory_gpu_v1 VALUES (?1,?2,?3)",
                params![id, payload, now_ms() as i64],
            )?;
            Ok(
                json!({"id":id,"inserted":inserted==1,"observations":observations.len(),"provenance":"advisory_import","requires_fresh_verification":true}),
            )
        }
        Command::Firebase { command } => firebase(command, directory),
        Command::Compare {
            without_memory,
            with_memory,
        } => {
            let store = Store::open(directory)?;
            compare(
                &load_session(&store, &without_memory)?,
                &load_session(&store, &with_memory)?,
            )
        }
    }
}

fn load_session(store: &Store, id: &str) -> Result<Session> {
    let payload: String = store
        .0
        .query_row(
            "SELECT payload FROM cloud_sessions_v1 WHERE id=?1",
            [id],
            |row| row.get(0),
        )
        .context("sesión inexistente")?;
    Ok(serde_json::from_str(&payload)?)
}

fn status_report(session: &Session) -> Result<Value> {
    let mut report = serde_json::to_value(session)?;
    let provenance = if session.provider == DeviceProvider::Simulated
        || session.simulated_planner == Some(true)
    {
        "simulated"
    } else if session
        .firebase
        .as_ref()
        .is_some_and(|run| run.verified_origin)
    {
        "firebase_linked_receipts"
    } else {
        "reported_receipts"
    };
    report["compatibility"] =
        crate::cloud_levels::evaluate(session.current_observations(), provenance);
    report["diagnostics"] = diagnostics(session);
    if let Some(object) = report.as_object_mut() {
        object.remove("receipt_ack");
    }
    Ok(report)
}

fn diagnostics(session: &Session) -> Value {
    let calls: Vec<_> = session
        .model_calls
        .iter()
        .filter_map(|call| call.total_tokens)
        .collect();
    let tokens = calls.iter().copied().sum::<u64>();
    let worst_cost_usd =
        (calls.len() == session.model_calls.len()).then_some(tokens as f64 * 1.2 / 1_000_000.0);
    let reject_count = session
        .memory_consultations
        .iter()
        .filter(|step| step.policy_rejection.is_some())
        .count();
    let reused = session
        .memory_consultations
        .iter()
        .filter(|step| step.accepted_reuse.is_some())
        .count();
    let seen = session
        .memory_consultations
        .iter()
        .filter(|step| step.sent_to_model && step.candidate_sessions > 0)
        .count();
    let hypotheses: Vec<_> = session.decisions.iter().filter_map(|decision| {
        let operation = decision.action?;
        let outcome = session.observations.iter().find(|receipt| receipt.action == operation).map(|r| &r.evidence["outcome"]);
        Some(json!({"operation":operation,"hypothesis":decision.hypothesis,"probe_outcome":outcome}))
    }).collect();
    let preparation_ms = session
        .observations
        .iter()
        .zip(&session.observation_durations_ms)
        .find_map(|(o, time)| {
            (o.action.probe == Probe::PrepareRuntime)
                .then_some(*time)
                .flatten()
        });
    let end_ms = session
        .finished_ms
        .or_else(|| (session.status(now_ms()) == "expired").then_some(session.expires_ms));
    json!({"model_calls":session.model_calls.len(),"known_tokens":tokens,
        "unknown_token_calls":session.model_calls.len()-calls.len(),
        "inference_ms":session.model_calls.iter().map(|call| call.latency_ms).sum::<u64>(),
        "total_session_ms":end_ms.filter(|_| session.started_ms != 0).map(|end| end.saturating_sub(session.started_ms)),
        "preparation_ms":preparation_ms,
        "observed_infrastructure_failures":session.observations.iter().filter(|o|
            o.evidence["failure_kind"] == "infrastructure" || (o.action.probe == Probe::PrepareRuntime && o.evidence["outcome"] != "passed")).count(),
        "deepseek_flash_peak_upper_estimate_usd":worst_cost_usd,
        "observations":session.observations.len(),"policy_rejections":reject_count,
        "memory_exposed_rounds":seen,"verified_deferrals":reused,"hypotheses_and_outcomes":hypotheses})
}

fn compare(a: &Session, b: &Session) -> Result<Value> {
    ensure!(
        a.memory_mode == cloud_learning::Mode::Off && b.memory_mode != cloud_learning::Mode::Off,
        "la primera sesión debe tener memoria desactivada y la segunda habilitada"
    );
    ensure!(
        a.history_before_ms.is_some() && a.history_before_ms == b.history_before_ms,
        "se requiere el mismo corte histórico explícito"
    );
    let (Some(fa), Some(fb)) = (&a.firebase, &b.firebase) else {
        anyhow::bail!("la comparación controlada requiere dos matrices Firebase");
    };
    let (Some(ra), Some(rb)) = (&a.route, &b.route) else {
        anyhow::bail!("ambas sesiones deben usar el objetivo D3D11");
    };
    ensure!(
        fa.plan.target == fb.plan.target
            && fa.plan.app_sha256 == fb.plan.app_sha256
            && fa.plan.test_sha256 == fb.plan.test_sha256
            && fa.plan.timeout_seconds == fb.plan.timeout_seconds
            && fa.plan.project == fb.plan.project
            && a.allow_driver == b.allow_driver
            && a.allow_prepare == b.allow_prepare
            && a.rounds == b.rounds
            && a.token_budget == b.token_budget
            && ra.experiment_limit == rb.experiment_limit
            && ra.review_reserve == rb.review_reserve
            && ra.request_token_limit == rb.request_token_limit
            && a.expires_ms.saturating_sub(a.started_ms)
                == b.expires_ms.saturating_sub(b.started_ms),
        "las condiciones, APK o presupuestos son distintos"
    );
    let scopes = [a, b].map(|session| cloud_learning::scope(session.current_observations()));
    Ok(
        json!({"A":status_report(a)?,"B":status_report(b)?,"history_before_ms":a.history_before_ms,
        "same_planned_conditions":true,"physical_pool_instance_not_guaranteed":true,
        "measured_runtime_scope_sha256":scopes,
        "same_measured_runtime_scope":scopes[0].as_ref().zip(scopes[1].as_ref()).map(|(a,b)| a == b)}),
    )
}

fn firebase(command: crate::cloud_firebase::Command, directory: &Path) -> Result<Value> {
    use crate::cloud_firebase::{self as ftl, Checkpoint, Firebase, HttpGoogle, Plan};
    use std::io;
    match command {
        ftl::Command::Plan {
            spec,
            app,
            test,
            java,
            apksigner_jar,
            aapt,
        } => {
            let plan = Plan::load(&spec)?;
            ftl::verify_apks(&plan, &app, &test, &java, &apksigner_jar, &aapt)?;
            Ok(plan.summary())
        }
        ftl::Command::Catalog { project } => {
            let oauth = ftl::stdin_token(&mut io::stdin().lock(), 8192)?;
            Ok(serde_json::to_value(
                Firebase::new(HttpGoogle::new(oauth)?).catalog(&project)?,
            )?)
        }
        ftl::Command::Submit {
            id,
            spec,
            app,
            test,
            java,
            apksigner_jar,
            aapt,
            authorize_matrix,
        } => {
            ensure!(
                authorize_matrix,
                "falta autorización explícita para una matriz de Firebase"
            );
            let plan = Plan::load(&spec)?;
            ftl::verify_apks(&plan, &app, &test, &java, &apksigner_jar, &aapt)?;
            let mut input = io::stdin().lock();
            let oauth = ftl::stdin_token(&mut input, 8192)?;
            let token = ftl::stdin_token(&mut input, 64)?;
            drop(input);
            let lab = Firebase::new(HttpGoogle::new(oauth)?);
            let mut store = Store::open(directory)?;
            let current = load_session(&store, &id)?;
            ensure!(
                current.provider == DeviceProvider::FirebaseManaged
                    && current.firebase.is_none()
                    && current.status(now_ms()) == "active"
                    && current.requests == 0
                    && current.route.is_some(),
                "se requiere una sesión Firebase nueva sin matriz previa"
            );
            lab.preflight(&plan)?;
            let request_id = ftl::request_id(&id);
            let allow_prepare = store
                .update(&id, Some(&token), |session| {
                    let now = now_ms();
                    if session.provider != DeviceProvider::FirebaseManaged
                        || session.firebase.is_some()
                        || session.status(now) != "active"
                        || session.requests != 0
                        || session.route.is_none()
                        || session.expires_ms.saturating_sub(session.started_ms)
                            < u64::from(plan.timeout_seconds) * 1000
                    {
                        return Err(ApiError(StatusCode::CONFLICT, "matrix_budget_or_state"));
                    }
                    session.firebase = Some(Checkpoint {
                        plan: plan.clone(),
                        request_id: request_id.clone(),
                        run: None,
                        verified_origin: false,
                    });
                    let duration = session.expires_ms.saturating_sub(session.started_ms);
                    session.started_ms = now;
                    session.expires_ms = now.saturating_add(duration);
                    Ok(session.allow_prepare)
                })
                .map_err(|error| anyhow::anyhow!(error.1))?;
            let run_id = lab.submit(&plan, &id, &token, allow_prepare)
                .context("envío de matriz incierto o rechazado, consulta la consola y usa inspect --recover-matrix")?;
            let run = Run {
                id: run_id.clone(),
                state: RunState::Queued,
                artifacts: vec![],
                log_sha256: None,
                qa_state: None,
                qa_session: None,
                run_duration_ms: None,
                device_usage_ms: None,
            };
            store
                .update(&id, None, |session| {
                    let checkpoint = session
                        .firebase
                        .as_mut()
                        .context("checkpoint perdido")
                        .map_err(ApiError::internal)?;
                    if checkpoint.run.as_ref().is_some_and(|r| r.id != run_id) {
                        return Err(ApiError::CONFLICT);
                    }
                    checkpoint.run.get_or_insert(run);
                    Ok(())
                })
                .map_err(|error| anyhow::anyhow!(error.1))?;
            Ok(json!({"id":id,"matrix":run_id,"request_id":request_id,"matrix_limit":1}))
        }
        ftl::Command::Inspect {
            id,
            collect,
            recover_matrix,
        } => {
            let mut store = Store::open(directory)?;
            let session = load_session(&store, &id)?;
            let checkpoint = session.firebase.context("sesión sin reserva Firebase")?;
            let matrix = match (checkpoint.run.as_ref(), recover_matrix.as_deref()) {
                (Some(run), None) => run.id.clone(),
                (None, Some(matrix)) => matrix.to_owned(),
                _ => anyhow::bail!(
                    "indica un ID de recuperación solo si todavía no hay matriz registrada"
                ),
            };
            let oauth = ftl::stdin_token(&mut io::stdin().lock(), 8192)?;
            let run = Firebase::new(HttpGoogle::new(oauth)?).inspect(
                &checkpoint.plan,
                &id,
                &matrix,
                collect,
            )?;
            store
                .update(&id, None, |session| {
                    let clock = now_ms();
                    let state = session.status(clock).to_owned();
                    let verified = session.simulated_planner == Some(false)
                        && !session.current_observations().is_empty()
                        && run.state == RunState::Complete
                        && run.qa_session.as_deref() == Some(id.as_str())
                        && run.qa_state.as_deref() == Some(state.as_str());
                    let checkpoint = session
                        .firebase
                        .as_mut()
                        .context("checkpoint perdido")
                        .map_err(ApiError::internal)?;
                    if checkpoint.run.as_ref().is_some_and(|r| r.id != matrix) {
                        return Err(ApiError::CONFLICT);
                    }
                    if checkpoint
                        .run
                        .as_ref()
                        .is_none_or(|r| r.log_sha256.is_none())
                        || run.log_sha256.is_some()
                    {
                        checkpoint.run = Some(run);
                    }
                    checkpoint.verified_origin |= verified;
                    status_report(session).map_err(ApiError::internal)
                })
                .map_err(|error| anyhow::anyhow!(error.1))
        }
    }
}

fn ensure_provider(directory: &Path, id: &str, expected: DeviceProvider) -> Result<()> {
    let status = execute(Command::Status { id: id.into() }, directory)?;
    ensure!(
        serde_json::from_value::<DeviceProvider>(status["provider"].clone())? == expected,
        "proveedor de sesión incompatible"
    );
    Ok(())
}

fn memory_replay(prior: &Path, current: &Path) -> Result<Value> {
    use std::{fs::File, io::Read, time::Instant};
    #[derive(Deserialize)]
    struct Export {
        id: String,
        record: Session,
    }
    let read = |path: &Path| -> Result<Export> {
        Ok(serde_json::from_reader(File::open(path)?.take(1_000_000))?)
    };
    let (previous, sample) = (read(prior)?, read(current)?);
    let baseline = &sample.record.observations;
    let default = cloud_learning::default_probe();
    let position = baseline
        .iter()
        .position(|item| item.action == default)
        .context("el informe de entrada carece de la sonda predeterminada")?;
    let input = &baseline[..position];
    let prior_failure = previous
        .record
        .observations
        .iter()
        .any(|item| item.action == default && item.evidence["outcome"] == "failed");
    let historical_tokens = |session: &Session| {
        session
            .model_calls
            .iter()
            .filter_map(|call| call.total_tokens)
            .sum::<u64>()
    };
    let historical_latency = |session: &Session| {
        session
            .model_calls
            .iter()
            .map(|call| call.latency_ms)
            .sum::<u64>()
    };
    // Evaluate at the receipt time of the recorded decision, never extend its validity to today.
    let clock = sample
        .record
        .observation_times_ms
        .get(position)
        .copied()
        .unwrap_or_else(now_ms);
    let comparisons: Vec<_> = [cloud_learning::Mode::Off,cloud_learning::Mode::Advisory,cloud_learning::Mode::Verified].into_iter().map(|mode| {
        let started = Instant::now();
        let mut guidance = cloud_learning::Guidance::default();
        guidance.consider(mode,input,cloud_learning::Prior {id:&previous.id, observations:&previous.record.observations,
            observed_ms:&previous.record.observation_times_ms,local_adb:previous.record.provider==DeviceProvider::Adb
                && sample.record.provider==DeviceProvider::Adb && previous.record.simulated_planner==Some(false) && sample.record.simulated_planner==Some(false)},clock);
        let choices = gpu_agent::allowed_actions(input,&sample.record.allow_driver,Duration::from_secs(360));
        let alternative = baseline.iter().skip(position+1).map(|entry| entry.action)
            .find(|a| choices.contains(a) && cloud_learning::has_alternative(&[*a]));
        let reusable = guidance.option.as_ref().zip(alternative).and_then(|(evidence, next)| {
            cloud_learning::authorize(&cloud_learning::Decision {hypothesis:"Offline deterministic policy replay".into(),action:Some(next),
                reuse_id:Some(evidence.id.clone()),repeat_reason:None},&choices,Some(evidence)).ok().flatten()
        });
        let deferred = reusable.is_some();
        json!({"mode":mode,"scope":guidance.comparisons,"proposed_probes":baseline.len()-usize::from(deferred),
            "repeated_prior_failure":usize::from(prior_failure && !deferred),"deferred_evidence":reusable,
            "fresh_positive_probes_preserved":baseline.iter().filter(|item| item.evidence["physical_identity_matches"]==true).count(),
            "inference_calls":0,"inference_tokens":0,"local_latency_us":started.elapsed().as_micros()})
    }).collect();
    Ok(
        json!({"mode":"offline_deterministic_replay","prior":previous.id,"current":sample.id,"shared_prefix_probes":input.len(),
        "historical_provider_metrics":{"prior_tokens":historical_tokens(&previous.record),"current_tokens":historical_tokens(&sample.record),
            "prior_latency_ms":historical_latency(&previous.record),"current_latency_ms":historical_latency(&sample.record)},"comparisons":comparisons}),
    )
}

#[cfg(test)]
#[path = "cloud_tests.rs"]
mod tests;

use crate::{
    environment::{Environment, process_sample},
    experiment::{Workload, benchmark, validate},
    memory::{Checkpoint, Maintenance, Memory, Outcome, Record, hash, now_ms},
    provider::{
        Observation, Plan, Proposal, Provider, Review, Stage, validate_hypothesis, validate_review,
    },
    sandbox::{BASELINE, Guest, Sandbox, reference},
};
use anyhow::{Result, bail, ensure};
use serde_json::{Value, json};
use std::{
    path::Path,
    process,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Instant,
};

pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const MODULE_RUNTIME: &str = "Wasmtime 51.0.0";
pub const DEFAULT_GOAL: &str =
    "Reducir la latencia al sumar intensidades de píxeles u8 con resultado exacto.";

pub struct Core {
    environment: Environment,
    profile: String,
    memory: Memory,
    checkpoint: Checkpoint,
    sandbox: Sandbox,
    active: Guest,
    recovered: usize,
    startup_ms: u64,
    stop: Arc<AtomicBool>,
}

impl Core {
    pub fn open(path: &Path, environment: Environment, stop: Arc<AtomicBool>) -> Result<Self> {
        let started = Instant::now();
        let profile = environment.profile();
        let mut memory = Memory::open(path)?;
        let recovered = memory.recover_interrupted(&profile)?;
        let checkpoint = memory.checkpoint(&profile)?;
        let sandbox = Sandbox::new()?;
        let loaded = Self::load_checked(&sandbox, &memory, checkpoint.active.as_deref(), &stop);
        let (checkpoint, active) = match loaded {
            Ok(guest) => (checkpoint, guest),
            Err(error) if checkpoint.active.is_some() && !stop.load(Ordering::Relaxed) => {
                Self::restore(
                    &sandbox,
                    &mut memory,
                    &profile,
                    checkpoint,
                    "recovery",
                    &safe_reason(&error),
                    &stop,
                )?
            }
            Err(error) => return Err(error),
        };
        Ok(Self {
            environment,
            profile,
            memory,
            checkpoint,
            sandbox,
            active,
            recovered,
            startup_ms: started.elapsed().as_millis() as u64,
            stop,
        })
    }

    fn load_checked(
        sandbox: &Sandbox,
        memory: &Memory,
        digest: Option<&str>,
        stop: &AtomicBool,
    ) -> Result<Guest> {
        let source = digest.map(|digest| memory.artifact(digest)).transpose()?;
        let mut guest = sandbox.load(source.as_deref().unwrap_or(BASELINE))?;
        validate(&mut guest, stop)?;
        Ok(guest)
    }

    fn restore(
        sandbox: &Sandbox,
        memory: &mut Memory,
        profile: &str,
        checkpoint: Checkpoint,
        action: &str,
        reason: &str,
        stop: &AtomicBool,
    ) -> Result<(Checkpoint, Guest)> {
        let start = Instant::now();
        let (selected, guest) = if let Some(previous) = checkpoint.previous {
            match Self::load_checked(sandbox, memory, Some(&previous), stop) {
                Ok(guest) => (Some(previous), guest),
                Err(_) => (None, Self::load_checked(sandbox, memory, None, stop)?),
            }
        } else {
            (None, Self::load_checked(sandbox, memory, None, stop)?)
        };
        let changed = Checkpoint {
            active: selected,
            previous: None,
            revision: checkpoint.revision + 1,
        };
        memory.update_checkpoint(
            profile,
            &changed,
            &Maintenance {
                at_ms: now_ms(),
                action: action.into(),
                reason: reason.into(),
                revision: changed.revision,
                elapsed_ms: start.elapsed().as_millis() as u64,
            },
        )?;
        Ok((changed, guest))
    }

    pub fn status(&self) -> Value {
        json!({
            "core_version": CORE_VERSION, "module_runtime": MODULE_RUNTIME, "profile": self.profile,
            "process_id": process::id(), "checkpoint": self.checkpoint, "startup_ms": self.startup_ms,
            "interrupted_recovered": self.recovered, "effective_module": self.active_label()
        })
    }

    pub fn history(&self, limit: usize) -> Result<Vec<Record>> {
        self.memory.records(&self.profile, None, limit.min(100))
    }

    pub fn diagnostics(&self) -> Result<Value> {
        let events = self.memory.maintenance(&self.profile)?;
        let trials = self.history(50)?;
        let calls: Vec<_> = trials.iter().flat_map(|trial| &trial.model_calls).collect();
        let accepted = || {
            trials
                .iter()
                .filter(|trial| trial.outcome == Outcome::Accepted)
        };
        let sums = json!({
            "experiments_in_sample": trials.len(),
            "hypotheses": trials.iter().filter(|trial| trial.plan.is_some()).count(),
            "evals": trials.iter().filter(|trial| trial.benchmark.is_some()).count(),
            "calls": calls.len(),
            "model_latency_ms": calls.iter().map(|call| call.latency_ms).sum::<u64>(),
            "reported_tokens": calls.iter().filter_map(|call| call.total_tokens).sum::<u64>(),
            "calls_missing_usage": calls.iter().filter(|call| call.total_tokens.is_none()).count(),
            "accepted": accepted().count(),
            "experiment_ms": trials.iter().map(|trial| trial.duration_ms).sum::<u64>(),
            "accepted_experiment_ms": accepted().map(|trial| trial.duration_ms).sum::<u64>(),
        });
        let recent: Vec<_> = trials.iter().map(|r| json!({
            "id":r.id, "profile":r.profile, "provider":r.provider, "model":r.model,
            "baseline":r.baseline, "candidate_hash":r.hash, "status":r.outcome, "reason":r.reason,
            "correctness_cases":r.correctness_cases, "checkpoint_revision":r.checkpoint_revision,
            "benchmark":r.benchmark, "duration_ms":r.duration_ms, "activation_ms":r.activation_ms,
            "before":r.before,"after":r.after,"model_calls":r.model_calls,"resumed_from":r.resumed_from,
            "workload":r.plan.as_ref().map(|p|p.workload)
        })).collect();
        Ok(json!({
            "schema": 1, "status":self.status(), "environment":self.environment, "process":process_sample(),
            "totals":self.memory.totals(&self.profile)?, "recent_aggregates":sums,
            "recoveries_and_rollbacks":events, "experiments":recent,
        }))
    }

    pub fn rollback(&mut self) -> Result<()> {
        if self.checkpoint.active.is_none() {
            bail!("la línea base ya está activa");
        }
        (self.checkpoint, self.active) = Self::restore(
            &self.sandbox,
            &mut self.memory,
            &self.profile,
            self.checkpoint.clone(),
            "rollback",
            "Reversión solicitada por el operador.",
            &self.stop,
        )?;
        Ok(())
    }

    pub fn run_pixels(&mut self, bytes: &[u8]) -> Result<u32> {
        let expected = reference(bytes);
        let got = self.active.run(bytes);
        if matches!(got, Ok((value, _)) if value == expected) {
            return Ok(expected);
        }
        ensure!(
            self.checkpoint.active.is_some(),
            "la línea base no superó la comprobación en vivo"
        );
        let reason = match got {
            Ok((value, _)) => format!(
                "Diferencia en vivo para {} bytes (esperado {expected}, recibido {value}).",
                bytes.len()
            ),
            Err(err) => safe_reason(&err),
        };
        (self.checkpoint, self.active) = Self::restore(
            &self.sandbox,
            &mut self.memory,
            &self.profile,
            self.checkpoint.clone(),
            "runtime_recovery",
            &reason,
            &self.stop,
        )?;
        let (value, _) = self.active.run(bytes)?;
        ensure!(
            expected == value,
            "la versión recuperada no pasó la comprobación en vivo"
        );
        Ok(value)
    }

    pub fn benchmark_active(&self) -> Result<Value> {
        let mut base = self.sandbox.load(BASELINE)?;
        let wat = self.active_source()?;
        let mut candidate = self.sandbox.load(&wat)?;
        let result = benchmark(&mut base, &mut candidate, Workload::Large, &self.stop)?;
        Ok(
            json!({"profile": self.profile, "module": self.active_label(), "against":"baseline", "measurements":result}),
        )
    }

    pub fn interrupted_objective(&self) -> Result<Option<(i64, String)>> {
        self.memory.resumable(&self.profile)
    }

    pub fn adapt(
        &mut self,
        objective: &str,
        provider: &mut Provider,
        attempts: u8,
        resumed_from: Option<i64>,
    ) -> Result<Value> {
        ensure!(
            !objective.trim().is_empty() && objective.len() <= 240,
            "objetivo vacío o demasiado largo"
        );
        ensure!(
            (1..=2).contains(&attempts),
            "se permiten uno o dos experimentos por adaptación"
        );
        let pid = process::id();
        let running_input = (20_u8..=250).collect::<Vec<_>>();
        let before = self.run_pixels(&running_input)?;
        let before_module = self.active_label();
        let mut decisions = Vec::new();
        for _ in 0..attempts {
            if self.stop.load(Ordering::Relaxed) {
                break;
            }
            let start = Instant::now();
            let mut record = Record {
                id: 0,
                profile: self.profile.clone(),
                environment: self.environment.clone(),
                started_ms: now_ms(),
                core: CORE_VERSION.into(),
                runtime: MODULE_RUNTIME.into(),
                objective: objective.into(),
                provider: provider.label().into(),
                model: provider.model().into(),
                baseline: self.active_label(),
                resumed_from,
                plan: None,
                wat: None,
                hash: None,
                correctness_cases: 0,
                benchmark: None,
                review: None,
                model_calls: Vec::new(),
                before: process_sample(),
                after: None,
                duration_ms: 0,
                activation_ms: None,
                outcome: Outcome::Running,
                reason: String::new(),
                checkpoint_revision: self.checkpoint.revision,
            };
            self.memory.begin(&mut record)?;
            eprintln!(
                "Experimento {} | {} | {}",
                record.id,
                provider.label(),
                provider.model()
            );
            let result = self.evaluate(provider, &mut record);
            let cancelled = self.stop.load(Ordering::Relaxed);
            let mut activation = None;
            let mut retry = false;
            match result {
                _ if cancelled => {
                    record.outcome = Outcome::Cancelled;
                    record.reason = "El operador detuvo la adaptación.".into();
                }
                Ok(Some(guest)) => {
                    record.outcome = Outcome::Accepted;
                    record.reason =
                        "La salida fue exacta. Se alcanzó el umbral de latencia y de combustible."
                            .into();
                    let checkpoint = Checkpoint {
                        active: record.hash.clone(),
                        previous: self.checkpoint.active.clone(),
                        revision: self.checkpoint.revision + 1,
                    };
                    record.checkpoint_revision = checkpoint.revision;
                    activation = Some((guest, checkpoint));
                }
                Ok(None) => {
                    record.outcome = Outcome::Rejected;
                    if record.reason.is_empty() {
                        record.reason = "El benchmark no superó el umbral acordado.".into();
                    }
                    retry = record.review.as_ref().is_some_and(|review| review.retry);
                }
                Err(error) => {
                    record.outcome = Outcome::Rejected;
                    record.reason = safe_reason(&error);
                }
            }
            record.duration_ms = start.elapsed().as_millis() as u64;
            record.after = Some(process_sample());
            self.memory.finish(
                &record,
                activation.as_ref().map(|(_, checkpoint)| checkpoint),
            )?;
            if let Some((guest, checkpoint)) = activation {
                (self.active, self.checkpoint) = (guest, checkpoint);
            }
            eprintln!(
                "Experimento {} | {:?} | {}",
                record.id, record.outcome, record.reason
            );
            decisions.push(json!({
                "id":record.id, "outcome":record.outcome, "reason":record.reason,
                "candidate":record.hash, "benchmark":record.benchmark, "model_calls":record.model_calls
            }));
            if !retry {
                break;
            }
        }
        let after = if self.stop.load(Ordering::Relaxed) {
            None
        } else {
            Some(self.run_pixels(&running_input)?)
        };
        Ok(json!({
            "process_id":pid, "before":{"module":before_module,"result":before},
            "after":{"module":self.active_label(),"result":after}, "checkpoint":self.checkpoint, "decisions":decisions,
        }))
    }

    fn evaluate(&self, provider: &mut Provider, record: &mut Record) -> Result<Option<Guest>> {
        let active_wat = self.active_source()?;
        let plan: Plan = provider.ask(Stage::Plan, &json!({
            "objective":record.objective, "component":"sum_u8", "allowed_workloads":"small, medium, large",
            "available_observations":["environment","baseline","cases","experience"]
        }), &mut record.model_calls)?;
        validate_hypothesis(&plan)?;
        eprintln!("Hipótesis | {}", clean(&plan.hypothesis));
        let mut facts = serde_json::Map::new();
        for choice in &plan.observations {
            match choice {
                Observation::Environment => facts.insert("environment".into(), json!({
                    "architecture":self.environment.architecture, "cpu_features":self.environment.cpu_features,
                    "adapter":self.environment.adapter,
                })),
                Observation::Baseline => facts.insert("baseline".into(), json!({"id":record.baseline,"wat":active_wat})),
                Observation::Cases => facts.insert("cases".into(), json!({
                    "lengths":"0..65536", "oracle":"unsigned sum", "include":"tails, empty, boundaries, varying input patterns"
                })),
                Observation::Experience => {
                    let previous: Vec<_> = self.history(4)?.into_iter().filter(|row| row.id != record.id)
                        .map(|row| json!({"outcome":row.outcome,"gain":row.benchmark.as_ref().map(|b| b.gain),
                            "hypothesis":row.plan.map(|plan| plan.hypothesis),"reason":row.reason})).collect();
                    facts.insert("previous".into(), previous.into())
                }
            };
        }
        record.plan = Some(plan);
        self.memory.progress(record)?;
        ensure!(!self.stop.load(Ordering::Relaxed), "adaptación detenida");
        let proposal: Proposal = provider.ask(
            Stage::Propose,
            &json!({
                "objective":record.objective, "plan":record.plan, "evidence":facts,
            }),
            &mut record.model_calls,
        )?;
        record.hash = Some(hash(&proposal.wat));
        record.wat = Some(proposal.wat);
        self.memory.progress(record)?;
        ensure!(!self.stop.load(Ordering::Relaxed), "adaptación detenida");
        let source = record.wat.as_deref().unwrap_or_default();
        let mut candidate = match self.sandbox.load(source) {
            Ok(candidate) => Some(candidate),
            Err(error) => {
                record.reason = safe_reason(&error);
                None
            }
        };
        if let Some(guest) = candidate.as_mut() {
            match validate(guest, &self.stop) {
                Ok(cases) => {
                    record.correctness_cases = cases;
                    eprintln!("Validación exacta | {cases} entradas");
                    let mut baseline = self.sandbox.load(&active_wat)?;
                    match benchmark(
                        &mut baseline,
                        guest,
                        record.plan.as_ref().unwrap().workload,
                        &self.stop,
                    ) {
                        Ok(metrics) => {
                            eprintln!(
                                "Benchmark | {} ns → {} ns | {} de 9 rondas",
                                metrics.baseline_median_ns,
                                metrics.candidate_median_ns,
                                metrics.paired_wins
                            );
                            record.benchmark = Some(metrics);
                        }
                        Err(error) => record.reason = safe_reason(&error),
                    }
                }
                Err(error) => record.reason = safe_reason(&error),
            }
        }
        self.memory.progress(record)?;
        ensure!(!self.stop.load(Ordering::Relaxed), "adaptación detenida");
        let review: Review = provider.ask(Stage::Review, &json!({
            "plan":record.plan, "correctness_cases":record.correctness_cases, "reason":record.reason,
            "benchmark":record.benchmark,
        }), &mut record.model_calls)?;
        validate_review(&review)?;
        eprintln!("Revisión del modelo | {}", clean(&review.conclusion));
        record.review = Some(review);
        if !record
            .benchmark
            .as_ref()
            .is_some_and(|result| result.qualifies)
        {
            return Ok(None);
        }
        let started = Instant::now();
        let mut guest = self.sandbox.load(source)?;
        let canary = [5, 17, 0, 255, 11, 63, 155];
        ensure!(
            guest.run(&canary)?.0 == reference(&canary),
            "la instancia nueva falló la comprobación de activación"
        );
        record.activation_ms = Some(started.elapsed().as_millis() as u64);
        Ok(Some(guest))
    }

    fn active_source(&self) -> Result<String> {
        match self.checkpoint.active.as_deref() {
            Some(hash) => self.memory.artifact(hash),
            None => Ok(BASELINE.into()),
        }
    }

    fn active_label(&self) -> String {
        self.checkpoint
            .active
            .clone()
            .unwrap_or_else(|| "baseline".into())
    }
}

fn clean(message: &str) -> String {
    message
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .take(480)
        .collect()
}

fn safe_reason(error: &anyhow::Error) -> String {
    clean(&format!("{error:#}"))
}

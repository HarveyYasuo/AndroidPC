use crate::{
    component::Component,
    environment::{Environment, process_sample},
    experiment::{Counterexample, benchmark, checked_run, validate},
    memory::{Checkpoint, Failure, InvestigationRound, Outcome, Record, hash, now_ms},
    provider::{Plan, Proposal, Provider, Review, Stage, normalize_plan, normalize_review},
    runtime::{LiveComponent, brief_error},
    sandbox::{Guest, Sandbox},
};
use anyhow::{Result, bail, ensure};
use serde_json::{Map, Value, json};
use std::{
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Instant,
};

pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const MODULE_RUNTIME: &str = "Wasmtime 51.0.0";
const MAX_INVESTIGATION_ROUNDS: usize = 3;

pub struct Core {
    environment: Environment,
    profile: String,
    component: Arc<Component>,
    sandbox: Arc<Sandbox>,
    live: LiveComponent,
    recovered: usize,
    startup_ms: u64,
    stop: Arc<AtomicBool>,
}

impl Core {
    pub fn open(
        path: &Path,
        environment: Environment,
        stop: Arc<AtomicBool>,
        component: Component,
    ) -> Result<Self> {
        let started = Instant::now();
        component.validate()?;
        let profile = component.state_profile(&environment.profile());
        let component = Arc::new(component);
        let sandbox = Arc::new(Sandbox::new()?);
        let (live, recovered) = LiveComponent::open(
            path,
            component.clone(),
            profile.clone(),
            sandbox.clone(),
            &stop,
        )?;
        Ok(Self {
            environment,
            profile,
            component,
            sandbox,
            live,
            recovered,
            startup_ms: started.elapsed().as_millis() as u64,
            stop,
        })
    }

    pub fn live(&self) -> LiveComponent {
        self.live.clone()
    }

    pub fn status(&self) -> Result<Value> {
        let state = self.live.lock()?;
        Ok(json!({
            "core_version": CORE_VERSION, "module_runtime": MODULE_RUNTIME, "profile": self.profile,
            "component": self.component.name, "component_version": self.component.version,
            "process_id": std::process::id(), "checkpoint": state.checkpoint, "startup_ms": self.startup_ms,
            "interrupted_recovered": self.recovered, "effective_module": state.module(),
        }))
    }

    pub fn history(&self, limit: usize) -> Result<Vec<Record>> {
        self.live
            .lock()?
            .memory
            .records(&self.profile, None, limit.min(100))
    }

    pub fn diagnostics(&self) -> Result<Value> {
        let status = self.status()?;
        let (events, totals) = {
            let state = self.live.lock()?;
            (
                state.memory.maintenance(&self.profile)?,
                state.memory.totals(&self.profile)?,
            )
        };
        let trials = self.history(50)?;
        let calls: Vec<_> = trials.iter().flat_map(|trial| &trial.model_calls).collect();
        let count_failures = |phase: &str| {
            trials
                .iter()
                .filter(|trial| {
                    trial
                        .failure
                        .as_ref()
                        .is_some_and(|failure| failure.phase == phase)
                })
                .count()
        };
        let accepted = || {
            trials
                .iter()
                .filter(|trial| trial.outcome == Outcome::Accepted)
        };
        let sums = json!({
            "experiments_in_sample": trials.len(),
            "hypotheses": trials.iter().filter(|trial| trial.plan.is_some()).count(),
            "investigation_rounds": trials.iter().map(|trial| trial.investigation.len()).sum::<usize>(),
            "retries": trials.iter().filter(|trial| trial.retry_of.is_some()).count(),
            "generation_failures": count_failures("generation"),
            "compilation_failures": count_failures("compilation"),
            "validation_failures": count_failures("validation"),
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
            "retry_of":r.retry_of, "failure":r.failure, "review":r.review,
            "investigation":r.investigation, "workload":r.plan.as_ref().and_then(|p|p.workload.as_deref()),
        })).collect();
        Ok(json!({
            "schema": 1, "status":status, "environment":self.environment, "process":process_sample(),
            "totals":totals, "recent_aggregates":sums, "recoveries_and_rollbacks":events, "experiments":recent,
        }))
    }

    pub fn benchmark_active(&self) -> Result<Value> {
        let (wat, label) = {
            let state = self.live.lock()?;
            (state.source(&self.component)?, state.module().to_owned())
        };
        let mut base = self.sandbox.load(self.component.baseline)?;
        let mut candidate = self.sandbox.load(&wat)?;
        let result = benchmark(&self.component, &mut base, &mut candidate, &self.stop)?;
        Ok(
            json!({"profile": self.profile, "module": label, "against":"baseline", "measurements":result}),
        )
    }

    pub fn interrupted_objective(&self) -> Result<Option<(i64, String)>> {
        self.live.lock()?.memory.resumable(&self.profile)
    }

    pub fn adapt(
        &mut self,
        objective: &str,
        provider: &mut Provider,
        attempts: u8,
        resumed_from: Option<i64>,
    ) -> Result<Value> {
        self.adapt_with_feedback(objective, provider, attempts, resumed_from, None)
    }

    /// Continue the most recent rejected experiment if the agent asked to revise it.
    pub fn retry_rejected(
        &mut self,
        provider: &mut Provider,
        attempts: u8,
        experiment_id: i64,
    ) -> Result<Value> {
        let previous = self
            .history(50)?
            .into_iter()
            .find(|record| record.wat.is_some() || record.review.is_some())
            .filter(|record| {
                record.id == experiment_id
                    && record.outcome == Outcome::Rejected
                    && record.failure.is_some()
                    && record.review.as_ref().is_some_and(|review| review.retry)
            });
        let Some(previous) = previous else {
            bail!("el último experimento de este perfil no pidió un nuevo intento");
        };
        self.adapt_with_feedback(
            &previous.objective,
            provider,
            attempts,
            None,
            Some(&previous),
        )
    }

    fn adapt_with_feedback(
        &mut self,
        objective: &str,
        provider: &mut Provider,
        attempts: u8,
        resumed_from: Option<i64>,
        retry_from: Option<&Record>,
    ) -> Result<Value> {
        ensure!(
            !objective.trim().is_empty() && objective.len() <= 240,
            "objetivo vacío o demasiado largo"
        );
        ensure!(
            (1..=2).contains(&attempts),
            "se permiten uno o dos experimentos por adaptación"
        );
        let before = self.live.run(&self.component.activation_input)?;
        let mut decisions = Vec::new();
        let mut feedback = retry_from.map(Record::feedback);
        let mut retry_of = retry_from.map(|record| record.id);
        for _ in 0..attempts {
            if self.stop.load(Ordering::Relaxed) {
                break;
            }
            let start = Instant::now();
            let (active_wat, baseline, snapshot_revision) = {
                let state = self.live.lock()?;
                (
                    state.source(&self.component)?,
                    state.module().to_owned(),
                    state.checkpoint.revision,
                )
            };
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
                baseline,
                resumed_from,
                retry_of,
                plan: None,
                investigation: Vec::new(),
                failure: None,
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
                checkpoint_revision: snapshot_revision,
            };
            self.live.lock()?.memory.begin(&mut record)?;
            eprintln!(
                "Experimento {} | {} | {}",
                record.id,
                provider.label(),
                provider.model()
            );
            let result = self.evaluate(provider, &mut record, &active_wat, feedback.as_ref());
            record.after = Some(process_sample());
            let mut state = self.live.lock()?;
            let mut activation = None;
            let mut retry = false;
            match result {
                _ if self.stop.load(Ordering::Relaxed) => {
                    record.outcome = Outcome::Cancelled;
                    record.reason = "El operador detuvo la adaptación.".into();
                }
                Ok(Some(_)) if state.checkpoint.revision != snapshot_revision => {
                    record.outcome = Outcome::Rejected;
                    record.fail(
                        "activation",
                        &anyhow::anyhow!("la revisión activa cambió durante la validación"),
                    );
                }
                Ok(Some(guest)) => {
                    record.outcome = Outcome::Accepted;
                    record.reason = "La salida fue exacta y se alcanzó la política independiente de rendimiento.".into();
                    let checkpoint = Checkpoint {
                        active: record.hash.clone(),
                        previous: state.checkpoint.active.clone(),
                        revision: state.checkpoint.revision + 1,
                    };
                    record.checkpoint_revision = checkpoint.revision;
                    activation = Some((guest, checkpoint));
                }
                Ok(None) => {
                    record.outcome = Outcome::Rejected;
                    retry = record.review.as_ref().is_some_and(|review| review.retry);
                }
                Err(error) => {
                    record.outcome = Outcome::Rejected;
                    record.reason = brief_error(&error);
                    if record.failure.is_none() {
                        record.fail("investigation_or_review", &error);
                    }
                }
            }
            record.duration_ms = start.elapsed().as_millis() as u64;
            state.memory.finish(
                &record,
                activation.as_ref().map(|(_, checkpoint)| checkpoint),
            )?;
            if let Some((guest, checkpoint)) = activation {
                state.active = guest;
                state.checkpoint = checkpoint;
            }
            drop(state);
            eprintln!(
                "Experimento {} | {:?} | {}",
                record.id, record.outcome, record.reason
            );
            decisions.push(json!({
                "id":record.id, "outcome":record.outcome, "reason":record.reason, "retry_of":record.retry_of,
                "candidate":record.hash, "failure":record.failure, "benchmark":record.benchmark,
                "model_calls":record.model_calls, "investigation_rounds":record.investigation.len(),
            }));
            if !retry {
                break;
            }
            retry_of = Some(record.id);
            feedback = Some(record.feedback());
        }
        let after = if self.stop.load(Ordering::Relaxed) {
            None
        } else {
            Some(self.live.run(&self.component.activation_input)?)
        };
        let state = self.live.lock()?;
        Ok(json!({
            "process_id":std::process::id(), "component":self.component.name,
            "before":{"module":before.module,"result":before.value},
            "after":{"module":after.as_ref().map_or(state.module(), |response| response.module.as_str()),
                "result":after.as_ref().map(|response| response.value),
                "revision":after.as_ref().map(|response| response.revision)},
            "checkpoint":state.checkpoint, "decisions":decisions,
        }))
    }

    fn evaluate(
        &self,
        provider: &mut Provider,
        record: &mut Record,
        active_wat: &str,
        feedback: Option<&Value>,
    ) -> Result<Option<Guest>> {
        let contract = json!({
            "name":self.component.name, "version":self.component.version,
            "operation":self.component.operation, "restrictions":self.component.restrictions,
            "input_type":"byte buffer", "output_type":"u32", "guest_permissions":[],
            "performance_policy":self.component.performance, "candidate_fuel_must_not_exceed_baseline":true,
        });
        let evidence = self.investigate(provider, record, active_wat, &contract, feedback)?;
        self.check_stop()?;
        let proposal: Result<Proposal> = provider.ask(
            Stage::Propose,
            &json!({
                "objective":record.objective, "component":contract, "plan":record.plan,
                "evidence":evidence, "previous_failure":feedback,
            }),
            &mut record.model_calls,
        );
        let candidate = match proposal {
            Ok(proposal) => {
                record.hash = Some(hash(&proposal.wat));
                record.wat = Some(proposal.wat);
                self.live.lock()?.memory.progress(record)?;
                self.check_stop()?;
                self.assess_candidate(record, active_wat)
            }
            Err(error) => {
                record.fail("generation", &error);
                None
            }
        };
        self.live.lock()?.memory.progress(record)?;
        self.check_stop()?;
        let mut review: Review = provider.ask(
            Stage::Review,
            &json!({
                "objective":record.objective, "component":contract, "plan":record.plan,
                "candidate_wat":record.wat, "correctness_cases":record.correctness_cases,
                "failure":record.failure, "benchmark":record.benchmark,
            }),
            &mut record.model_calls,
        )?;
        normalize_review(&mut review)?;
        eprintln!("Revisión del modelo | {}", review.conclusion);
        record.review = Some(review);
        Ok(candidate)
    }

    fn assess_candidate(&self, record: &mut Record, active_wat: &str) -> Option<Guest> {
        let source = record.wat.as_deref().unwrap_or_default();
        let mut candidate = match self.sandbox.load(source) {
            Ok(guest) => guest,
            Err(error) => {
                record.fail("compilation", &error);
                return None;
            }
        };
        match validate(&self.component, &mut candidate, &self.stop) {
            Ok(cases) => record.correctness_cases = cases,
            Err(error) => {
                record.fail("validation", &error);
                return None;
            }
        }
        let measured = self
            .sandbox
            .load(active_wat)
            .and_then(|mut base| benchmark(&self.component, &mut base, &mut candidate, &self.stop));
        match measured {
            Ok(metrics) => {
                if !metrics.qualifies {
                    record.benchmark = Some(metrics);
                    record.fail(
                        "performance",
                        &anyhow::anyhow!(
                            "la carga independiente no superó la política de rendimiento"
                        ),
                    );
                    return None;
                }
                record.benchmark = Some(metrics);
            }
            Err(error) => {
                record.fail("benchmark", &error);
                return None;
            }
        }
        let started = Instant::now();
        let input = &self.component.activation_input;
        let fresh = self.sandbox.load(source).and_then(|mut guest| {
            checked_run(&mut guest, input, (self.component.reference)(input))?;
            Ok(guest)
        });
        match fresh {
            Ok(guest) => {
                record.activation_ms = Some(started.elapsed().as_millis() as u64);
                Some(guest)
            }
            Err(error) => {
                record.fail("activation", &error);
                None
            }
        }
    }

    fn investigate(
        &self,
        provider: &mut Provider,
        record: &mut Record,
        active_wat: &str,
        contract: &Value,
        feedback: Option<&Value>,
    ) -> Result<Map<String, Value>> {
        let mut tools = vec![
            json!({"name":"environment","description":"Technical facts about this host and its permitted guest capabilities."}),
            json!({"name":"baseline","description":"Source of the implementation currently serving the host."}),
            json!({"name":"cases","description":"Summary of independently chosen correctness and performance cases."}),
            json!({"name":"experience","description":"Recent results for this component and host profile."}),
        ];
        tools.extend(
            self.component
                .observations
                .iter()
                .map(|tool| json!({"name":tool.name,"description":tool.description})),
        );
        let mut evidence = Map::new();
        for round in 1..=MAX_INVESTIGATION_ROUNDS {
            self.check_stop()?;
            let available: Vec<_> = tools
                .iter()
                .filter(|tool| {
                    tool["name"]
                        .as_str()
                        .is_some_and(|name| !evidence.contains_key(name))
                })
                .collect();
            let mut plan: Plan = provider.ask(Stage::Plan, &json!({
                "objective":record.objective, "component":contract, "available_observations":available,
                "round":round, "round_limit":MAX_INVESTIGATION_ROUNDS,
                "prior_hypothesis":record.plan.as_ref().map(|plan| &plan.hypothesis),
                "evidence":evidence, "previous_failure":feedback,
            }), &mut record.model_calls)?;
            normalize_plan(&mut plan)?;
            let mut collected = Map::new();
            for name in &plan.observations {
                self.check_stop()?;
                if !evidence.contains_key(name) {
                    let observed = self.observe(name, record.id, active_wat);
                    evidence.insert(name.clone(), observed.clone());
                    collected.insert(name.clone(), observed);
                }
            }
            let ready = plan.ready;
            let still_investigating = !plan.observations.is_empty();
            record.plan = Some(plan.clone());
            record.investigation.push(InvestigationRound {
                plan,
                observations: collected,
            });
            self.live.lock()?.memory.progress(record)?;
            if ready {
                return Ok(evidence);
            }
            if !still_investigating {
                break;
            }
        }
        bail!("el agente no reunió evidencia suficiente para proponer un candidato")
    }

    fn observe(&self, name: &str, current_id: i64, active_wat: &str) -> Value {
        match name {
            "environment" => json!({
                "architecture":self.environment.architecture, "cpu_features":self.environment.cpu_features,
                "os":self.environment.os, "os_version":self.environment.os_version,
                "adapter":self.environment.adapter, "guest_abi":"bytes_to_u32_wasm",
                "cpu_features_are_host_facts":true,
            }),
            "baseline" => json!({"wat":active_wat}),
            "cases" => json!({
                "correctness_cases":self.component.correctness_inputs.len(),
                "performance_sizes":self.component.performance_inputs.iter().map(Vec::len).collect::<Vec<_>>(),
            }),
            "experience" => match self.history(4) {
                Ok(history) => json!(
                    history
                        .into_iter()
                        .filter(|row| row.id != current_id)
                        .map(
                            |row| json!({"outcome":row.outcome,"gain":row.benchmark.map(|b| b.gain),
                        "hypothesis":row.plan.map(|p| p.hypothesis),"reason":row.reason,
                        "failure_phase":row.failure.as_ref().map(|failure| &failure.phase)})
                        )
                        .collect::<Vec<_>>()
                ),
                Err(error) => json!({"error":brief_error(&error)}),
            },
            _ => match self
                .component
                .observations
                .iter()
                .find(|tool| tool.name == name)
            {
                Some(tool) => match (tool.observe)() {
                    Ok(value) if value.to_string().len() <= 1024 => value,
                    Ok(_) => json!({"error":"la observación excedió su límite"}),
                    Err(error) => json!({"error":brief_error(&error)}),
                },
                None => json!({"error":"observación no autorizada"}),
            },
        }
    }

    fn check_stop(&self) -> Result<()> {
        ensure!(!self.stop.load(Ordering::Relaxed), "adaptación detenida");
        Ok(())
    }
}

impl Record {
    fn feedback(&self) -> Value {
        json!({
            "experiment":self.id, "candidate_wat":self.wat, "failure":self.failure,
            "benchmark":self.benchmark, "review":self.review,
        })
    }

    fn fail(&mut self, phase: &str, error: &anyhow::Error) {
        let technical_error = brief_error(error);
        self.failure = Some(Failure {
            phase: phase.into(),
            technical_error: technical_error.clone(),
            counterexample: error.downcast_ref::<Counterexample>().cloned(),
        });
        self.reason = technical_error;
    }
}

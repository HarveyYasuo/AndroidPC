use crate::{
    component::Component,
    experiment::validate,
    memory::{Checkpoint, Maintenance, Memory, now_ms},
    sandbox::{Guest, PAGE, Sandbox},
};
use anyhow::{Result, anyhow, ensure};
use serde::Serialize;
use std::{
    path::Path,
    sync::{
        Arc, Mutex, MutexGuard,
        atomic::{AtomicBool, Ordering},
    },
    time::Instant,
};

#[derive(Clone)]
pub struct LiveComponent(Arc<LiveState>);

struct LiveState {
    component: Arc<Component>,
    profile: String,
    sandbox: Arc<Sandbox>,
    instance: Mutex<InstanceState>,
}

pub(crate) struct InstanceState {
    pub memory: Memory,
    pub checkpoint: Checkpoint,
    pub active: Guest,
}

impl InstanceState {
    pub fn module(&self) -> &str {
        self.checkpoint.active.as_deref().unwrap_or("baseline")
    }

    pub fn source(&self, component: &Component) -> Result<String> {
        self.checkpoint.active.as_deref().map_or_else(
            || Ok(component.baseline.into()),
            |digest| self.memory.artifact(digest),
        )
    }
}

#[derive(Serialize)]
pub struct RunResponse {
    pub value: u32,
    pub module: String,
    pub revision: i64,
    pub recovered: bool,
}

impl LiveComponent {
    pub(crate) fn open(
        path: &Path,
        component: Arc<Component>,
        profile: String,
        sandbox: Arc<Sandbox>,
        stop: &AtomicBool,
    ) -> Result<(Self, usize)> {
        let mut memory = Memory::open(path)?;
        let recovered = memory.recover_interrupted(&profile)?;
        let checkpoint = memory.checkpoint(&profile)?;
        let loaded = load_checked(
            &sandbox,
            &component,
            &memory,
            checkpoint.active.as_deref(),
            stop,
        );
        let (checkpoint, active) = match loaded {
            Ok(guest) => (checkpoint, guest),
            Err(error) if checkpoint.active.is_some() && !stop.load(Ordering::Relaxed) => restore(
                &sandbox,
                &component,
                &mut memory,
                &profile,
                checkpoint,
                "startup_recovery",
                &brief_error(&error),
            )?,
            Err(error) => return Err(error),
        };
        let instance = Mutex::new(InstanceState {
            memory,
            checkpoint,
            active,
        });
        Ok((
            Self(Arc::new(LiveState {
                component,
                profile,
                sandbox,
                instance,
            })),
            recovered,
        ))
    }

    pub(crate) fn lock(&self) -> Result<MutexGuard<'_, InstanceState>> {
        self.0
            .instance
            .lock()
            .map_err(|_| anyhow!("el estado del componente quedó bloqueado por un fallo del host"))
    }

    /// Execute against one revision. If it fails its independent live check, persist and
    /// select the previous validated revision (or the baseline) before responding.
    pub fn run(&self, input: &[u8]) -> Result<RunResponse> {
        ensure!(input.len() <= PAGE, "entrada mayor que una página");
        let expected = (self.0.component.reference)(input);
        let mut state = self.lock()?;
        let value = state.active.run(input);
        let recovered = !matches!(value, Ok((value, _)) if value == expected);
        if recovered {
            ensure!(
                state.checkpoint.active.is_some(),
                "la línea base no superó la comprobación en vivo"
            );
            let reason = match value {
                Ok((value, _)) => format!(
                    "diferencia en vivo para {} bytes, esperado {expected}, recibido {value}",
                    input.len()
                ),
                Err(error) => brief_error(&error),
            };
            self.restore_locked(&mut state, "runtime_recovery", &reason)?;
            ensure!(
                state.active.run(input)?.0 == expected,
                "la versión recuperada no pasó la comprobación en vivo"
            );
        }
        Ok(RunResponse {
            value: expected,
            module: state.module().into(),
            revision: state.checkpoint.revision,
            recovered,
        })
    }

    /// Operator-requested rollback of the active revision, synchronized with all callers.
    pub fn rollback(&self) -> Result<()> {
        let mut state = self.lock()?;
        ensure!(
            state.checkpoint.active.is_some(),
            "la línea base ya está activa"
        );
        self.restore_locked(
            &mut state,
            "rollback",
            "Reversión solicitada por el operador.",
        )
    }

    fn restore_locked(&self, state: &mut InstanceState, action: &str, reason: &str) -> Result<()> {
        let checkpoint = state.checkpoint.clone();
        (state.checkpoint, state.active) = restore(
            &self.0.sandbox,
            &self.0.component,
            &mut state.memory,
            &self.0.profile,
            checkpoint,
            action,
            reason,
        )?;
        Ok(())
    }
}

fn load_checked(
    sandbox: &Sandbox,
    component: &Component,
    memory: &Memory,
    digest: Option<&str>,
    stop: &AtomicBool,
) -> Result<Guest> {
    let source = digest.map(|digest| memory.artifact(digest)).transpose()?;
    let mut guest = sandbox.load(source.as_deref().unwrap_or(component.baseline))?;
    validate(component, &mut guest, stop)?;
    Ok(guest)
}

fn restore(
    sandbox: &Sandbox,
    component: &Component,
    memory: &mut Memory,
    profile: &str,
    checkpoint: Checkpoint,
    action: &str,
    reason: &str,
) -> Result<(Checkpoint, Guest)> {
    let start = Instant::now();
    let stop = AtomicBool::new(false);
    let previous = checkpoint.previous.as_deref().and_then(|digest| {
        load_checked(sandbox, component, memory, Some(digest), &stop)
            .ok()
            .map(|guest| (digest, guest))
    });
    let (selected, guest) = match previous {
        Some((digest, guest)) => (Some(digest.into()), guest),
        None => (None, load_checked(sandbox, component, memory, None, &stop)?),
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

pub(crate) fn brief_error(error: &anyhow::Error) -> String {
    format!("{error:#}")
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .take(480)
        .collect()
}

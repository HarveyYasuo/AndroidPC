//! Trusted host registration. Model outputs cannot define contracts or grant themselves capabilities.
use crate::{memory::hash, sandbox::PAGE};
use anyhow::{Result, ensure};
use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;

/// An observation the operator allows the agent to request. The host owns the implementation.
/// Only synthetic or explicitly shareable data should be returned to a remote model.
pub struct ObservationTool {
    pub name: &'static str,
    pub description: &'static str,
    pub observe: Box<dyn Fn() -> Result<Value> + Send + Sync>,
}

/// The host's independent acceptance policy. The agent cannot change these values.
#[derive(Clone, Copy, Serialize)]
pub struct PerformancePolicy {
    pub minimum_gain: f64,
    pub minimum_paired_wins: usize,
}

/// A versioned, stateless operation over a bounded byte buffer that produces a u32.
/// The host calls the active implementation and can revert through Core's live handle.
pub struct Component {
    pub name: &'static str,
    pub version: u16,
    pub operation: &'static str,
    pub restrictions: &'static str,
    pub default_goal: &'static str,
    pub baseline: &'static str,
    pub reference: fn(&[u8]) -> u32,
    /// Synthetic cases are required if failures may be submitted to a remote provider.
    pub correctness_inputs: Vec<Vec<u8>>,
    pub performance_inputs: Vec<Vec<u8>>,
    pub activation_input: Vec<u8>,
    pub performance: PerformancePolicy,
    pub observations: Vec<ObservationTool>,
    /// Keep the pre-registration state key when migrating an existing deployment.
    /// New registrations should set this to false.
    pub legacy_state: bool,
}

impl Component {
    pub fn validate(&self) -> Result<()> {
        ensure!(
            !self.name.is_empty() && self.version > 0,
            "identidad de componente inválida"
        );
        ensure!(
            !self.correctness_inputs.is_empty() && !self.performance_inputs.is_empty(),
            "el componente requiere casos independientes y cargas de rendimiento"
        );
        ensure!(
            self.correctness_inputs
                .iter()
                .chain(&self.performance_inputs)
                .chain([&self.activation_input])
                .all(|input| input.len() <= PAGE),
            "una entrada registrada supera la memoria del invitado"
        );
        ensure!(
            (0.0..1.0).contains(&self.performance.minimum_gain)
                && (1..=9).contains(&self.performance.minimum_paired_wins),
            "política de rendimiento inválida"
        );
        let mut names = HashSet::from(["environment", "baseline", "cases", "experience"]);
        ensure!(
            self.observations.len() <= 12
                && self.observations.iter().all(|tool| {
                    !tool.name.is_empty()
                        && tool.name.len() <= 32
                        && tool
                            .name
                            .bytes()
                            .all(|ch| ch.is_ascii_lowercase() || ch == b'_')
                        && !tool.description.is_empty()
                        && tool.description.len() <= 256
                        && names.insert(tool.name)
                }),
            "herramienta de observación inválida o duplicada"
        );
        Ok(())
    }

    pub(crate) fn state_profile(&self, host_profile: &str) -> String {
        if self.legacy_state {
            host_profile.to_owned()
        } else {
            hash(&format!("{host_profile}|{}|{}", self.name, self.version))
        }
    }
}

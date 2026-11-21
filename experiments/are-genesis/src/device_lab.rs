//! Boundary for batch allocation. The Cloud planner sees only probe leases and evidence.
use anyhow::Result;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Target {
    pub model: String,
    pub api: String,
    pub locale: String,
    pub orientation: String,
}

#[derive(Debug, Serialize)]
pub(crate) struct Device {
    pub model: String,
    pub name: String,
    pub physical: bool,
    pub abis: Vec<String>,
    pub versions: Vec<String>,
    pub available_versions: Vec<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum RunState {
    Queued,
    Running,
    Complete,
    Timeout,
    InfrastructureFailure,
    TestFailure,
    Cancelled,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct Run {
    pub id: String,
    pub state: RunState,
    pub artifacts: Vec<String>,
    pub log_sha256: Option<String>,
    pub qa_state: Option<String>,
    pub qa_session: Option<String>,
    #[serde(default)]
    pub run_duration_ms: Option<u64>,
    #[serde(default)]
    pub device_usage_ms: Option<u64>,
}

pub(crate) trait DeviceLab {
    type Plan;
    fn catalog(&self, project: &str) -> Result<Vec<Device>>;
    fn submit(
        &self,
        plan: &Self::Plan,
        session: &str,
        device_token: &str,
        allow_prepare: bool,
    ) -> Result<String>;
    fn inspect(&self, plan: &Self::Plan, session: &str, run: &str, collect: bool) -> Result<Run>;
}

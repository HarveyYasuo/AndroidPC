//! A negative diagnostic can guide probe selection. It never grants a positive capability.
use crate::{
    gpu_agent::{Action, Driver, Observation, Probe},
    memory::hash,
};
use clap::ValueEnum;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(crate) const VALIDITY_MS: u64 = 24 * 60 * 60 * 1_000;
const IDENTITY: &[&str] = &[
    "abi",
    "vendor_id",
    "device_id",
    "api",
    "api_vulkan",
    "kernel",
];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize, ValueEnum)]
#[serde(rename_all = "snake_case")]
pub enum Mode {
    Off,
    Advisory,
    #[default]
    Verified,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct Reuse {
    pub id: String,
    pub source_session: String,
    pub observed_ms: u64,
    pub valid_until_ms: u64,
    pub scope_sha256: String,
}

#[derive(Default)]
pub(crate) struct Guidance {
    pub histories: Vec<Value>,
    pub option: Option<Reuse>,
    pub comparisons: Vec<Value>,
    // A newer positive result under the same scope blocks older conflicting negatives.
    latest_equivalent_ms: Option<u64>,
    transfer: Vec<(usize, Value)>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Decision {
    pub hypothesis: String,
    pub action: Option<Action>,
    #[serde(default)]
    pub reuse_id: Option<String>,
    #[serde(default)]
    pub repeat_reason: Option<RepeatReason>,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum RepeatReason {
    ConfirmDefaultAsIndependentObjective,
}

pub(crate) fn default_probe() -> Action {
    Action::new(Probe::GuestVulkan, Driver::Default)
}

pub(crate) fn has_alternative(choices: &[Action]) -> bool {
    choices.iter().any(|action| {
        action.driver != Driver::Default
            && matches!(
                action.probe,
                Probe::IcdDependencies
                    | Probe::GuestVulkan
                    | Probe::VulkanPresent
                    | Probe::DxvkPresent
            )
    })
}

fn native(observations: &[Observation]) -> Option<&Value> {
    observations
        .iter()
        .find(|o| o.action.probe == Probe::AndroidVulkan && o.evidence["outcome"] == "passed")
        .map(|o| &o.evidence)
}

fn inventory(observations: &[Observation]) -> Option<&Value> {
    observations
        .iter()
        .rev()
        .find(|o| {
            matches!(
                o.action.probe,
                Probe::ProotInventory | Probe::PrepareRuntime
            )
        })
        .map(|o| &o.evidence)
}

pub(crate) fn scope(observations: &[Observation]) -> Option<String> {
    let host = native(observations)?;
    let runtime = inventory(observations)?;
    if runtime["outcome"] != "passed" || runtime["components"]["ready"] != true {
        return None;
    }
    let fields = [
        "inventory",
        "proot_version",
        "rootfs_version",
        "default_vulkan_sha256",
    ]
    .map(|key| &runtime[key]);
    if fields.iter().any(|v| v.as_str().is_none_or(str::is_empty))
        || IDENTITY.iter().any(|k| host[*k].is_null())
    {
        return None;
    }
    let host_digest = host["host_graphics_sha256"].as_str()?;
    Some(hash(
        &json!([
            "are-default-vulkan-v1",
            IDENTITY.iter().map(|k| &host[*k]).collect::<Vec<_>>(),
            host_digest,
            fields
        ])
        .to_string(),
    ))
}

pub(crate) struct Prior<'a> {
    pub id: &'a str,
    pub observations: &'a [Observation],
    pub observed_ms: &'a [u64],
    pub local_adb: bool,
}

impl Guidance {
    pub(crate) fn finish(&mut self) {
        self.transfer
            .sort_by_key(|(score, _)| std::cmp::Reverse(*score));
        let room = 2usize.saturating_sub(self.histories.len());
        self.histories
            .extend(self.transfer.drain(..).take(room).map(|(_, entry)| entry));
    }

    pub(crate) fn consider(
        &mut self,
        mode: Mode,
        current: &[Observation],
        prior: Prior<'_>,
        clock: u64,
    ) {
        if mode == Mode::Off {
            return;
        }
        let (Some(host), Some(prior_host)) = (native(current), native(prior.observations)) else {
            return;
        };
        if ["abi", "vendor_id", "device_id", "api_vulkan"]
            .iter()
            .any(|k| host[*k].is_null() || host[*k] != prior_host[*k])
        {
            self.consider_transfer(host, prior_host, current, &prior);
            return;
        }
        let same_hardware = IDENTITY
            .iter()
            .all(|k| !host[*k].is_null() && host[*k] == prior_host[*k]);
        let current_scope = scope(current);
        let prior_scope = scope(prior.observations);
        let comparison = match (current_scope.as_ref(), prior_scope.as_ref()) {
            (Some(a), Some(b)) if a == b => "equivalent",
            (Some(_), Some(_)) => "changed",
            _ => "unmeasured",
        };
        let prior_runtime = inventory(prior.observations);
        self.comparisons.push(
            json!({"source_session":prior.id,"scope":comparison,"same_hardware":same_hardware}),
        );
        let outcomes: Vec<_> = prior
            .observations
            .iter()
            .enumerate()
            .rev()
            .filter(|(_, o)| {
                matches!(
                    o.action.probe,
                    Probe::ProotInventory
                        | Probe::GuestVulkan
                        | Probe::IcdDependencies
                        | Probe::VulkanPresent
                        | Probe::DxvkPresent
                )
            })
            .take(4)
            .map(|(i, o)| {
                json!({"observation":i,"operation":o.action,"outcome":o.evidence["outcome"],
                "cause":o.evidence.get("failure_kind"),"artifact":o.evidence.get("artifact"),
                "physical_identity_matches":o.evidence.get("physical_identity_matches"),
                "observed_ms":prior.observed_ms.get(i)})
            })
            .collect();
        if !outcomes.is_empty() && self.histories.len() < 2 {
            self.histories.push(json!({"source_session":prior.id,"same_hardware":same_hardware,"scope":comparison,
                "evidence_type":"historical_observations","runtime_versions":prior_runtime.map(|v|
                    json!([&v["proot_version"], &v["rootfs_version"], &v["box64_version"], &v["wine_version"], &v["dxvk_version"]])),
                "outcomes":outcomes,"requires_fresh_positive_verification":true}));
        }
        if mode != Mode::Verified || !prior.local_adb || comparison != "equivalent" {
            return;
        }
        let Some((index, receipt)) = prior
            .observations
            .iter()
            .enumerate()
            .rev()
            .find(|(_, o)| o.action == default_probe())
        else {
            return;
        };
        let Some(&observed_ms) = prior.observed_ms.get(index) else {
            return;
        };
        let valid_until_ms = observed_ms.saturating_add(VALIDITY_MS);
        if observed_ms == 0
            || observed_ms > clock
            || clock >= valid_until_ms
            || self
                .latest_equivalent_ms
                .is_some_and(|latest| latest >= observed_ms)
            || !prior_runtime.is_some_and(|value| {
                receipt.evidence["default_vulkan_sha256"].is_string()
                    && receipt.evidence["default_vulkan_sha256"] == value["default_vulkan_sha256"]
            })
        {
            return;
        }
        self.latest_equivalent_ms = Some(observed_ms);
        self.option = None;
        if receipt.evidence["outcome"] != "failed"
            || receipt.evidence["failure_kind"] != "no_physical_device"
        {
            return;
        }
        let scope_sha256 = current_scope.expect("an equivalent comparison has a scope");
        self.option = Some(Reuse {
            id: hash(&format!(
                "{}:{index}:{observed_ms}:{scope_sha256}",
                prior.id
            ))[..16]
                .into(),
            source_session: prior.id.into(),
            observed_ms,
            valid_until_ms,
            scope_sha256,
        });
    }

    fn consider_transfer(
        &mut self,
        host: &Value,
        prior_host: &Value,
        current: &[Observation],
        prior: &Prior<'_>,
    ) {
        if !same_field(host, prior_host, "abi") {
            return;
        }
        let (Some(runtime), Some(other)) = (inventory(current), inventory(prior.observations))
        else {
            return;
        };
        let runtime_fields = [
            "rootfs_version",
            "proot_version",
            "box64_version",
            "wine_version",
            "dxvk_version",
        ];
        let mut shared: Vec<_> = runtime_fields
            .into_iter()
            .filter(|key| same_field(runtime, other, key))
            .collect();
        let inventory_tokens = |item: &Value| {
            item["inventory"]
                .as_str()
                .unwrap_or_default()
                .split_whitespace()
                .filter(|token| {
                    token.starts_with("glibc=")
                        || token.ends_with("=yes")
                        || *token == "drm_render=visible"
                })
                .map(str::to_owned)
                .collect::<Vec<_>>()
        };
        let old_tokens = inventory_tokens(other);
        let interface: Vec<_> = inventory_tokens(runtime)
            .into_iter()
            .filter(|token| old_tokens.contains(token))
            .collect();
        if same_field(host, prior_host, "kernel") {
            shared.push("kernel");
        }
        let current_extensions = advertised_extensions(host, current);
        let prior_extensions = advertised_extensions(prior_host, prior.observations);
        let extensions: Vec<_> = current_extensions
            .as_array()
            .into_iter()
            .flatten()
            .filter(|ext| {
                prior_extensions
                    .as_array()
                    .is_some_and(|old| old.contains(ext))
            })
            .take(6)
            .cloned()
            .collect();
        let score = shared.len() + interface.len();
        if score == 0 {
            return;
        }
        let findings: Vec<_> = prior.observations.iter().rev()
            .filter(|o| matches!(o.action.probe, Probe::GuestVulkan | Probe::IcdDependencies | Probe::VulkanPresent | Probe::DxvkPresent | Probe::Box64Wine))
            .take(3)
            .map(|o| json!({"stage":o.action.probe,"outcome":o.evidence["outcome"],
                "failure_kind":o.evidence["failure_kind"],"failure_stage":o.evidence["failure_stage"]}))
            .collect();
        if findings.is_empty() {
            return;
        }
        self.comparisons.push(json!({"source_session":prior.id,"scope":"cross_profile","same_hardware":false,"score":score}));
        self.transfer.push((score, json!({"source_session":prior.id,"same_hardware":false,
            "evidence_type":"cross_profile_hypotheses_only","shared_technical_fields":shared,"shared_inventory":interface,
            "shared_vulkan_extensions":extensions,"findings":findings,"requires_fresh_positive_verification":true})));
    }
}

fn same_field(current: &Value, previous: &Value, key: &str) -> bool {
    !current[key].is_null() && current[key] == previous[key]
}

fn advertised_extensions<'a>(host: &'a Value, observations: &'a [Observation]) -> &'a Value {
    observations
        .iter()
        .rev()
        .find(|o| {
            o.action.probe == Probe::GuestVulkan
                && o.evidence["physical_identity_matches"] == true
                && o.evidence["advertised_extensions"].is_array()
        })
        .map_or(
            &host["advertised_extensions"],
            |o| &o.evidence["advertised_extensions"],
        )
}

pub(crate) fn authorize(
    decision: &Decision,
    choices: &[Action],
    option: Option<&Reuse>,
) -> Result<Option<Reuse>, &'static str> {
    if decision
        .action
        .is_some_and(|action| !choices.contains(&action))
    {
        return Err("action_not_authorized");
    }
    if let Some(id) = &decision.reuse_id {
        let Some(option) = option.filter(|entry| &entry.id == id) else {
            return Err("reuse_unverified");
        };
        if !decision
            .action
            .is_some_and(|action| has_alternative(&[action]))
        {
            return Err("reuse_requires_fresh_alternative");
        }
        return Ok(Some(option.clone()));
    }
    if option.is_some()
        && decision.action == Some(default_probe())
        && has_alternative(choices)
        && (decision.repeat_reason.is_none() || decision.hypothesis.trim().chars().count() < 20)
    {
        return Err("repeat_requires_reason");
    }
    Ok(None)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(host: &str, runtime: &str, measured: bool) -> Vec<Observation> {
        let host_digest = measured.then(|| host.repeat(64));
        let runtime_digest = measured.then(|| runtime.repeat(64));
        vec![
            Observation {
                action: Action::new(Probe::AndroidVulkan, Driver::Default),
                evidence: json!({"outcome":"passed","abi":"arm64-v8a","api":34,"api_vulkan":"1.1.213","device_id":111,"vendor_id":5045,"kernel":"4.14.194","host_graphics_sha256":host_digest}),
            },
            Observation {
                action: Action::new(Probe::ProotInventory, Driver::Default),
                evidence: json!({"outcome":"passed","components":{"ready":true},"inventory":"mali0_test_rw=yes glibc=2.39","proot_version":"5.1.107.89","rootfs_version":"24.04.4-p2","default_vulkan_sha256":runtime_digest}),
            },
            Observation {
                action: default_probe(),
                evidence: json!({"outcome":"failed","failure_kind":"no_physical_device","default_vulkan_sha256":runtime_digest}),
            },
        ]
    }

    #[test]
    fn only_fresh_equivalent_local_evidence_can_defer_the_same_negative_probe() {
        let tested = sample("a", "b", true);
        let current = &tested[..2];
        let adjudicate = |prior: &[Observation], times: &[u64], mode, trusted| {
            let mut guidance = Guidance::default();
            guidance.consider(
                mode,
                current,
                Prior {
                    id: "source",
                    observations: prior,
                    observed_ms: times,
                    local_adb: trusted,
                },
                VALIDITY_MS + 500,
            );
            guidance
        };
        let fresh = [VALIDITY_MS, VALIDITY_MS, VALIDITY_MS];
        assert!(
            adjudicate(&tested, &fresh, Mode::Off, true)
                .histories
                .is_empty()
        );
        let advisory = adjudicate(&tested, &fresh, Mode::Advisory, true);
        assert_eq!(advisory.histories.len(), 1);
        assert!(advisory.option.is_none());
        let verified = adjudicate(&tested, &fresh, Mode::Verified, true)
            .option
            .unwrap();
        assert_eq!(verified.source_session, "source");
        for (source, timestamps, trusted) in [
            (sample("a", "b", false), fresh, true),
            (sample("c", "b", true), fresh, true),
            (sample("a", "c", true), fresh, true),
            (sample("a", "b", true), [200; 3], true),
            (sample("a", "b", true), fresh, false),
        ] {
            assert!(
                adjudicate(&source, &timestamps, Mode::Verified, trusted)
                    .option
                    .is_none()
            );
        }
        let mut mismatched_receipt = sample("a", "b", true);
        mismatched_receipt[2].evidence["default_vulkan_sha256"] = json!("c".repeat(64));
        assert!(
            adjudicate(&mismatched_receipt, &fresh, Mode::Verified, true)
                .option
                .is_none()
        );
        let mut positive = sample("a", "b", true);
        positive[2].evidence["outcome"] = json!("passed");
        let mut conflicting = adjudicate(&positive, &fresh, Mode::Verified, true);
        conflicting.consider(
            Mode::Verified,
            current,
            Prior {
                id: "older",
                observations: &tested,
                observed_ms: &[VALIDITY_MS - 1; 3],
                local_adb: true,
            },
            VALIDITY_MS + 500,
        );
        assert!(conflicting.option.is_none());
    }

    #[test]
    fn a_different_gpu_shares_diagnostics_without_inheriting_a_driver_or_waiver() {
        let prior = sample("a", "b", true);
        let mut current = sample("c", "d", true);
        current[0].evidence["device_id"] = json!(222);
        current[0].evidence["vendor_id"] = json!(20803);
        current[0].evidence["api_vulkan"] = json!("1.3.11");
        for mode in [Mode::Off, Mode::Advisory, Mode::Verified] {
            let mut guidance = Guidance::default();
            guidance.consider(
                mode,
                &current[..2],
                Prior {
                    id: "prior",
                    observations: &prior,
                    observed_ms: &[1; 3],
                    local_adb: true,
                },
                10,
            );
            guidance.finish();
            assert!(guidance.option.is_none());
            if mode == Mode::Off {
                assert!(guidance.histories.is_empty());
            } else {
                let hint = &guidance.histories[0];
                assert_eq!(hint["evidence_type"], "cross_profile_hypotheses_only");
                assert_eq!(hint["findings"][0]["failure_kind"], "no_physical_device");
                assert!(hint["findings"][0].get("operation").is_none());
                assert!(hint["findings"][0].get("artifact").is_none());
            }
        }
    }

    #[test]
    fn the_model_must_request_valid_reuse_or_explain_repeating_a_known_failure() {
        let alternative = Action::new(Probe::GuestVulkan, Driver::PanvkKbase);
        let choices = [default_probe(), alternative];
        let option = Reuse {
            id: "negative".into(),
            source_session: "source".into(),
            observed_ms: 10,
            valid_until_ms: 20,
            scope_sha256: "scope".into(),
        };
        let mut answer = Decision {
            hypothesis: "Confirm the known result for the operator's explicit objective".into(),
            action: Some(default_probe()),
            reuse_id: None,
            repeat_reason: None,
        };
        assert_eq!(
            authorize(&answer, &choices, Some(&option)).err(),
            Some("repeat_requires_reason")
        );
        answer.repeat_reason = Some(RepeatReason::ConfirmDefaultAsIndependentObjective);
        assert!(
            authorize(&answer, &choices, Some(&option))
                .unwrap()
                .is_none()
        );
        answer.reuse_id = Some("negative".into());
        assert_eq!(
            authorize(&answer, &choices, Some(&option)).err(),
            Some("reuse_requires_fresh_alternative")
        );
        answer.action = Some(alternative);
        assert_eq!(
            authorize(&answer, &choices, None).err(),
            Some("reuse_unverified")
        );
        assert!(
            authorize(&answer, &choices, Some(&option))
                .unwrap()
                .is_some()
        );
        let state = sample("a", "b", true);
        assert!(
            !crate::gpu_agent::allowed_actions(
                &state[..2],
                &[Driver::PanvkKbase],
                std::time::Duration::from_secs(500)
            )
            .iter()
            .any(|action| matches!(action.probe, Probe::VulkanPresent | Probe::DxvkPresent))
        );
    }
}

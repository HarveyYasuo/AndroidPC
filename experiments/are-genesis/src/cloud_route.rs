//! Cloud's explicit end-to-end objective. Positive gates use only the active evidence epoch.
use crate::gpu_agent::{Action, Driver, Observation, Probe, confirms_presentation};
use clap::Args;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Args, Default)]
pub struct Options {
    /// Require a live Vulkan → Box64/Wine → DXVK/D3D11 → Xvfb evidence chain.
    #[arg(long)]
    pub d3d11: bool,
    #[arg(long, default_value_t = 8, value_parser = clap::value_parser!(u8).range(5..=8))]
    pub experiment_limit: u8,
    #[arg(long, default_value_t = 5_400, value_parser = clap::value_parser!(u64).range(2_048..=8_000))]
    pub request_token_limit: u64,
    #[arg(long, default_value_t = 3_000, value_parser = clap::value_parser!(u64).range(1_500..=6_000))]
    pub review_reserve: u64,
}

#[derive(Serialize, Deserialize)]
pub(crate) struct Route {
    pub experiment_limit: u8,
    pub request_token_limit: u64,
    pub review_reserve: u64,
    pub fresh_from: usize,
    pub proof_observation: Option<usize>,
    pub stop_reason: Option<String>,
    pub review_pending: bool,
    pub review: Option<Review>,
    #[serde(default)]
    pub resume_after_ms: u64,
}

impl Route {
    pub(crate) fn new(options: Options) -> Self {
        Self {
            experiment_limit: options.experiment_limit,
            request_token_limit: options.request_token_limit,
            review_reserve: options.review_reserve,
            fresh_from: 0,
            proof_observation: None,
            stop_reason: None,
            review_pending: false,
            review: None,
            resume_after_ms: 0,
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Review {
    pub conclusion: String,
    pub next_hypothesis: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Choice {
    choice: Option<usize>,
    hypothesis: String,
    #[serde(default)]
    reuse_id: Option<String>,
    #[serde(default)]
    repeat_reason: Option<crate::cloud_learning::RepeatReason>,
}

#[derive(Debug)]
pub(crate) struct UnlistedChoice;
impl std::fmt::Display for UnlistedChoice {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("route_choice_not_offered")
    }
}
impl std::error::Error for UnlistedChoice {}

impl Choice {
    pub(crate) fn resolve(
        self,
        available: &[Action],
    ) -> Result<crate::cloud_learning::Decision, UnlistedChoice> {
        let action = match self.choice {
            Some(index) => Some(
                *index
                    .checked_sub(1)
                    .and_then(|index| available.get(index))
                    .ok_or(UnlistedChoice)?,
            ),
            None => None,
        };
        Ok(crate::cloud_learning::Decision {
            action,
            hypothesis: self.hypothesis,
            reuse_id: self.reuse_id,
            repeat_reason: self.repeat_reason,
        })
    }
}

pub(crate) fn requirements(observed: &[Observation], proof: bool) -> Value {
    let native = observed.iter().any(|entry| {
        entry.action.probe == Probe::AndroidVulkan && entry.evidence["outcome"] == "passed"
    });
    let runtime = runtime_checked(observed);
    let wine = box64_wine_checked(observed);
    let guest_drivers: Vec<_> = [Driver::Default, Driver::PanvkKbase, Driver::DdTurnip]
        .into_iter()
        .filter(|driver| guest(observed, *driver).is_some())
        .collect();
    let mut missing = Vec::new();
    if !native {
        missing.push("android_vulkan");
    }
    if !runtime {
        missing.push("proot_inventory");
    }
    if guest_drivers.is_empty() {
        missing.push("guest_vulkan");
    }
    if !wine {
        missing.push("box64_wine");
    }
    json!({"current_epoch_only":true,"native":native,"proot_ready":runtime,"physical_guest_drivers":guest_drivers,
        "box64_and_wine":wine,"dxvk_missing_prerequisites":missing,"d3d11_xvfb_proof":proof})
}

fn runtime_checked(observed: &[Observation]) -> bool {
    observed
        .iter()
        .rev()
        .find(|entry| {
            matches!(
                entry.action.probe,
                Probe::ProotInventory | Probe::PrepareRuntime
            )
        })
        .is_some_and(|entry| {
            entry.evidence["outcome"] == "passed" && entry.evidence["components"]["ready"] == true
        })
}

fn box64_wine_checked(observed: &[Observation]) -> bool {
    observed
        .iter()
        .rev()
        .find(|entry| entry.action.probe == Probe::Box64Wine)
        .is_some_and(|entry| {
            entry.evidence["outcome"] == "passed"
                && entry.evidence["box64_verified"] == true
                && entry.evidence["wine_verified"] == true
        })
}

fn guest(observed: &[Observation], driver: Driver) -> Option<&Value> {
    observed
        .iter()
        .rfind(|entry| entry.action == Action::new(Probe::GuestVulkan, driver))
        .map(|entry| &entry.evidence)
        .filter(|entry| {
            entry["outcome"] == "passed"
                && entry["physical_identity_matches"] == true
                && (driver == Driver::Default
                    || entry["artifact"].is_string() && entry["icd_dependencies_verified"] == true)
        })
}

pub(crate) fn constrain(choices: &mut Vec<Action>, observed: &[Observation]) {
    choices.retain(|action| match action.probe {
        Probe::DxvkPresent => {
            runtime_checked(observed)
                && box64_wine_checked(observed)
                && guest(observed, action.driver).is_some()
                && observed
                    .iter()
                    .rev()
                    .find(|entry| {
                        entry.action.probe == Probe::DxvkPresent
                            && entry.action.driver == action.driver
                    })
                    .is_none_or(|entry| {
                        entry.action.immediate != action.immediate
                            && entry.evidence["outcome"] == "failed"
                            && entry.evidence["wineboot_confirmed"] == true
                            && matches!(
                                entry.evidence["failure_stage"].as_str(),
                                Some("present" | "xvfb")
                            )
                    })
        }
        Probe::VulkanPresent => {
            guest(observed, action.driver).is_some()
                && observed.iter().any(|entry| {
                    entry.action.probe == Probe::DxvkPresent
                        && entry.action.driver == action.driver
                        && entry.evidence["outcome"] == "failed"
                        && matches!(
                            entry.evidence["failure_stage"].as_str(),
                            Some("present" | "xvfb")
                        )
                })
        }
        Probe::IcdDependencies => guest(observed, action.driver)
            .is_none_or(|entry| entry["icd_dependencies_verified"] != true),
        _ => true,
    });
}

pub(crate) fn confirms(observed: &[Observation], action: Action, evidence: &Value) -> bool {
    if !confirms_presentation(action, evidence) || evidence["probe_exit"] != 0 {
        return false;
    }
    d3d11_confirmed(observed, action, evidence)
}

pub(crate) fn d3d11_confirmed(observed: &[Observation], action: Action, evidence: &Value) -> bool {
    if action.probe != Probe::DxvkPresent
        || !matches!(evidence["outcome"].as_str(), Some("passed" | "failed"))
        || evidence["physical_identity_matches"] != true
        || evidence["wineboot_confirmed"] != true
        || evidence["dxvk_adapter_confirmed"] != true
        || evidence["d3d11_readback_confirmed"] != true
        || evidence["dxvk_observed_version"]
            .as_str()
            .is_none_or(str::is_empty)
        || evidence["dxvk_version"] != evidence["dxvk_observed_version"]
        || !runtime_checked(observed)
        || !box64_wine_checked(observed)
    {
        return false;
    }
    guest(observed, action.driver).is_some_and(|previous| {
        ["vendor_id", "device_id"]
            .iter()
            .all(|key| previous[*key].is_u64() && previous[*key] == evidence[*key])
            && (action.driver == Driver::Default
                || evidence["artifact"] == previous["artifact"]
                    && evidence["icd_dependencies_verified"] == true)
    })
}

pub(crate) fn facts(observations: &[Observation]) -> Vec<Value> {
    observations
        .iter()
        .rev()
        .take(9)
        .map(|entry| {
            let evidence = &entry.evidence;
            let keys = [
                "outcome",
                "failure_kind",
                "failure_stage",
                "probe_exit",
                "wineboot_exit",
                "physical_identity_matches",
                "icd_dependencies_verified",
                "box64_verified",
                "wine_verified",
                "wineboot_confirmed",
                "dxvk_adapter_confirmed",
                "dxvk_observed_version",
                "d3d11_readback_confirmed",
                "present_count",
                "xvfb_colors_confirmed",
                "frame_changed",
                "driver_id",
                "driver_version",
            ];
            let mut fact = serde_json::Map::new();
            for key in keys {
                if let Some(value) = evidence.get(key) {
                    fact.insert(key.into(), value.clone());
                }
            }
            if entry.action.probe == Probe::AndroidVulkan {
                for key in ["abi", "api_vulkan", "vendor_id", "device_id"] {
                    if let Some(value) = evidence.get(key) {
                        fact.insert(key.into(), value.clone());
                    }
                }
            }
            if matches!(
                entry.action.probe,
                Probe::ProotInventory | Probe::PrepareRuntime
            ) {
                fact.insert("ready".into(), evidence["components"]["ready"].clone());
                if let Some(inventory) = evidence["inventory"].as_str() {
                    fact.insert("kernel_and_libc".into(), json!(inventory));
                }
                for key in [
                    "rootfs_version",
                    "proot_version",
                    "box64_version",
                    "wine_version",
                    "dxvk_version",
                ] {
                    if let Some(value) = evidence.get(key) {
                        fact.insert(key.into(), value.clone());
                    }
                }
            }
            json!({"action":entry.action,"evidence":fact})
        })
        .rev()
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Vec<Observation> {
        vec![
            Observation {
                action: Action::new(Probe::ProotInventory, Driver::Default),
                evidence: json!({"outcome":"passed","components":{"ready":true}}),
            },
            Observation {
                action: Action::new(Probe::Box64Wine, Driver::Default),
                evidence: json!({"outcome":"passed","box64_verified":true,"wine_verified":true}),
            },
            Observation {
                action: Action::new(Probe::GuestVulkan, Driver::PanvkKbase),
                evidence: json!({"outcome":"passed","physical_identity_matches":true,"icd_dependencies_verified":true,"vendor_id":5045,"device_id":1,"artifact":"a".repeat(64)}),
            },
        ]
    }

    #[test]
    fn regression_explains_the_missing_wine_gate_and_limits_choices_to_the_live_menu() {
        let mut current = sample();
        current.remove(1);
        current.insert(
            0,
            Observation {
                action: Action::new(Probe::AndroidVulkan, Driver::Default),
                evidence: json!({"outcome":"passed"}),
            },
        );
        let dxvk = Action::new(Probe::DxvkPresent, Driver::PanvkKbase);
        let wine = Action::new(Probe::Box64Wine, Driver::Default);
        let mut menu = vec![
            dxvk,
            wine,
            Action::new(Probe::IcdDependencies, Driver::PanvkKbase),
            Action::new(Probe::VulkanPresent, Driver::PanvkKbase),
        ];
        constrain(&mut menu, &current);
        assert_eq!(menu, vec![wine]);
        assert_eq!(
            requirements(&current, false)["dxvk_missing_prerequisites"],
            json!(["box64_wine"])
        );
        let invalid: Choice =
            serde_json::from_value(json!({"choice":2,"hypothesis":"Previous report passed DXVK"}))
                .unwrap();
        assert!(invalid.resolve(&menu).is_err());
        let valid: Choice = serde_json::from_value(
            json!({"choice":1,"hypothesis":"Check the current Box64/Wine gate"}),
        )
        .unwrap();
        assert_eq!(valid.resolve(&menu).unwrap().action, Some(wine));
        current.push(sample().remove(1));
        let mut choices = vec![dxvk];
        constrain(&mut choices, &current);
        assert_eq!(choices, vec![dxvk]);
    }

    #[test]
    fn no_full_proof_from_historical_or_partial_evidence() {
        let observed = sample();
        let action = Action::new(Probe::DxvkPresent, Driver::PanvkKbase);
        let proof = json!({"outcome":"passed","physical_identity_matches":true,"icd_dependencies_verified":true,"vendor_id":5045,"device_id":1,"artifact":"a".repeat(64),
          "wineboot_confirmed":true,"dxvk_adapter_confirmed":true,"probe_exit":0,"dxvk_version":"3.0.2","dxvk_observed_version":"3.0.2","d3d11_readback_confirmed":true,"present_count":16,"xvfb_colors_confirmed":true});
        assert!(confirms(&observed, action, &proof));
        assert!(!confirms(&[], action, &proof));
        for (field, fail) in [
            ("wineboot_confirmed", json!(false)),
            ("dxvk_adapter_confirmed", json!(false)),
            ("d3d11_readback_confirmed", json!(false)),
            ("present_count", json!(15)),
            ("xvfb_colors_confirmed", json!(false)),
            ("artifact", json!("b".repeat(64))),
            ("dxvk_observed_version", json!("3.0.1")),
        ] {
            let mut mismatch = proof.clone();
            mismatch[field] = fail;
            assert!(!confirms(&observed, action, &mismatch), "{field}");
        }
        for (index, stage) in [(1, "box64"), (1, "wine"), (2, "icd_dependencies")] {
            let mut missing = sample();
            missing[index].evidence["outcome"] = json!("failed");
            missing[index].evidence["failure_stage"] = json!(stage);
            let mut allowed = vec![action];
            constrain(&mut allowed, &missing);
            assert!(allowed.is_empty(), "{stage}");
        }
    }

    #[test]
    fn only_a_presentation_failure_can_authorize_a_different_present_configuration() {
        let prior = Action::new(Probe::DxvkPresent, Driver::PanvkKbase);
        let alternative = Action {
            immediate: true,
            ..prior
        };
        for stage in ["dxvk", "wineboot", "d3d11_readback", "present", "xvfb"] {
            let mut observed = sample();
            observed.push(Observation{action:prior,evidence:json!({"outcome":"failed","failure_stage":stage,"wineboot_confirmed":stage!="wineboot"})});
            let mut available = vec![prior, alternative];
            constrain(&mut available, &observed);
            assert_eq!(
                available,
                if matches!(stage, "present" | "xvfb") {
                    vec![alternative]
                } else {
                    vec![]
                },
                "{stage}"
            );
        }
    }
}

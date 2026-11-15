//! 0.7.0 conservative proposal from fresh, authorized Steam PICS metadata.
//! Selection never authorizes transfer, installation, or DRM bypass.
//! Steam PICS metadata does NOT prove dependency closure or game compatibility.

use crate::depot::DepotInfo;
use serde::Serialize;

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DepotProposal {
    pub status: &'static str,
    pub app_id: u32,
    pub target: &'static str,
    pub language: &'static str,
    pub candidate_depot_ids: Vec<u32>,
    pub excluded_depot_ids: Vec<u32>,
    pub requires_manual_review: bool,
    pub note: &'static str,
}

pub fn suggest(
    app_id: u32,
    depots: &[DepotInfo],
    truncated: bool,
    language: &str,
) -> DepotProposal {
    let language = match language {
        "es" => "spanish",
        "en" => "english",
        _ => "unsupported",
    };
    let mut candidate = Vec::new();
    let mut excluded = Vec::new();
    for depot in depots {
        let arch_match = depot.os_arch.as_deref().is_none_or(|arch| {
            arch.eq_ignore_ascii_case("64")
                || arch.eq_ignore_ascii_case("x64")
                || arch.eq_ignore_ascii_case("amd64")
                || arch.eq_ignore_ascii_case("x86_64")
        });
        let language_match = depot.configured_language_matches(language);
        if arch_match && language_match && language != "unsupported" {
            candidate.push(depot.depot_id);
        } else {
            excluded.push(depot.depot_id);
        }
    }
    candidate.sort_unstable();
    candidate.dedup();
    excluded.sort_unstable();
    excluded.dedup();
    let status = if truncated {
        "truncated"
    } else if language == "unsupported" {
        "unsupported_language"
    } else if candidate.is_empty() {
        "no_candidates"
    } else if candidate.len() > 12 {
        "too_many_candidates"
    } else {
        "proposed"
    };
    if status != "proposed" {
        candidate.clear();
    }
    DepotProposal {
        status,
        app_id,
        target: "windows-x64",
        language,
        candidate_depot_ids: candidate,
        excluded_depot_ids: excluded,
        requires_manual_review: true,
        note: "PICS_FILTER_ONLY_NOT_DEPENDENCY_RESOLUTION",
    }
}

trait LanguageMatch {
    fn configured_language_matches(&self, wanted: &str) -> bool;
}
impl LanguageMatch for DepotInfo {
    fn configured_language_matches(&self, wanted: &str) -> bool {
        self.language
            .as_deref()
            .is_none_or(|v| v.is_empty() || v.eq_ignore_ascii_case(wanted))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn depot(id: u32, arch: Option<&str>, lang: Option<&str>) -> DepotInfo {
        DepotInfo {
            depot_id: id,
            os_arch: arch.map(str::to_owned),
            language: lang.map(str::to_owned),
            ..DepotInfo::default()
        }
    }

    #[test]
    fn windows_x64_proposal_keeps_generic_and_matching_localization() {
        let result = suggest(
            42,
            &[
                depot(2, None, None),
                depot(3, Some("64"), Some("spanish")),
                depot(4, Some("32"), Some("spanish")),
                depot(5, Some("64"), Some("english")),
                depot(6, Some("weird"), None),
            ],
            false,
            "es",
        );
        assert_eq!(result.status, "proposed");
        assert_eq!(result.candidate_depot_ids, vec![2, 3]);
        assert_eq!(result.excluded_depot_ids, vec![4, 5, 6]);
        assert!(result.requires_manual_review);
    }

    #[test]
    fn truncated_and_oversized_catalogues_fail_closed() {
        let depots = vec![depot(1, None, None)];
        let result = suggest(42, &depots, true, "es");
        assert_eq!(result.status, "truncated");
        assert!(result.candidate_depot_ids.is_empty());
        let many: Vec<_> = (1..=13).map(|i| depot(i, None, None)).collect();
        let result = suggest(42, &many, false, "en");
        assert_eq!(result.status, "too_many_candidates");
        assert!(result.candidate_depot_ids.is_empty());
    }

    #[test]
    fn unsupported_language_does_not_suggest_depots() {
        let result = suggest(42, &[depot(1, None, None)], false, "xx");
        assert_eq!(result.status, "unsupported_language");
        assert!(result.candidate_depot_ids.is_empty());
    }
}

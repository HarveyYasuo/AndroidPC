use crate::{
    cloud_route,
    gpu_agent::{Observation, Probe},
};
use serde_json::{Value, json};

pub(crate) fn evaluate(observed: &[Observation], provenance: &str) -> Value {
    let native = observed.iter().rposition(|o| {
        o.action.probe == Probe::AndroidVulkan
            && o.evidence["abi"].is_string()
            && o.evidence["api"].is_u64()
    });
    let physical = native.filter(|&i| {
        let e = &observed[i].evidence;
        e["outcome"] == "passed"
            && e["vendor_id"]
                .as_u64()
                .is_some_and(|v| v != 0 && v != 0x10005)
            && e["device_id"].is_u64()
            && e["api_vulkan"].is_string()
    });
    let guest = physical.and_then(|host| {
        observed
            .iter()
            .enumerate()
            .rfind(|(i, o)| {
                *i > host
                    && o.action.probe == Probe::GuestVulkan
                    && o.evidence["outcome"] == "passed"
                    && o.evidence["physical_identity_matches"] == true
                    && o.evidence["vendor_id"] == observed[host].evidence["vendor_id"]
                    && o.evidence["device_id"] == observed[host].evidence["device_id"]
            })
            .map(|(i, _)| i)
    });
    let execution = observed.iter().rposition(|o| {
        o.action.probe == Probe::Box64Wine
            && o.evidence["outcome"] == "passed"
            && o.evidence["box64_verified"] == true
            && o.evidence["wine_verified"] == true
    });
    let dxvk = execution.and_then(|_| {
        observed
            .iter()
            .enumerate()
            .rfind(|(i, o)| cloud_route::d3d11_confirmed(&observed[..*i], o.action, &o.evidence))
            .map(|(i, _)| i)
    });
    let present = dxvk.filter(|&i| {
        cloud_route::confirms(&observed[..i], observed[i].action, &observed[i].evidence)
    });
    let proofs = [native, physical, guest, execution, dxvk, present, None];
    let names = [
        "discovery",
        "android_vulkan",
        "proot_vulkan",
        "box64_wine",
        "dxvk_d3d11",
        "presentation",
        "real_application",
    ];
    let levels: Vec<_> = names
        .into_iter()
        .zip(proofs)
        .enumerate()
        .map(|(i, (name, proof))| json!({"level":i+1,"name":name,"observation":proof}))
        .collect();
    json!({"fresh_epoch":true,"provenance":provenance,
        "highest_evidenced_level":proofs.iter().rposition(Option::is_some).map_or(0, |i| i+1),
        "levels":levels})
}

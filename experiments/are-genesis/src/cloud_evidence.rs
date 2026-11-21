//! Accept technical fields only. Free text, paths, logs and identifiers outside the GPU schema stay on the executor.
use serde_json::{Map, Value};

pub(crate) fn clean(input: &Value) -> Option<Value> {
    let source = input.as_object()?;
    let mut evidence = Map::new();
    copy(&mut evidence, source, "outcome", |value| {
        matches!(
            value.as_str(),
            Some("passed" | "failed" | "blocked" | "rejected")
        )
    })?;
    for (field, allowed) in [
        ("abi", &["arm64-v8a", "x86_64"][..]),
        (
            "failure_kind",
            &[
                "infrastructure",
                "timeout",
                "cancelled",
                "probe",
                "no_physical_device",
            ][..],
        ),
        (
            "driver_id",
            &[
                "DRIVER_ID_MESA_PANVK",
                "DRIVER_ID_MESA_TURNIP",
                "DRIVER_ID_QUALCOMM_PROPRIETARY",
                "DRIVER_ID_ARM_PROPRIETARY",
            ][..],
        ),
        (
            "failure_stage",
            &[
                "icd_dependencies",
                "guest_vulkan",
                "box64",
                "wine",
                "wineboot",
                "dxvk",
                "d3d11_readback",
                "present",
                "xvfb",
            ][..],
        ),
    ] {
        let _ = copy(&mut evidence, source, field, |v| {
            v.as_str().is_some_and(|s| allowed.contains(&s))
        });
    }
    for field in ["api", "vendor_id", "device_id", "present_count"] {
        let _ = copy(&mut evidence, source, field, |v| {
            v.as_u64().is_some_and(|n| n <= u32::MAX.into())
        });
    }
    for field in [
        "physical_identity_matches",
        "d3d11_readback_confirmed",
        "xvfb_colors_confirmed",
        "frame_changed",
        "icd_dependencies_verified",
        "box64_verified",
        "wine_verified",
        "wineboot_confirmed",
        "dxvk_adapter_confirmed",
    ] {
        let _ = copy(&mut evidence, source, field, Value::is_boolean);
    }
    for field in ["probe_exit", "wineboot_exit"] {
        let _ = copy(&mut evidence, source, field, |v| {
            v.as_i64().is_some_and(|n| (-1..=255).contains(&n))
        });
    }
    for field in [
        "api_vulkan",
        "kernel",
        "proot_version",
        "rootfs_version",
        "box64_version",
        "wine_version",
        "dxvk_version",
        "dxvk_observed_version",
        "driver_version",
    ] {
        if let Some(version) = source.get(field).and_then(Value::as_str) {
            let version = version.strip_prefix("Mesa ").unwrap_or(version);
            let numeric: String = version
                .chars()
                .take(24)
                .take_while(|c| c.is_ascii_digit() || *c == '.')
                .collect();
            if numeric.starts_with(|c: char| c.is_ascii_digit()) && numeric.contains('.') {
                let mut sanitized = numeric;
                if matches!(
                    field,
                    "proot_version"
                        | "rootfs_version"
                        | "box64_version"
                        | "wine_version"
                        | "dxvk_version"
                ) {
                    for patch in version[sanitized.len()..].split('-').skip(1).take(2) {
                        let number = patch.strip_prefix('p').unwrap_or(patch);
                        if number.is_empty()
                            || number.len() > 5
                            || !number.bytes().all(|b| b.is_ascii_digit())
                        {
                            break;
                        }
                        sanitized.push('-');
                        sanitized.push_str(patch);
                    }
                }
                evidence.insert(field.into(), Value::String(sanitized));
            }
        }
    }
    for field in ["artifact", "host_graphics_sha256", "default_vulkan_sha256"] {
        let _ = copy(&mut evidence, source, field, |v| {
            v.as_str()
                .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
        });
    }
    if let Some(extensions) = source
        .get("advertised_extensions")
        .and_then(Value::as_array)
    {
        let extensions: Vec<_> = extensions
            .iter()
            .take(32)
            .filter(|x| {
                x.as_str().is_some_and(|s| {
                    s.len() <= 70
                        && s.starts_with("VK_")
                        && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
                })
            })
            .cloned()
            .collect();
        evidence.insert("advertised_extensions".into(), Value::Array(extensions));
    }
    if let Some(inventory) = source.get("inventory").and_then(Value::as_str) {
        let inventory = inventory
            .split_whitespace()
            .filter(|word| {
                matches!(
                    *word,
                    "mali0_test_rw=yes"
                        | "mali0_test_rw=no"
                        | "kgsl_test_rw=yes"
                        | "kgsl_test_rw=no"
                        | "drm_render=visible"
                        | "drm_render=absent"
                        | "vulkaninfo=present"
                        | "vulkaninfo=absent"
                ) || word.strip_prefix("glibc=").is_some_and(|v| {
                    v.len() <= 12 && v.bytes().all(|b| b.is_ascii_digit() || b == b'.')
                })
            })
            .take(9)
            .collect::<Vec<_>>()
            .join(" ");
        evidence.insert("inventory".into(), Value::String(inventory));
    }
    if let Some(components) = source.get("components").and_then(Value::as_object) {
        let mut selected = Map::new();
        for field in [
            "rootfs",
            "proot",
            "apt",
            "box64",
            "wine",
            "dxvk",
            "xvfb_binary",
            "panvk_bundle",
            "turnip_bundle",
            "ready",
            "functional_checkpoint",
        ] {
            let _ = copy(&mut selected, components, field, Value::is_boolean);
        }
        evidence.insert("components".into(), Value::Object(selected));
    }
    Some(Value::Object(evidence))
}

fn copy(
    target: &mut Map<String, Value>,
    input: &Map<String, Value>,
    field: &str,
    valid: impl FnOnce(&Value) -> bool,
) -> Option<()> {
    let value = input.get(field).filter(|v| valid(v))?;
    target.insert(field.into(), value.clone());
    Some(())
}

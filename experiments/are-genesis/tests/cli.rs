use serde_json::Value;
use std::{
    fs,
    io::{Read, Write},
    net::TcpListener,
    path::Path,
    process::{Command, Stdio},
    sync::mpsc,
    thread,
    time::Duration,
};
use tempfile::tempdir;

fn cli(dir: &Path, args: &[&str]) -> Value {
    let result = Command::new(env!("CARGO_BIN_EXE_are"))
        .args(["--state"])
        .arg(dir)
        .args(args)
        .output()
        .expect("execute CLI");
    assert!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    serde_json::from_slice(&result.stdout).expect("structured result")
}

#[test]
fn activates_inside_one_process_persists_restores_and_exports() {
    let dir = tempdir().unwrap();
    let result = cli(dir.path(), &["adapt", "--provider", "mock"]);
    assert_eq!(result["before"]["module"], "baseline");
    assert_eq!(result["before"]["result"], result["after"]["result"]);
    let active = &result["after"]["module"];
    assert_eq!(result["decisions"][0]["outcome"], "accepted", "{result}");
    assert_ne!(active, "baseline");
    assert_eq!(cli(dir.path(), &["status"])["effective_module"], *active);
    let file = dir.path().join("pixels.bin");
    fs::write(&file, [100, 0, 12, 255]).unwrap();
    assert_eq!(
        cli(dir.path(), &["run", file.to_str().unwrap()])["sum"],
        367
    );
    let report = dir.path().join("report");
    cli(
        dir.path(),
        &["export-report", "--out", report.to_str().unwrap()],
    );
    assert!(report.join("diagnostics.json").is_file());
    assert!(
        fs::read_to_string(report.join("diagnostics.md"))
            .unwrap()
            .contains("mock")
    );
    assert_eq!(
        cli(dir.path(), &["rollback"])["effective_module"],
        "baseline"
    );
    assert_eq!(cli(dir.path(), &["status"])["effective_module"], "baseline");
}

#[test]
fn interrupted_process_leaves_a_recoverable_objective() {
    let dir = tempdir().unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let (ready, ready_read) = mpsc::channel();
    let (finish, finish_read) = mpsc::channel();
    let server = thread::spawn(move || {
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        let mut bytes = [0; 64];
        assert!(socket.read(&mut bytes).unwrap() > 0);
        ready.send(()).unwrap();
        let _ = finish_read.recv_timeout(Duration::from_secs(10));
    });
    let mut child = Command::new(env!("CARGO_BIN_EXE_are"))
        .arg("--state")
        .arg(dir.path())
        .args([
            "adapt",
            "--provider",
            "chat",
            "--endpoint",
            &format!("http://{addr}/v1/chat/completions"),
            "--model",
            "test-hold",
        ])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let connected = ready_read.recv_timeout(Duration::from_secs(10));
    child.kill().unwrap();
    child.wait().unwrap();
    let _ = finish.send(());
    connected.expect("model request observed");
    server.join().unwrap();

    let status = cli(dir.path(), &["status"]);
    assert_eq!(status["interrupted_recovered"], 1);
    assert_eq!(status["effective_module"], "baseline");
    assert_eq!(cli(dir.path(), &["history"])[0]["outcome"], "interrupted");
    let resumed = cli(dir.path(), &["resume", "--provider", "mock"]);
    assert_eq!(resumed["decisions"][0]["outcome"], "accepted");
    assert_eq!(cli(dir.path(), &["history"])[0]["resumed_from"], 1);
    assert_eq!(cli(dir.path(), &["resume"])["resumed"], false);
}

#[test]
fn simulated_profile_has_separate_state() {
    let dir = tempdir().unwrap();
    let local = cli(dir.path(), &["discover"]);
    let fake = cli(dir.path(), &["--adapter", "simulated", "discover"]);
    assert_ne!(local["profile"], fake["profile"]);
    assert_eq!(fake["environment"]["adapter"], "simulated");
    let status = cli(dir.path(), &["--adapter", "simulated", "status"]);
    assert_eq!(status["profile"], fake["profile"]);
    assert_eq!(status["effective_module"], "baseline");
}

const QA_BUILD: &str = "abb01f1";
const HOST: &str = "2/4 Anuncios bloqueados. Vulkan Android: HARDWARE|name=Adreno (TM) 730|type=1|api=1.1.128|vendor=20803|device=117637122|queue=0";
const GUEST: &str =
    "[GPU-DIAG] DD-Turnip Linux v0.8.0: Turnip Adreno (TM) 725 verificada en PRoot.";
const D3D: &str =
    "[GPU-DIAG] D3D11_ADAPTER name=Turnip Adreno (TM) 725 vendor=0x5143 flags=0x0 feature=0xb000";
const COMPLETE: &str = "4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores";
const ROOT_PIXELS: &str = "[GPU-DIAG] PANVK_D3D11_PIXELS_OK";
const PRESENT: &str = "[GPU-DIAG] D3D11_PRESENT_OK frames=16";
const MISMATCH: &str = "[GPU-DIAG] RECHAZADO: Direct3D 11/DXVK (exit=25). PANVK_D3D11_PIXEL_MISMATCH observed=#000000 confirmed=none";
const NATIVE_CONTROL: &str =
    "[GPU-DIAG] vkcube (mismo ICD, modo inmediato, Xvfb separado): exit=0. PANVK_X11_FRAME_CHANGED";

fn threadtime(pid: u32, messages: &[&str]) -> String {
    messages
        .iter()
        .enumerate()
        .map(|(index, message)| {
            format!(
                "11-20 13:20:00.{:03} {pid} 331 I AndroidPC-TestLab: {message}\n",
                index
            )
        })
        .collect()
}

fn tagged_success(pid: u32) -> String {
    // Synthetic, including the explicit QA markers emitted by the AndroidPC runner.
    threadtime(
        pid,
        &[
            "Dispositivo CPH2415, API 34",
            HOST,
            "3/4 Runtime preparado con el instalador de AndroidPC",
            GUEST,
            "[GPU-DIAG] info: DXVK: v3.0.2",
            D3D,
            "[GPU-DIAG] D3D11_READBACK rgb=#00ff00",
            "[GPU-DIAG] D3D11_READBACK rgb=#ff00ff",
            PRESENT,
            ROOT_PIXELS,
            COMPLETE,
        ],
    )
}

fn assessment(dir: &Path, file: &Path, source: &str, build: &str, record: bool) -> Value {
    let mut args = vec![
        "androidpc",
        "assess",
        file.to_str().unwrap(),
        "--source",
        source,
        "--build",
        build,
    ];
    if record {
        args.push("--record");
    }
    cli(dir, &args)
}

#[test]
fn androidpc_reuses_an_exact_physical_reference_as_guidance_only() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("qa.log");
    fs::write(&log, tagged_success(100)).unwrap();
    let first = assessment(dir.path(), &log, "firebase", QA_BUILD, true);
    assert_eq!(first["report"]["reference_eligible"], true);
    assert_eq!(first["report"]["d3d_adapter_matches_guest"], true);
    assert_eq!(
        first["report"]["hardware_profile"],
        "00005143:07030002:34:1.1.128"
    );
    assert_eq!(first["new_record"], true);
    assert_eq!(
        assessment(dir.path(), &log, "firebase", QA_BUILD, true)["new_record"],
        false
    );

    // The display name is different. Only the numeric device ID and runtime metadata drive comparison.
    fs::write(
        &log,
        threadtime(
            101,
            &[
                "Dispositivo Nuevo 10T, API 34",
                &HOST.replace("Adreno (TM) 730", "GPU del equipo"),
            ],
        ),
    )
    .unwrap();
    let current = assessment(dir.path(), &log, "adb", QA_BUILD, false);
    assert_eq!(current["report"]["reference_eligible"], false);
    assert_eq!(current["next"]["action"], "verify_runtime_setup");
    assert_eq!(
        current["next"]["try_reference_driver_first"],
        "DD-Turnip Linux v0.8.0"
    );
    assert_eq!(
        current["prior_device_references"][0]["id"],
        first["report"]["id"]
    );

    let other_build = assessment(dir.path(), &log, "adb", "abcdef0", false);
    assert_eq!(
        other_build["prior_device_references"]
            .as_array()
            .unwrap()
            .len(),
        0
    );
    for host in [
        HOST.replace("117637122", "117637123"),
        HOST.replace("1.1.128", "1.1.129"),
    ] {
        fs::write(
            &log,
            threadtime(102, &["Dispositivo CPH2415, API 34", &host]),
        )
        .unwrap();
        let mismatch = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
        assert!(
            mismatch["prior_device_references"]
                .as_array()
                .unwrap()
                .is_empty()
        );
    }
    fs::write(
        &log,
        threadtime(
            101,
            &[
                "Dispositivo Nuevo 10T, API 34",
                HOST,
                "[GPU-DIAG] Otra versión: Turnip Adreno (TM) 725 verificada en PRoot.",
            ],
        ),
    )
    .unwrap();
    assert!(
        assessment(dir.path(), &log, "adb", QA_BUILD, false)["prior_device_references"]
            .as_array()
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        cli(dir.path(), &["androidpc", "history"])
            .as_array()
            .unwrap()
            .len(),
        1
    );
}

#[test]
fn androidpc_scopes_an_interleaved_log_to_the_latest_instrumentation_run() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("interleaved.log");
    let mut input = tagged_success(300);
    input.push_str(&threadtime(
        301,
        &[
            "Dispositivo CPH2449, API 34",
            PRESENT,
            MISMATCH,
            NATIVE_CONTROL,
        ],
    ));
    input.push_str(&threadtime(300, &[ROOT_PIXELS, COMPLETE]));
    fs::write(&log, input).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(output["report"]["model"], "CPH2449");
    assert_eq!(output["report"]["stages"]["android_vulkan"], "unobserved");
    assert_eq!(output["report"]["stages"]["xvfb_presentation"], "failed");
    assert_eq!(output["report"]["native_vulkan_control_changed"], true);
    assert_eq!(output["report"]["reference_eligible"], false);
    assert_eq!(output["next"]["action"], "inspect_xvfb_presentation");
}

#[test]
fn androidpc_captures_are_auxiliary_and_simulation_is_never_a_physical_reference() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("excerpt.log");
    fs::write(&log, "[GPU-DIAG] Captura X11: esperado=#00ff00 ventana=25/25 (centro=#00ff00) raíz=25/25 (centro=#00ff00)\n[GPU-DIAG] Captura X11: esperado=#ff00ff ventana=25/25 (centro=#ff00ff) raíz=25/25 (centro=#ff00ff)\n").unwrap();
    let excerpt = assessment(dir.path(), &log, "excerpt", QA_BUILD, true);
    assert_eq!(excerpt["report"]["captures"][1]["root_exact"], true);
    assert_eq!(
        excerpt["report"]["stages"]["xvfb_presentation"],
        "unobserved"
    );
    assert_eq!(excerpt["report"]["reference_eligible"], false);
    assert_eq!(excerpt["next"]["action"], "collect_full_run_log");
    fs::write(&log, tagged_success(300)).unwrap();
    let simulated = assessment(dir.path(), &log, "simulated", QA_BUILD, true);
    assert_eq!(simulated["report"]["stages"]["xvfb_presentation"], "passed");
    assert_eq!(simulated["report"]["reference_eligible"], false);
    fs::write(
        &log,
        threadtime(201, &["Dispositivo CPH2415, API 34", HOST]),
    )
    .unwrap();
    assert!(
        assessment(dir.path(), &log, "firebase", QA_BUILD, false)["prior_device_references"]
            .as_array()
            .unwrap()
            .is_empty()
    );
}

#[test]
fn androidpc_blocks_conflicting_evidence_and_device_vendor_mismatch() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("bad-evidence.log");
    let wrong_vendor = tagged_success(100).replace("vendor=0x5143 flags=", "vendor=0x13b5 flags=");
    fs::write(&log, wrong_vendor).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(output["report"]["d3d_adapter_matches_guest"], false);
    assert_eq!(output["report"]["reference_eligible"], false);
    let conflict = tagged_success(100) + &threadtime(100, &[MISMATCH]);
    fs::write(&log, conflict).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(
        output["report"]["stages"]["xvfb_presentation"],
        "conflicting"
    );
    assert_eq!(
        output["next"]["action"],
        "separate_conflicting_observations"
    );
    let software = tagged_success(100).replace("name=Adreno (TM) 730", "name=SwiftShader");
    fs::write(&log, software).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(output["report"]["stages"]["android_vulkan"], "failed");
    assert_eq!(output["report"]["reference_eligible"], false);
}

#[test]
fn androidpc_requires_session_provenance_and_exact_framebuffer_marker() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("incomplete.log");
    fs::write(
        &log,
        tagged_success(100)
            .lines()
            .filter(|line| !line.contains(ROOT_PIXELS))
            .collect::<Vec<_>>()
            .join("\n"),
    )
    .unwrap();
    let missing_pixels = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(
        missing_pixels["report"]["stages"]["xvfb_presentation"],
        "passed"
    );
    assert_eq!(missing_pixels["report"]["reference_eligible"], false);
    assert_eq!(
        missing_pixels["next"]["action"],
        "collect_framebuffer_result"
    );
    fs::write(
        &log,
        threadtime(100, &[HOST]).to_string() + &threadtime(200, &[MISMATCH]),
    )
    .unwrap();
    let rejected = Command::new(env!("CARGO_BIN_EXE_are"))
        .arg("--state")
        .arg(dir.path())
        .args([
            "androidpc",
            "assess",
            log.to_str().unwrap(),
            "--source",
            "firebase",
        ])
        .output()
        .unwrap();
    assert!(!rejected.status.success());
    assert!(String::from_utf8_lossy(&rejected.stderr).contains("mezcla varios PID"));
}

#[test]
fn androidpc_reads_stdin_and_discards_unrelated_logs() {
    let dir = tempdir().unwrap();
    let mut process = Command::new(env!("CARGO_BIN_EXE_are"))
        .arg("--state")
        .arg(dir.path())
        .args(["androidpc", "assess", "-", "--source", "adb"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    let input = "11-20 13:20:00.111 100 331 I OtherTag: private fixture data\n".to_owned()
        + &threadtime(100, &["Dispositivo CPH2415, API 34", HOST]);
    process
        .stdin
        .take()
        .unwrap()
        .write_all(input.as_bytes())
        .unwrap();
    let result = process.wait_with_output().unwrap();
    assert!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    assert!(!String::from_utf8_lossy(&result.stdout).contains("private fixture data"));
    let report: Value = serde_json::from_slice(&result.stdout).unwrap();
    assert_eq!(report["report"]["stages"]["android_vulkan"], "passed");
    assert_eq!(report["new_record"], false);
}

#[test]
fn androidpc_reads_misencoded_firebase_completion_and_captures() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("firebase-export.txt");
    let source = tagged_success(100)
        + &threadtime(
            100,
            &[
                "[GPU-DIAG] Captura X11: esperado=#00ff00 ventana=25/25 (centro=#00ff00) raíz=25/25 (centro=#00ff00)",
            ],
        );
    let misencoded: String = source.bytes().map(char::from).collect();
    fs::write(&log, misencoded).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, true);
    assert_eq!(output["report"]["smoke_pass_marker"], true);
    assert_eq!(output["report"]["captures"][0]["root_exact"], true);
    assert_eq!(output["report"]["reference_eligible"], true);
}

fn qa_route(mode: &str, reason: &str, device_id: u32) -> String {
    format!(
        "ARE_ANDROIDPC_ROUTE {}",
        serde_json::json!({
            "schema": 1, "mode": mode, "reason": reason, "abi": "arm64-v8a",
            "android_api": 34, "hardware_vulkan": true, "vendor_id": 20803,
            "device_id": device_id, "vulkan_api": "1.1.128",
        })
    )
}

#[test]
fn androidpc_discovery_does_not_mark_runtime_or_presentation_as_tested() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("discovery.log");
    let host = HOST.replace("117637122", "117637123");
    let route = qa_route("discovery", "no_matching_reference", 117637123);
    fs::write(
        &log,
        threadtime(100, &["Dispositivo Nuevo, API 34", &host, &route]),
    )
    .unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, true);
    assert_eq!(output["report"]["qa_route"]["mode"], "discovery");
    assert_eq!(output["report"]["stages"]["android_vulkan"], "passed");
    assert_eq!(output["report"]["stages"]["runtime_setup"], "unobserved");
    assert_eq!(
        output["report"]["stages"]["xvfb_presentation"],
        "unobserved"
    );
    assert_eq!(output["report"]["reference_eligible"], false);
    assert_eq!(output["next"]["action"], "identify_compatible_guest_driver");

    let previous = dir.path().join("verified.log");
    fs::write(&previous, tagged_success(101).replace(HOST, &host)).unwrap();
    let verified = assessment(dir.path(), &previous, "firebase", QA_BUILD, true);
    assert_eq!(verified["report"]["reference_eligible"], true);

    let suggested = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(suggested["report"]["reference_eligible"], false);
    assert_eq!(
        suggested["next"]["try_reference_driver_first"],
        "DD-Turnip Linux v0.8.0"
    );
    assert_eq!(
        suggested["next"]["qa_probe"]["evidence"]["kind"],
        "verified_local_reference"
    );
}

#[test]
fn androidpc_completes_discovery_profile_and_plans_an_isolated_panvk_probe() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("g52-discovery.log");
    let host = "2/4 Anuncios bloqueados. Vulkan Android: HARDWARE|name=Mali-G52|type=1|api=1.3.213|vendor=5045|device=1913782272|queue=0";
    let route = r#"ARE_ANDROIDPC_ROUTE {"schema":1,"mode":"discovery","reason":"no_matching_reference","abi":"arm64-v8a","android_api":34,"hardware_vulkan":true,"vendor_id":5045,"device_id":1913782272,"vulkan_api":"1.3.213"}"#;
    fs::write(&log, threadtime(100, &[host, route])).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, true);
    assert_eq!(output["report"]["tagged_session"], false);
    assert_eq!(output["report"]["android_api"], 34);
    assert_eq!(output["report"]["reference_eligible"], false);
    assert_eq!(output["report"]["stages"]["proot_vulkan"], "unobserved");
    assert_eq!(
        output["report"]["stages"]["xvfb_presentation"],
        "unobserved"
    );
    let plan = &output["next"]["qa_probe"];
    assert_eq!(plan["profile"], "000013b5:72120000:34:1.3.213");
    assert_eq!(plan["abi"], "arm64-v8a");
    assert_eq!(plan["gpu"], "Mali-G52");
    assert_eq!(plan["driver"], "PanVK-kbase del APK");
    assert_eq!(plan["evidence"]["kind"], "driver_release_device_test");
    assert_eq!(
        plan["required_checks"],
        serde_json::json!([
            "proot_hardware_vulkan_same_gpu",
            "d3d11_dxvk_xvfb_both_colors"
        ])
    );
    assert!(output["next"]["try_reference_driver_first"].is_null());
    assert_eq!(
        cli(dir.path(), &["androidpc", "history"])[0]["hardware_profile"],
        plan["profile"]
    );

    let other_gpu = host.replace("1913782272", "1913782273");
    for (messages, expected_action) in [
        (vec![route], "collect_android_vulkan_identity"),
        (vec![&other_gpu, route], "review_qa_route_evidence"),
        (
            vec![&other_gpu, host, route],
            "separate_conflicting_observations",
        ),
    ] {
        fs::write(&log, threadtime(100, &messages)).unwrap();
        let result = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
        assert_eq!(result["next"]["action"], expected_action);
        assert!(result["report"]["hardware_profile"].is_null());
        assert!(result["next"]["qa_probe"].is_null());
    }
}

#[test]
fn androidpc_requires_consistent_route_and_actual_presentation_for_a_matching_profile() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("reference.log");
    let route = qa_route("matching_reference", "turnip_730_api34", 117637122);
    fs::write(
        &log,
        threadtime(100, &["Dispositivo Nuevo, API 34", HOST, &route]),
    )
    .unwrap();
    let pending = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(pending["report"]["qa_route"]["mode"], "matching_reference");
    assert_eq!(pending["report"]["reference_eligible"], false);
    assert_eq!(pending["next"]["action"], "verify_runtime_setup");

    let passed = tagged_success(100) + &threadtime(100, &[&route]);
    fs::write(&log, &passed).unwrap();
    assert_eq!(
        assessment(dir.path(), &log, "firebase", QA_BUILD, false)["report"]["reference_eligible"],
        true
    );
    let contradictory = passed.replace("\"device_id\":117637122", "\"device_id\":117637123");
    fs::write(&log, contradictory).unwrap();
    let rejected = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(rejected["report"]["qa_route_invalid"], true);
    assert_eq!(rejected["report"]["reference_eligible"], false);
    assert_eq!(rejected["next"]["action"], "review_qa_route_evidence");
}

#[test]
fn androidpc_discovery_cannot_be_combined_with_a_smoke_pass() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("invalid.log");
    let discovery = qa_route("discovery", "reference_assets_missing", 117637122);
    fs::write(&log, tagged_success(100) + &threadtime(100, &[&discovery])).unwrap();
    let output = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(output["report"]["qa_route_invalid"], true);
    assert_eq!(output["report"]["reference_eligible"], false);
}

#[test]
fn androidpc_distinguishes_an_a14_candidate_and_its_guest_vulkan_failure() {
    let dir = tempdir().unwrap();
    let log = dir.path().join("a14.log");
    let route = format!(
        "ARE_ANDROIDPC_ROUTE {}",
        serde_json::json!({
            "schema": 1, "mode": "candidate_probe", "reason": "panvk_g57_api34",
            "abi": "arm64-v8a", "android_api": 34, "hardware_vulkan": true,
            "vendor_id": 5045, "device_id": 2425552912_u32, "vulkan_api": "1.1.177",
        })
    );
    let host = "2/4 Anuncios bloqueados. Vulkan Android: HARDWARE|name=Mali-G57 MC2|type=1|api=1.1.177|vendor=5045|device=2425552912|queue=0";
    let base = threadtime(100, &["Dispositivo Galaxy A14 5G, API 34", host, &route]);
    fs::write(&log, &base).unwrap();
    let selected = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(selected["report"]["qa_route"]["mode"], "candidate_probe");
    assert_eq!(selected["report"]["qa_route_invalid"], false);
    assert_eq!(selected["report"]["reference_eligible"], false);

    let rejected = base.clone()
        + &threadtime(
            100,
            &[
                "3/4 Runtime preparado con el instalador de AndroidPC",
                "[GPU-DIAG] PanVK G57 en PRoot rechazado: vulkaninfo, exit=1",
            ],
        );
    fs::write(&log, rejected).unwrap();
    let result = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(result["report"]["stages"]["proot_vulkan"], "failed");
    assert_eq!(
        result["report"]["stages"]["xvfb_presentation"],
        "unobserved"
    );
    assert_eq!(result["next"]["action"], "verify_guest_hardware_vulkan");

    let complete = base
        + &threadtime(
            100,
            &[
                "3/4 Runtime preparado con el instalador de AndroidPC",
                "[GPU-DIAG] PanVK-kbase del APK: Mali-G57 MC2 verificada en PRoot.",
                "[GPU-DIAG] info: DXVK: v3.0.2",
                "[GPU-DIAG] D3D11_ADAPTER name=Mali-G57 MC2 vendor=0x13b5 flags=0x0 feature=0xb000",
                "[GPU-DIAG] D3D11_READBACK rgb=#00ff00",
                "[GPU-DIAG] D3D11_READBACK rgb=#ff00ff",
                PRESENT,
                ROOT_PIXELS,
                COMPLETE,
            ],
        );
    fs::write(&log, &complete).unwrap();
    assert_eq!(
        assessment(dir.path(), &log, "firebase", QA_BUILD, false)["report"]["reference_eligible"],
        true
    );
    fs::write(
        &log,
        complete.replace("\"device_id\":2425552912", "\"device_id\":2425552913"),
    )
    .unwrap();
    let inconsistent = assessment(dir.path(), &log, "firebase", QA_BUILD, false);
    assert_eq!(inconsistent["report"]["qa_route_invalid"], true);
    assert_eq!(inconsistent["report"]["reference_eligible"], false);
}

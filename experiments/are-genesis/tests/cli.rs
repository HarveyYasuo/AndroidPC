use serde_json::Value;
use std::{
    fs,
    io::Read,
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

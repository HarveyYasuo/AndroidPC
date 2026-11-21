use are_genesis::{
    core::Core,
    demo,
    environment::{EnvironmentAdapter, SimulatedEnvironment},
    provider::Provider,
};
use serde_json::{Value, json};
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    sync::{Arc, atomic::AtomicBool},
    thread,
    time::{Duration, Instant},
};
use tempfile::tempdir;

const WRONG: &str = r#"(module
  (memory (export "memory") 1 1)
  (func (export "run") (param i32) (result i32) (i32.const 0)))"#;

const OPTIMIZED_WITH_LIVE_FAILURE: &str = r#"(module
  (memory (export "memory") 1 1)
  (func (export "run") (param $n i32) (result i32)
    (local $i i32) (local $count i32)
    (if (i32.eq (local.get $n) (i32.const 6))
      (then (if (i32.eq (i32.load (i32.const 0)) (i32.const 0xfe81ff80))
        (then (return (i32.const 0))))))
    (block $end (loop $chunk
      (br_if $end (i32.gt_u (i32.add (local.get $i) (i32.const 4)) (local.get $n)))
      (local.set $count (i32.add (local.get $count)
        (i32.popcnt (i32.and (i32.load (local.get $i)) (i32.const 0x80808080)))))
      (local.set $i (i32.add (local.get $i) (i32.const 4)))
      (br $chunk)))
    (block $done (loop $tail
      (br_if $done (i32.ge_u (local.get $i) (local.get $n)))
      (local.set $count (i32.add (local.get $count)
        (i32.shr_u (i32.load8_u (local.get $i)) (i32.const 7))))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br $tail)))
    (local.get $count)))"#;

fn request(socket: &mut TcpStream) -> Value {
    socket.set_nonblocking(false).unwrap();
    socket
        .set_read_timeout(Some(Duration::from_secs(8)))
        .unwrap();
    let mut reader = BufReader::new(socket);
    let mut length = None;
    loop {
        let mut line = String::new();
        assert!(reader.read_line(&mut line).unwrap() > 0);
        if line == "\r\n" {
            break;
        }
        if let Some((name, value)) = line.split_once(':')
            && name.eq_ignore_ascii_case("content-length")
        {
            length = Some(value.trim().parse::<usize>().unwrap());
        }
    }
    let mut payload = vec![0; length.unwrap()];
    reader.read_exact(&mut payload).unwrap();
    let body: Value = serde_json::from_slice(&payload).unwrap();
    serde_json::from_str(body["messages"][1]["content"].as_str().unwrap()).unwrap()
}

fn respond(socket: &mut TcpStream, reply: Value) {
    let body = json!({
        "choices":[{"finish_reason":"stop","message":{"content":reply.to_string()}}],
        "usage":{"total_tokens":60},
    })
    .to_string();
    write!(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
}

fn plan(ready: bool, observations: &[&str]) -> Value {
    json!({"hypothesis": "Scripted hypothesis for the interface and recovery test",
        "ready":ready, "observations":observations})
}

#[test]
fn scripted_repair_research_concurrent_activation_and_injected_live_rollback() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.set_nonblocking(true).unwrap();
    let address = listener.local_addr().unwrap();
    let server = thread::spawn(move || {
        for step in 0..9 {
            let timeout = Instant::now() + Duration::from_secs(10);
            let (mut socket, _) = loop {
                match listener.accept() {
                    Ok(connection) => break connection,
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        assert!(Instant::now() < timeout, "missing model call {step}");
                        thread::sleep(Duration::from_millis(2));
                    }
                    Err(error) => panic!("{error}"),
                }
            };
            let input = request(&mut socket);
            assert_eq!(input["component"]["name"], "count_bright_u8");
            let reply = match step {
                0 => plan(false, &["input_profile", "raw_files"]),
                1 => {
                    assert_eq!(
                        input["evidence"]["input_profile"]["source"],
                        "synthetic_host_workload"
                    );
                    assert_eq!(
                        input["evidence"]["raw_files"]["error"],
                        "observación no autorizada"
                    );
                    assert!(
                        input["available_observations"]
                            .as_array()
                            .unwrap()
                            .iter()
                            .all(|tool| tool["name"] != "input_profile")
                    );
                    plan(false, &["input_profile"])
                }
                2 => {
                    assert_eq!(
                        input["evidence"]["input_profile"]["source"],
                        "synthetic_host_workload"
                    );
                    plan(true, &["boundary_contract"])
                }
                3 => {
                    assert_eq!(input["evidence"]["boundary_contract"]["expected"], 2);
                    json!({"wat": WRONG})
                }
                4 => {
                    assert_eq!(input["failure"]["phase"], "validation");
                    assert_eq!(
                        input["failure"]["counterexample"]["input_prefix"],
                        json!([255])
                    );
                    assert_eq!(input["failure"]["counterexample"]["expected"], 1);
                    assert_eq!(input["failure"]["counterexample"]["actual"], 0);
                    json!({"conclusion":"The implementation always returned zero","retry":true})
                }
                5 => {
                    assert_eq!(input["previous_failure"]["candidate_wat"], WRONG);
                    assert_eq!(
                        input["previous_failure"]["failure"]["counterexample"]["expected"],
                        1
                    );
                    plan(false, &["boundary_contract"])
                }
                6 => plan(true, &[]),
                7 => {
                    assert_eq!(input["previous_failure"]["review"]["retry"], true);
                    assert_eq!(input["evidence"]["boundary_contract"]["expected"], 2);
                    json!({"wat": OPTIMIZED_WITH_LIVE_FAILURE})
                }
                8 => {
                    assert_eq!(input["correctness_cases"], 102);
                    assert_eq!(input["benchmark"]["qualifies"], true);
                    json!({"conclusion":"The independent validation passed","retry":false})
                }
                _ => unreachable!(),
            };
            thread::sleep(Duration::from_millis(20));
            respond(&mut socket, reply);
        }
    });
    let dir = tempdir().unwrap();
    let env = SimulatedEnvironment.discover().unwrap();
    let mut core = Core::open(
        dir.path(),
        env.clone(),
        Arc::new(AtomicBool::new(false)),
        demo::count_bright(),
    )
    .unwrap();
    let mut provider = Provider::chat(
        &format!("http://{address}/v1/chat/completions"),
        "fixture-injected".into(),
        false,
    )
    .unwrap();
    let report = demo::serve_during_adaptation(
        &mut core,
        "Improve exact bright-pixel counting",
        &mut provider,
        2,
        None,
    )
    .unwrap();
    server.join().unwrap();
    assert_eq!(report["process_id"], std::process::id());
    assert_eq!(report["adaptation"]["process_id"], report["process_id"]);
    assert_eq!(report["adaptation"]["decisions"][0]["outcome"], "rejected");
    assert_eq!(report["adaptation"]["decisions"][1]["outcome"], "accepted");
    assert_eq!(
        report["adaptation"]["decisions"][1]["retry_of"],
        report["adaptation"]["decisions"][0]["id"]
    );
    assert!(
        report["background_requests_by_revision"]["0"]
            .as_u64()
            .unwrap()
            > 1
    );
    assert_eq!(
        report["first_host_response"]["value"],
        report["last_host_response"]["value"]
    );
    assert!(
        report["host_requests_completed_during_adaptation"]
            .as_u64()
            .unwrap()
            > 1
    );
    assert_eq!(report["last_host_response"]["revision"], 1);
    assert_eq!(report["diagnostics"]["recent_aggregates"]["retries"], 1);
    assert_eq!(
        report["diagnostics"]["recent_aggregates"]["investigation_rounds"],
        5
    );
    assert_eq!(
        report["diagnostics"]["recent_aggregates"]["validation_failures"],
        1
    );

    let recovered = core.live().run(&[128, 255, 129, 254, 0, 127]).unwrap();
    assert_eq!(recovered.value, 4);
    assert_eq!(recovered.module, "baseline");
    assert!(recovered.recovered);
    assert_eq!(recovered.revision, 2);
    assert_eq!(
        core.diagnostics().unwrap()["recoveries_and_rollbacks"][0]["action"],
        "runtime_recovery"
    );

    drop(core);
    let reopened = Core::open(
        dir.path(),
        env.clone(),
        Arc::new(AtomicBool::new(false)),
        demo::count_bright(),
    )
    .unwrap();
    assert_eq!(reopened.status().unwrap()["checkpoint"]["revision"], 2);
    assert_eq!(reopened.history(4).unwrap().len(), 2);
    drop(reopened);
    let sum = Core::open(
        dir.path(),
        env,
        Arc::new(AtomicBool::new(false)),
        demo::sum(),
    )
    .unwrap();
    assert!(sum.history(4).unwrap().is_empty());
    assert_eq!(sum.live().run(&[127, 128]).unwrap().value, 255);
}

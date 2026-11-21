use crate::{
    component::{Component, ObservationTool, PerformancePolicy},
    core::Core,
    provider::Provider,
    sandbox::PAGE,
};
use anyhow::{Result, anyhow};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread,
    time::Duration,
};

pub const SUM_GOAL: &str =
    "Reducir la latencia al sumar intensidades de píxeles u8 con resultado exacto.";

const SUM_BASELINE: &str = r#"(module
  (memory (export "memory") 1 1)
  (func (export "run") (param $n i32) (result i32)
    (local $i i32) (local $sum i32)
    (block $end (loop $next
      (br_if $end (i32.ge_u (local.get $i) (local.get $n)))
      (local.set $sum (i32.add (local.get $sum) (i32.load8_u (local.get $i))))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br $next)))
    (local.get $sum)))"#;

pub fn sum() -> Component {
    register(
        "sum_u8",
        "Suma cada byte sin signo del búfer. Devuelve 0 para una entrada vacía.",
        SUM_GOAL,
        SUM_BASELINE,
        |bytes| bytes.iter().map(|&byte| u32::from(byte)).sum(),
        true,
    )
}

const COUNT_BASELINE: &str = r#"(module
  (memory (export "memory") 1 1)
  (func (export "run") (param $n i32) (result i32)
    (local $i i32) (local $count i32)
    (block $end (loop $next
      (br_if $end (i32.ge_u (local.get $i) (local.get $n)))
      (local.set $count (i32.add (local.get $count)
        (i32.gt_u (i32.load8_u (local.get $i)) (i32.const 127))))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br $next)))
    (local.get $count)))"#;

pub fn count_bright() -> Component {
    let mut component = register(
        "count_bright_u8",
        "Cuenta los píxeles cuyas intensidades u8 son estrictamente mayores que 127. Devuelve 0 para una entrada vacía.",
        "Reducir la latencia del conteo de píxeles brillantes de la aplicación conservando resultados exactos.",
        COUNT_BASELINE,
        |bytes| bytes.iter().filter(|&&byte| byte > 127).count() as u32,
        false,
    );
    component.correctness_inputs.extend([
        vec![126, 127, 128, 129, 255, 0],
        vec![127; 16_383],
        vec![128; 16_384],
        (0..=255).collect(),
    ]);
    component.observations = vec![
        ObservationTool {
            name: "input_profile",
            description: "Perfil sintético de longitudes e intensidades que suministra este host.",
            observe: Box::new(|| {
                Ok(json!({
                    "source": "synthetic_host_workload",
                    "lengths": "variadas, incluidas longitudes impares y bordes de página",
                    "values": "todo el rango u8 sin preprocesamiento",
                }))
            }),
        },
        ObservationTool {
            name: "boundary_contract",
            description: "Ejemplos públicos de la semántica en torno al umbral.",
            observe: Box::new(|| Ok(json!({"input": [126, 127, 128, 255], "expected": 2}))),
        },
    ];
    component
}

fn register(
    name: &'static str,
    operation: &'static str,
    default_goal: &'static str,
    baseline: &'static str,
    reference: fn(&[u8]) -> u32,
    legacy_state: bool,
) -> Component {
    let mut validation_seed = 0x91d2_34ce_5612_cdef;
    let mut correctness_inputs = Vec::new();
    for size in [
        0,
        1,
        2,
        3,
        4,
        5,
        7,
        8,
        15,
        16,
        31,
        32,
        63,
        64,
        255,
        256,
        4095,
        4096,
        8191,
        32767,
        PAGE - 1,
        PAGE,
    ] {
        correctness_inputs.extend([
            vec![0; size],
            vec![255; size],
            bytes(&mut validation_seed, size),
        ]);
    }
    for _ in 0..32 {
        let size = next(&mut validation_seed) as usize % PAGE;
        correctness_inputs.push(bytes(&mut validation_seed, size));
    }
    let mut benchmark_seed = 0x267a_5b63_0e38_13ce;
    let performance_inputs = (0..8)
        .map(|i| {
            bytes(
                &mut benchmark_seed,
                if legacy_state || i % 2 == 0 {
                    32767
                } else {
                    8191
                },
            )
        })
        .collect();
    Component {
        name,
        version: 1,
        operation,
        restrictions: "Debe ser exacto para cualquier entrada de hasta 65 536 bytes. No mantiene estado entre llamadas.",
        default_goal,
        baseline,
        reference,
        correctness_inputs,
        performance_inputs,
        activation_input: vec![5, 17, 0, 255, 127, 128, 155],
        performance: PerformancePolicy {
            minimum_gain: 0.10,
            minimum_paired_wins: 7,
        },
        observations: Vec::new(),
        legacy_state,
    }
}

fn bytes(seed: &mut u64, len: usize) -> Vec<u8> {
    (0..len).map(|_| next(seed) as u8).collect()
}

fn next(seed: &mut u64) -> u64 {
    *seed ^= *seed << 13;
    *seed ^= *seed >> 7;
    *seed ^= *seed << 17;
    *seed
}

/// Keep issuing independent requests on the same live handle during a real adaptation session.
pub fn serve_during_adaptation(
    core: &mut Core,
    goal: &str,
    provider: &mut Provider,
    attempts: u8,
    retry_from: Option<i64>,
) -> Result<Value> {
    let live = core.live();
    let finished = AtomicBool::new(false);
    let adapting = AtomicBool::new(false);
    let input: Vec<u8> = (0..=255).cycle().take(1023).collect();
    let (first_send, first_receive) = mpsc::sync_channel(0);
    thread::scope(|scope| {
        let (worker_live, worker_input, worker_finished, worker_adapting) =
            (&live, &input, &finished, &adapting);
        let worker = scope.spawn(move || -> Result<_> {
            let mut revisions = BTreeMap::new();
            let mut during_adaptation = 0;
            let first = worker_live.run(worker_input)?;
            *revisions.entry(first.revision).or_insert(0_usize) += 1;
            first_send
                .send(first)
                .map_err(|_| anyhow!("se cerró el host experimental"))?;
            while !worker_finished.load(Ordering::Acquire) {
                let started_during_adaptation = worker_adapting.load(Ordering::Acquire);
                let response = worker_live.run(worker_input)?;
                if started_during_adaptation && worker_adapting.load(Ordering::Acquire) {
                    during_adaptation += 1;
                }
                *revisions.entry(response.revision).or_default() += 1;
                thread::sleep(Duration::from_millis(2));
            }
            Ok((revisions, during_adaptation))
        });
        let session = (|| -> Result<_> {
            let before = first_receive.recv()?;
            adapting.store(true, Ordering::Release);
            let adaptation = match retry_from {
                Some(id) => core.retry_rejected(provider, attempts, id),
                None => core.adapt(goal, provider, attempts, None),
            };
            adapting.store(false, Ordering::Release);
            let after = live.run(&input)?;
            Ok((before, adaptation?, after))
        })();
        finished.store(true, Ordering::Release);
        let (revisions, during_adaptation) = worker
            .join()
            .map_err(|_| anyhow!("falló el hilo del host"))??;
        let (before, adaptation, after) = session?;
        Ok(json!({
            "process_id": std::process::id(),
            "first_host_response": before,
            "background_requests_by_revision": revisions,
            "host_requests_completed_during_adaptation": during_adaptation,
            "last_host_response": after,
            "adaptation": adaptation,
            "diagnostics": core.diagnostics()?,
        }))
    })
}

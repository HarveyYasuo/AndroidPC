use crate::sandbox::{Guest, PAGE, reference};
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::{
    hint::black_box,
    sync::atomic::{AtomicBool, Ordering},
    time::Instant,
};

const ROUNDS: usize = 9;
const REPEATS: usize = 8;
const MIN_GAIN: f64 = 0.10;

#[derive(Clone, Copy, Debug, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Workload {
    Small,
    Medium,
    Large,
}

impl Workload {
    fn size(self) -> usize {
        match self {
            Self::Small => 1_023,
            Self::Medium => 8_191,
            Self::Large => 32_767,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Benchmark {
    pub bytes: usize,
    pub baseline_ns: Vec<u64>,
    pub candidate_ns: Vec<u64>,
    pub baseline_median_ns: u64,
    pub candidate_median_ns: u64,
    pub baseline_fuel: u64,
    pub candidate_fuel: u64,
    pub paired_wins: usize,
    pub gain: f64,
    pub qualifies: bool,
}

pub fn validate(guest: &mut Guest, stop: &AtomicBool) -> Result<usize> {
    let mut cases = 0;
    let mut rng = 0x91d2_34ce_5612_cdef;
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
        for bytes in [vec![0; size], vec![255; size], random_bytes(&mut rng, size)] {
            check(guest, &bytes, stop)?;
            cases += 1;
        }
    }
    for _ in 0..32 {
        let size = (next(&mut rng) as usize) % PAGE;
        check(guest, &random_bytes(&mut rng, size), stop)?;
        cases += 1;
    }
    Ok(cases)
}

fn check(guest: &mut Guest, bytes: &[u8], stop: &AtomicBool) -> Result<()> {
    ensure!(!stop.load(Ordering::Relaxed), "adaptación detenida");
    let expected = reference(bytes);
    let (got, _) = guest.run(bytes)?;
    ensure!(
        got == expected,
        "resultado incorrecto para {} bytes (esperado {expected}, recibido {got})",
        bytes.len()
    );
    Ok(())
}

pub fn benchmark(
    base: &mut Guest,
    candidate: &mut Guest,
    workload: Workload,
    stop: &AtomicBool,
) -> Result<Benchmark> {
    let mut seed = 0x267a_5b63_0e38_13ce;
    let inputs: Vec<_> = (0..REPEATS)
        .map(|_| random_bytes(&mut seed, workload.size()))
        .collect();
    let expected: Vec<_> = inputs.iter().map(|bytes| reference(bytes)).collect();
    for _ in 0..3 {
        measure(base, &inputs, &expected, stop)?;
        measure(candidate, &inputs, &expected, stop)?;
    }

    let mut baseline_ns = Vec::with_capacity(ROUNDS);
    let mut candidate_ns = Vec::with_capacity(ROUNDS);
    let (mut baseline_fuel, mut candidate_fuel) = (0, 0);
    for round in 0..ROUNDS {
        let ((bt, bf), (ct, cf)) = if round % 2 == 0 {
            (
                measure(base, &inputs, &expected, stop)?,
                measure(candidate, &inputs, &expected, stop)?,
            )
        } else {
            let candidate_result = measure(candidate, &inputs, &expected, stop)?;
            (measure(base, &inputs, &expected, stop)?, candidate_result)
        };
        baseline_ns.push(bt);
        candidate_ns.push(ct);
        baseline_fuel = baseline_fuel.max(bf);
        candidate_fuel = candidate_fuel.max(cf);
    }
    let base = median(&baseline_ns);
    let candidate = median(&candidate_ns);
    let gain = 1.0 - candidate as f64 / base.max(1) as f64;
    let paired_wins = baseline_ns
        .iter()
        .zip(&candidate_ns)
        .filter(|(b, c)| c < b)
        .count();
    let qualifies = gain >= MIN_GAIN && paired_wins >= 7 && candidate_fuel <= baseline_fuel;
    Ok(Benchmark {
        bytes: workload.size(),
        baseline_ns,
        candidate_ns,
        baseline_median_ns: base,
        candidate_median_ns: candidate,
        baseline_fuel,
        candidate_fuel,
        paired_wins,
        gain,
        qualifies,
    })
}

fn measure(
    guest: &mut Guest,
    inputs: &[Vec<u8>],
    expected: &[u32],
    stop: &AtomicBool,
) -> Result<(u64, u64)> {
    let start = Instant::now();
    let mut max_fuel = 0;
    for (bytes, expected) in inputs.iter().zip(expected) {
        ensure!(!stop.load(Ordering::Relaxed), "adaptación detenida");
        let (result, fuel) = guest.run(black_box(bytes))?;
        ensure!(
            result == *expected,
            "salida no reproducible durante el benchmark"
        );
        max_fuel = max_fuel.max(fuel);
    }
    Ok((
        (start.elapsed().as_nanos() / inputs.len() as u128) as u64,
        max_fuel,
    ))
}

fn median(values: &[u64]) -> u64 {
    let mut sorted = values.to_vec();
    sorted.sort_unstable();
    sorted[sorted.len() / 2]
}

fn random_bytes(seed: &mut u64, len: usize) -> Vec<u8> {
    (0..len).map(|_| next(seed) as u8).collect()
}

fn next(seed: &mut u64) -> u64 {
    *seed ^= *seed << 13;
    *seed ^= *seed >> 7;
    *seed ^= *seed << 17;
    *seed
}

use crate::{component::Component, sandbox::Guest};
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::{
    fmt,
    hint::black_box,
    sync::atomic::{AtomicBool, Ordering},
    time::Instant,
};

const ROUNDS: usize = 9;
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
    #[serde(default)]
    pub input_sizes: Vec<usize>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Counterexample {
    pub length: usize,
    pub input_prefix: Vec<u8>,
    pub input_suffix: Vec<u8>,
    pub expected: u32,
    pub actual: Option<u32>,
    pub error: Option<String>,
}

impl fmt::Display for Counterexample {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            out,
            "validación fallida para {} bytes, esperado {}",
            self.length, self.expected
        )?;
        match self.actual {
            Some(actual) => write!(out, ", recibido {actual}"),
            None => write!(
                out,
                ", {}",
                self.error.as_deref().unwrap_or("sin resultado")
            ),
        }
    }
}

impl std::error::Error for Counterexample {}

pub fn validate(component: &Component, guest: &mut Guest, stop: &AtomicBool) -> Result<usize> {
    for bytes in &component.correctness_inputs {
        ensure!(!stop.load(Ordering::Relaxed), "adaptación detenida");
        checked_run(guest, bytes, (component.reference)(bytes))?;
    }
    Ok(component.correctness_inputs.len())
}

pub fn checked_run(guest: &mut Guest, bytes: &[u8], expected: u32) -> Result<(u32, u64)> {
    let (actual, error) = match guest.run(bytes) {
        Ok((result, fuel)) if result == expected => return Ok((result, fuel)),
        Ok((result, _)) => (Some(result), None),
        Err(error) => (None, Some(format!("{error:#}").chars().take(320).collect())),
    };
    let (prefix, remainder) = bytes.split_at(bytes.len().min(32));
    Err(Counterexample {
        length: bytes.len(),
        input_prefix: prefix.to_vec(),
        input_suffix: remainder[remainder.len().saturating_sub(32)..].to_vec(),
        expected,
        actual,
        error,
    }
    .into())
}

pub fn benchmark(
    component: &Component,
    base: &mut Guest,
    candidate: &mut Guest,
    stop: &AtomicBool,
) -> Result<Benchmark> {
    let inputs = &component.performance_inputs;
    let expected: Vec<_> = inputs
        .iter()
        .map(|bytes| (component.reference)(bytes))
        .collect();
    for _ in 0..3 {
        measure(base, inputs, &expected, stop)?;
        measure(candidate, inputs, &expected, stop)?;
    }

    let mut baseline_ns = Vec::with_capacity(ROUNDS);
    let mut candidate_ns = Vec::with_capacity(ROUNDS);
    let (mut baseline_fuel, mut candidate_fuel) = (0, 0);
    for round in 0..ROUNDS {
        let ((bt, bf), (ct, cf)) = if round % 2 == 0 {
            (
                measure(base, inputs, &expected, stop)?,
                measure(candidate, inputs, &expected, stop)?,
            )
        } else {
            let candidate_result = measure(candidate, inputs, &expected, stop)?;
            (measure(base, inputs, &expected, stop)?, candidate_result)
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
    let qualifies = gain >= component.performance.minimum_gain
        && paired_wins >= component.performance.minimum_paired_wins
        && candidate_fuel <= baseline_fuel;
    Ok(Benchmark {
        bytes: inputs.iter().map(Vec::len).sum::<usize>() / inputs.len(),
        input_sizes: inputs.iter().map(Vec::len).collect(),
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
        let (_, fuel) = checked_run(guest, black_box(bytes), *expected)?;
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

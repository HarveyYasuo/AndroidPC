use anyhow::{Context, Result, bail, ensure};
use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread::{self, JoinHandle},
    time::Duration,
};
use wasmparser::{Parser, Payload};
use wasmtime::{
    Config, Engine, Instance, Memory, Module, Store, StoreLimits, StoreLimitsBuilder, TypedFunc,
};

pub const PAGE: usize = 65_536;
pub const MAX_WAT: usize = 16_384;
const FUEL: u64 = 2_000_000;

pub const BASELINE: &str = r#"(module
  (memory (export "memory") 1 1)
  (func (export "run") (param $n i32) (result i32)
    (local $i i32) (local $sum i32)
    (block $end (loop $next
      (br_if $end (i32.ge_u (local.get $i) (local.get $n)))
      (local.set $sum (i32.add (local.get $sum) (i32.load8_u (local.get $i))))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br $next)))
    (local.get $sum)))"#;

pub struct Sandbox {
    engine: Engine,
    stop: Arc<AtomicBool>,
    clock: Option<JoinHandle<()>>,
}

impl Sandbox {
    pub fn new() -> Result<Self> {
        let mut config = Config::new();
        config
            .consume_fuel(true)
            .epoch_interruption(true)
            .max_wasm_stack(64 * 1024);
        let engine = Engine::new(&config)?;
        let stop = Arc::new(AtomicBool::new(false));
        let clock_engine = engine.clone();
        let clock_stop = stop.clone();
        let clock = thread::Builder::new()
            .name("are-wasm-deadline".into())
            .spawn(move || {
                while !clock_stop.load(Ordering::Relaxed) {
                    thread::sleep(Duration::from_millis(10));
                    clock_engine.increment_epoch();
                }
            })?;
        Ok(Self {
            engine,
            stop,
            clock: Some(clock),
        })
    }

    pub fn load(&self, source: &str) -> Result<Guest> {
        ensure!(
            !source.is_empty() && source.len() <= MAX_WAT,
            "tamaño WAT fuera del límite"
        );
        // Bound nesting before entering the text parser, even for untrusted malformed text.
        let mut depth = 0_u32;
        for byte in source.bytes() {
            match byte {
                b'(' => {
                    depth += 1;
                    ensure!(depth <= 64, "WAT demasiado anidado");
                }
                b')' => depth = depth.saturating_sub(1),
                _ => {}
            }
        }
        let bytes = wat::parse_str(source).map_err(|_| anyhow::anyhow!("WAT inválido"))?;
        ensure!(bytes.len() <= MAX_WAT, "Wasm fuera del límite");
        check_sections(&bytes)?;
        let module = Module::new(&self.engine, &bytes)
            .map_err(anyhow::Error::from)
            .context("validación Wasm")?;
        ensure!(
            module.imports().len() == 0,
            "las importaciones están prohibidas"
        );
        let exports = module
            .exports()
            .map(|export| export.name().to_owned())
            .collect::<Vec<_>>();
        ensure!(
            exports.len() == 2
                && exports.iter().any(|name| name == "run")
                && exports.iter().any(|name| name == "memory"),
            "se requieren solo run y memory"
        );
        let mut store = Store::new(
            &self.engine,
            StoreLimitsBuilder::new()
                .memory_size(PAGE)
                .instances(1)
                .memories(1)
                .tables(0)
                .trap_on_grow_failure(true)
                .build(),
        );
        store.limiter(|limits| limits);
        store.set_epoch_deadline(3);
        store.set_fuel(FUEL)?;
        let guest = Instance::new(&mut store, &module, &[])
            .map_err(anyhow::Error::from)
            .context("instanciación aislada")?;
        let memory = guest
            .get_memory(&mut store, "memory")
            .context("memory no es memoria lineal")?;
        let run = guest
            .get_typed_func::<i32, i32>(&mut store, "run")
            .map_err(anyhow::Error::from)
            .context("se requiere run(i32) -> i32")?;
        Ok(Guest { store, memory, run })
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(clock) = self.clock.take() {
            let _ = clock.join();
        }
    }
}

fn check_sections(bytes: &[u8]) -> Result<()> {
    let mut has_memory = false;
    for item in Parser::new(0).parse_all(bytes) {
        match item? {
            Payload::Version {
                encoding: wasmparser::Encoding::Module,
                ..
            }
            | Payload::ExportSection(_)
            | Payload::End(_) => {}
            Payload::TypeSection(types) if types.count() <= 8 => {}
            Payload::FunctionSection(functions) if functions.count() <= 8 => {}
            Payload::CodeSectionStart { count, .. } if count <= 8 => {}
            Payload::CodeSectionEntry(body) if body.range().end - body.range().start <= 2048 => {
                let mut locals = 0_u32;
                for entry in body.get_locals_reader()? {
                    locals = locals.saturating_add(entry?.0);
                    ensure!(locals <= 32, "demasiados locales Wasm");
                }
            }
            Payload::MemorySection(section) if section.count() == 1 => {
                let memory = section.into_iter().next().context("memoria ausente")??;
                ensure!(
                    memory.initial == 1
                        && memory.maximum == Some(1)
                        && !memory.shared
                        && !memory.memory64
                        && memory.page_size_log2.is_none(),
                    "memory debe tener exactamente una página de 64 KiB"
                );
                has_memory = true;
            }
            Payload::CustomSection(section) if section.name() == "name" => {}
            _ => bail!(
                "sección Wasm prohibida o fuera del límite (imports, start, datos y tablas incluidos)"
            ),
        }
    }
    ensure!(has_memory, "falta memoria declarada");
    Ok(())
}

pub struct Guest {
    store: Store<StoreLimits>,
    memory: Memory,
    run: TypedFunc<i32, i32>,
}

impl Guest {
    pub fn run(&mut self, bytes: &[u8]) -> Result<(u32, u64)> {
        ensure!(bytes.len() <= PAGE, "entrada mayor que una página");
        self.memory.write(&mut self.store, 0, bytes)?;
        self.store.set_fuel(FUEL)?;
        self.store.set_epoch_deadline(3);
        let value = self
            .run
            .call(&mut self.store, bytes.len() as i32)
            .map_err(anyhow::Error::from)
            .context("trampa o límite Wasm")?;
        Ok((value as u32, FUEL - self.store.get_fuel()?))
    }
}

pub fn reference(bytes: &[u8]) -> u32 {
    bytes.iter().map(|&byte| u32::from(byte)).sum()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::experiment::validate;

    #[test]
    fn rejects_invalid_wat_and_host_capabilities() {
        let sandbox = Sandbox::new().unwrap();
        for source in [
            "(module (",
            r#"(module (memory (export "memory") 1 2) (func (export "run") (param i32) (result i32) (i32.const 0)))"#,
            r#"(module (import "wasi_snapshot_preview1" "proc_exit" (func (param i32))) (memory 1 1))"#,
            r#"(module (memory 1 1) (func) (start 0))"#,
            r#"(module (memory (export "memory") 1 1) (func (export "run") (param i64) (result i32) (i32.const 0)))"#,
        ] {
            assert!(sandbox.load(source).is_err(), "{source}");
        }
    }

    #[test]
    fn runaway_and_wrong_pixel_modules_do_not_pass() {
        let sandbox = Sandbox::new().unwrap();
        let mut loop_guest = sandbox
            .load(
                r#"(module (memory (export "memory") 1 1)
          (func (export "run") (param i32) (result i32) (loop $again (br $again)) (i32.const 0)))"#,
            )
            .unwrap();
        assert!(loop_guest.run(&[1]).is_err());
        let mut wrong = sandbox
            .load(
                r#"(module (memory (export "memory") 1 1)
          (func (export "run") (param i32) (result i32) (i32.const 0)))"#,
            )
            .unwrap();
        assert!(validate(&mut wrong, &AtomicBool::new(false)).is_err());
        let mut base = sandbox.load(BASELINE).unwrap();
        assert_eq!(base.run(&[1, 2, 3]).unwrap().0, 6);
    }
}

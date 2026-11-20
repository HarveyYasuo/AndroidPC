use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sysinfo::{ProcessRefreshKind, ProcessesToUpdate, System, get_current_pid};

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct GpuFact {
    pub name: String,
    pub api: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Environment {
    pub adapter: String,
    pub architecture: String,
    pub os: String,
    pub os_version: Option<String>,
    pub cpu: String,
    pub logical_cpus: usize,
    pub cpu_features: Vec<String>,
    pub memory_total_bytes: u64,
    pub memory_available_bytes: u64,
    pub graphics: Vec<GpuFact>,
}

pub trait EnvironmentAdapter {
    fn discover(&self) -> anyhow::Result<Environment>;
}

pub struct LocalEnvironment;

impl EnvironmentAdapter for LocalEnvironment {
    fn discover(&self) -> anyhow::Result<Environment> {
        let mut system = System::new()?;
        system.refresh_cpu_list(sysinfo::CpuRefreshKind::nothing());
        system.refresh_memory();
        Ok(Environment {
            adapter: "local".into(),
            architecture: std::env::consts::ARCH.into(),
            os: System::name().unwrap_or_else(|_| std::env::consts::OS.into()),
            os_version: System::os_version().ok(),
            cpu: system
                .cpus()
                .first()
                .map(|cpu| cpu.brand().into())
                .unwrap_or_default(),
            logical_cpus: system.cpus().len(),
            cpu_features: cpu_features(),
            memory_total_bytes: system.total_memory(),
            memory_available_bytes: system.available_memory(),
            graphics: graphics(),
        })
    }
}

pub struct SimulatedEnvironment;

impl EnvironmentAdapter for SimulatedEnvironment {
    fn discover(&self) -> anyhow::Result<Environment> {
        Ok(Environment {
            adapter: "simulated".into(),
            architecture: "aarch64".into(),
            os: "Android (simulado)".into(),
            os_version: Some("14".into()),
            cpu: "ARM de prueba".into(),
            logical_cpus: 8,
            cpu_features: vec!["neon".into()],
            memory_total_bytes: 8 * 1024 * 1024 * 1024,
            memory_available_bytes: 3 * 1024 * 1024 * 1024,
            graphics: vec![GpuFact {
                name: "GPU sintética".into(),
                api: "Vulkan simulado".into(),
            }],
        })
    }
}

impl Environment {
    pub fn profile(&self) -> String {
        let stable = serde_json::json!({
            "adapter": self.adapter, "arch": self.architecture, "os": self.os,
            "os_version": self.os_version, "cpu": self.cpu, "logical_cpus": self.logical_cpus,
            "features": self.cpu_features, "ram": self.memory_total_bytes, "graphics": self.graphics,
        });
        format!("{:x}", Sha256::digest(stable.to_string()))
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub struct ProcessSample {
    pub rss_bytes: Option<u64>,
    pub accumulated_cpu_ms: Option<u64>,
}

pub fn process_sample() -> ProcessSample {
    let mut sample = ProcessSample {
        rss_bytes: None,
        accumulated_cpu_ms: None,
    };
    if let (Ok(pid), Ok(mut system)) = (get_current_pid(), System::new()) {
        system.refresh_processes_specifics(
            ProcessesToUpdate::Some(&[pid]),
            true,
            ProcessRefreshKind::nothing().with_cpu().with_memory(),
        );
        if let Some(process) = system.process(pid) {
            sample.rss_bytes = Some(process.memory());
            sample.accumulated_cpu_ms = Some(process.accumulated_cpu_time());
        }
    }
    sample
}

fn cpu_features() -> Vec<String> {
    #[allow(unused_mut)]
    let mut features = Vec::new();
    #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
    for (name, supported) in [
        ("sse2", std::is_x86_feature_detected!("sse2")),
        ("sse4.2", std::is_x86_feature_detected!("sse4.2")),
        ("avx", std::is_x86_feature_detected!("avx")),
        ("avx2", std::is_x86_feature_detected!("avx2")),
    ] {
        if supported {
            features.push(name.into());
        }
    }
    #[cfg(target_arch = "aarch64")]
    if std::arch::is_aarch64_feature_detected!("neon") {
        features.push("neon".into());
    }
    features
}

#[cfg(windows)]
fn graphics() -> Vec<GpuFact> {
    use windows::Win32::Graphics::Dxgi::{
        CreateDXGIFactory1, DXGI_ADAPTER_FLAG_SOFTWARE, IDXGIFactory1,
    };
    let mut facts = Vec::new();
    // DXGI owns the COM handles. Only adapter names are read; LUIDs are discarded.
    unsafe {
        if let Ok(factory) = CreateDXGIFactory1::<IDXGIFactory1>() {
            for number in 0..16 {
                let Ok(adapter) = factory.EnumAdapters1(number) else {
                    break;
                };
                let Ok(desc) = adapter.GetDesc1() else {
                    continue;
                };
                if desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE.0 as u32 == 0 {
                    let len = desc
                        .Description
                        .iter()
                        .position(|&unit| unit == 0)
                        .unwrap_or(desc.Description.len());
                    facts.push(GpuFact {
                        name: String::from_utf16_lossy(&desc.Description[..len]),
                        api: "DXGI (inventario)".into(),
                    });
                }
            }
        }
    }
    facts.sort_by(|a, b| a.name.cmp(&b.name));
    facts
}

#[cfg(not(windows))]
fn graphics() -> Vec<GpuFact> {
    Vec::new()
}

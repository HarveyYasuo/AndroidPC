use crate::{
    cloud::Lease,
    gpu_agent::{Adb, Backend, Observation, Probe},
};
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use std::{
    fs::File,
    io::{BufRead, BufReader, Read},
    path::{Path, PathBuf},
    time::Duration,
};

struct DeviceClient {
    client: reqwest::blocking::Client,
    endpoint: String,
    token: String,
}

impl DeviceClient {
    fn connect(port: u16, id: &str) -> Result<Self> {
        Self::with_token(
            port,
            id,
            rpassword::prompt_password("Token temporal de la sesión QA: ")?,
        )
    }

    fn with_token(port: u16, id: &str, token: String) -> Result<Self> {
        ensure!(
            id.len() == 32 && id.bytes().all(|c| c.is_ascii_hexdigit()),
            "ID inválido"
        );
        ensure!(
            token.len() == 64 && token.bytes().all(|c| c.is_ascii_hexdigit()),
            "token inválido"
        );
        let client = reqwest::blocking::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(90))
            .build()?;
        Ok(Self {
            client,
            endpoint: format!("http://127.0.0.1:{port}/v1/device/{id}"),
            token,
        })
    }
    fn send(&self, operation: &str, input: Value) -> Result<Value> {
        let response = self
            .client
            .post(format!("{}/{operation}", self.endpoint))
            .bearer_auth(&self.token)
            .json(&input)
            .send()?;
        ensure!(
            response.status().is_success(),
            "el coordinador respondió HTTP {}",
            response.status()
        );
        let reply: Value = serde_json::from_reader(response.take(16 * 1024))?;
        ensure!(reply["schema"] == 1, "versión de protocolo inesperada");
        Ok(reply)
    }

    fn record(&self, lease: Lease, evidence: &Value) -> Result<Value> {
        self.send("observe",json!({"schema":1,"sequence":lease.sequence,"nonce":lease.nonce,"action":lease.action,"evidence":evidence}))
    }
}

pub(crate) fn adb(
    port: u16,
    id: &str,
    executable: PathBuf,
    target: String,
    token_stdin: bool,
) -> Result<Value> {
    ensure!(
        executable.is_file()
            && !target.is_empty()
            && target.len() <= 128
            && target
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._:-".contains(&b)),
        "ejecutor ADB inválido"
    );
    let executor = Adb { executable, target };
    let client = if token_stdin {
        let mut input = String::new();
        std::io::stdin()
            .lock()
            .take(68)
            .read_to_string(&mut input)?;
        ensure!(input.len() <= 66, "token inválido");
        DeviceClient::with_token(port, id, input.trim_end_matches(['\r', '\n']).to_owned())?
    } else {
        DeviceClient::connect(port, id)?
    };
    let deadline = std::time::Instant::now() + Duration::from_secs(44 * 60);
    let mut observations = Vec::new();
    let mut proof_observation = None;
    while std::time::Instant::now() < deadline {
        let reply = client.send("next", json!({}))?;
        if reply["state"] == "waiting" {
            std::thread::sleep(Duration::from_secs(1));
            continue;
        }
        if reply["state"] != "active" {
            return Ok(adb_report(reply, &observations, proof_observation));
        }
        let lease: Lease = serde_json::from_value(reply["pending"].clone())?;
        let evidence = executor
            .run(lease.action, &lease.nonce)
            .unwrap_or_else(|_| json!({"outcome":"blocked","failure_kind":"probe"}));
        if evidence["dxvk_observed_version"] == "3.0.2"
            && crate::cloud_route::confirms(&observations, lease.action, &evidence)
        {
            proof_observation = Some(observations.len());
        }
        let action = lease.action;
        let receipt = client.record(lease, &evidence)?;
        observations.push(Observation { action, evidence });
        if receipt["state"] != "active" {
            return Ok(adb_report(receipt, &observations, proof_observation));
        }
    }
    anyhow::bail!("venció el plazo del cliente ADB")
}

fn adb_report(
    mut reply: Value,
    observations: &[Observation],
    proof_observation: Option<usize>,
) -> Value {
    let verification = (reply["state"] == "presentation_reported")
        .then_some(proof_observation)
        .flatten();
    reply["adb_validation"] = json!({
        "status": if verification.is_some() { "verified_physical_d3d11_xvfb" } else { "incomplete" },
        "proof_observation": verification,
        "observations": observations,
    });
    reply
}

pub(crate) fn batch_plan(port: u16, id: &str) -> Result<Value> {
    let client = DeviceClient::connect(port, id)?;
    let reply = client.send("next", json!({}))?;
    let Some(pending) = reply.get("pending").filter(|v| v.is_object()) else {
        return Ok(reply);
    };
    let lease: Lease = serde_json::from_value(pending.clone())?;
    Ok(json!({"ticket":lease,"firebase_environment_variables":{
       "class":"com.harvey.pcruntimeparaandroid.AreGpuTest#probe",
       "areBatch":"true","areNonce":lease.nonce,"areOperation":lease.action.probe.id(),
       "areDriver":lease.action.driver.id(),"areImmediate":lease.action.immediate.to_string(),
       "areProvision":(lease.action.probe==Probe::PrepareRuntime).to_string()
    }}))
}

pub(crate) fn batch_record(port: u16, id: &str, ticket: &Path, log: &Path) -> Result<Value> {
    let ticket: Value = serde_json::from_reader(File::open(ticket)?.take(16 * 1024))?;
    let lease: Lease = serde_json::from_value(ticket["ticket"].clone())?;
    let evidence = crate::cloud_device::read_batch_log(log, &lease)?;
    DeviceClient::connect(port, id)?.record(lease, &evidence)
}

fn read_batch_log(log: &Path, lease: &Lease) -> Result<Value> {
    const LIMIT: u64 = 64 * 1024 * 1024;
    let file = File::open(log)?;
    ensure!(
        file.metadata()?.len() <= LIMIT,
        "extrae del Logcat las líneas ARE_GPU_BATCH y vuelve a importar"
    );
    let mut receipt = None;
    for line in BufReader::new(file.take(LIMIT + 1)).split(b'\n') {
        let line = line?;
        if line.len() > 16 * 1024 {
            continue;
        }
        let line = String::from_utf8_lossy(&line);
        let Some((_, candidate)) = line.split_once("ARE_GPU_BATCH ") else {
            continue;
        };
        let Ok(data) = serde_json::from_str::<Value>(candidate) else {
            continue;
        };
        if data["schema"] == 1
            && data["nonce"] == lease.nonce
            && data["operation"] == lease.action.probe.id()
            && data["driver"] == lease.action.driver.id()
            && data["immediate"] == lease.action.immediate
        {
            ensure!(receipt.is_none(), "el Logcat contiene recibos duplicados");
            receipt = Some(data);
        }
    }
    receipt.context("el Logcat carece del recibo solicitado")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gpu_agent::{Action, Driver};

    #[test]
    fn imports_only_the_matching_batch_receipt() -> Result<()> {
        let directory = tempfile::tempdir()?;
        let log = directory.path().join("batch.txt");
        let lease = Lease {
            issued_ms: 0,
            sequence: 1,
            nonce: "ab01ab01ab01ab01".into(),
            expires_ms: 0,
            action: Action::new(Probe::ProotInventory, Driver::Default),
        };
        let receipt = json!({"schema":1,"nonce":lease.nonce,"operation":"proot_inventory","driver":"default","immediate":false,"outcome":"passed"});
        std::fs::write(
            &log,
            format!("Other log\nARE_GPU_BATCH {{}}\nARE_GPU_BATCH {receipt}\n"),
        )?;
        assert_eq!(read_batch_log(&log, &lease)?, receipt);
        std::fs::write(
            &log,
            format!("ARE_GPU_BATCH {receipt}\nARE_GPU_BATCH {receipt}\n"),
        )?;
        assert!(read_batch_log(&log, &lease).is_err());
        Ok(())
    }
}

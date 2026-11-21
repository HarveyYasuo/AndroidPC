use anyhow::{Context, Result, ensure};
use clap::Subcommand;
use serde_json::{Value, json};

pub(crate) const DEFAULT_MODEL: &str = "deepseek-flash";

#[derive(Subcommand)]
pub enum Command {
    Register,
    Status {
        #[arg(long, default_value = DEFAULT_MODEL)]
        model: String,
    },
    Replace,
    Revoke,
    Check {
        #[arg(long, default_value = DEFAULT_MODEL)]
        model: String,
    },
}

pub fn execute(command: Command) -> Result<Value> {
    match command {
        Command::Status { model } => return diagnostic(model, false),
        Command::Register | Command::Replace => {
            let exists = load()?.is_some();
            ensure!(
                exists == matches!(command, Command::Replace),
                "usa register para una clave nueva o replace para sustituirla"
            );
            let input = rpassword::prompt_password("Clave DeepSeek: ")?;
            let key = input.trim();
            ensure!(
                key.len() >= 20 && key.len() <= 256 && key.bytes().all(|c| c.is_ascii_graphic()),
                "formato de clave inválido"
            );
            vault::store(key)?;
        }
        Command::Revoke => {
            vault::remove()?;
            return Ok(json!({"configured":false}));
        }
        Command::Check { model } => return diagnostic(model, true),
    }
    Ok(json!({"configured":true}))
}

fn diagnostic(model: String, connect: bool) -> Result<Value> {
    ensure!(
        !model.is_empty()
            && model.len() <= 100
            && model
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"-_.".contains(&c)),
        "nombre de modelo inválido"
    );
    let output = |authentication: &str, connectivity: &str, error: Option<String>| {
        json!({"provider":"deepseek","model":model,"authentication":authentication,
            "connectivity":connectivity,"error":error})
    };
    let key = match load() {
        Ok(Some(key)) => key,
        Ok(None) => return Ok(output("not_configured", "not_tested", None)),
        Err(_) => {
            return Ok(output(
                "unknown",
                "not_tested",
                Some("credential_store_unavailable".into()),
            ));
        }
    };
    if !connect {
        return Ok(output("configured_unverified", "not_tested", None));
    }
    let response = reqwest::blocking::Client::builder()
        .no_proxy()
        .timeout(std::time::Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .context("no se pudo inicializar HTTPS")?
        .get("https://api.deepseek.com/models")
        .bearer_auth(key)
        .send();
    Ok(match response {
        Ok(response) if response.status().is_success() => {
            output("authenticated", "reachable", None)
        }
        Ok(response) => {
            let http = response.status().as_u16();
            let status = if matches!(http, 401 | 403) {
                "rejected"
            } else {
                "unknown"
            };
            output(status, "reachable", Some(format!("http_{http}")))
        }
        Err(error) if error.is_timeout() => {
            output("unknown", "unreachable", Some("timeout".into()))
        }
        Err(_) => output("unknown", "unreachable", Some("connection_failed".into())),
    })
}

pub(crate) fn load() -> Result<Option<String>> {
    vault::load()
}

#[cfg(windows)]
mod vault {
    use anyhow::{Result, ensure};
    use windows::{
        Win32::Security::Credentials::{
            CRED_PERSIST_LOCAL_MACHINE, CRED_TYPE_GENERIC, CREDENTIALW, CredDeleteW, CredFree,
            CredReadW, CredWriteW,
        },
        core::{PWSTR, w},
    };

    // Separate target from any credentials already used by AndroidPC or ARE CLI.
    const TARGET: windows::core::PCWSTR = w!("ARE Genesis Cloud/DeepSeek");

    pub fn load() -> Result<Option<String>> {
        read(TARGET)
    }

    fn read(target: windows::core::PCWSTR) -> Result<Option<String>> {
        let mut credential = std::ptr::null_mut();
        if let Err(error) = unsafe { CredReadW(target, CRED_TYPE_GENERIC, None, &mut credential) } {
            if error.code().0 as u32 == 0x80070490 {
                return Ok(None);
            }
            return Err(error.into());
        }
        let value = unsafe {
            let value = &*credential;
            let result = if value.CredentialBlob.is_null()
                || !(20..=256).contains(&value.CredentialBlobSize)
            {
                None
            } else {
                let bytes = std::slice::from_raw_parts(
                    value.CredentialBlob,
                    value.CredentialBlobSize as usize,
                );
                std::str::from_utf8(bytes).ok().map(str::to_owned)
            };
            CredFree(credential.cast());
            result
        };
        ensure!(value.is_some(), "la credencial Cloud está dañada");
        Ok(value)
    }

    pub fn store(key: &str) -> Result<()> {
        write(TARGET, key)
    }

    fn write(target: windows::core::PCWSTR, key: &str) -> Result<()> {
        let credential = CREDENTIALW {
            Type: CRED_TYPE_GENERIC,
            TargetName: PWSTR(target.as_ptr().cast_mut()),
            CredentialBlobSize: key.len() as u32,
            CredentialBlob: key.as_ptr().cast_mut(),
            Persist: CRED_PERSIST_LOCAL_MACHINE,
            ..Default::default()
        };
        unsafe { CredWriteW(&credential, 0) }?;
        Ok(())
    }

    pub fn remove() -> Result<()> {
        unsafe { CredDeleteW(TARGET, CRED_TYPE_GENERIC, None) }?;
        Ok(())
    }

    #[test]
    fn credential_manager_reuses_and_removes_only_the_temporary_fixture() -> Result<()> {
        let mut nonce = [0; 16];
        getrandom::fill(&mut nonce).map_err(|_| anyhow::anyhow!("no hay aleatoriedad"))?;
        let name: Vec<_> = format!("ARE Genesis Cloud Test/{:032x}", u128::from_le_bytes(nonce))
            .encode_utf16()
            .chain([0])
            .collect();
        let target = windows::core::PCWSTR(name.as_ptr());
        ensure!(read(target)?.is_none());
        let check = (|| -> Result<()> {
            write(target, "synthetic-fixture-value-first")?;
            ensure!(read(target)?.as_deref() == Some("synthetic-fixture-value-first"));
            write(target, "synthetic-fixture-value-replaced")?;
            ensure!(read(target)?.as_deref() == Some("synthetic-fixture-value-replaced"));
            Ok(())
        })();
        let removed = unsafe { CredDeleteW(target, CRED_TYPE_GENERIC, None) };
        check?;
        removed?;
        ensure!(read(target)?.is_none());
        Ok(())
    }
}

#[cfg(not(windows))]
mod vault {
    use anyhow::{Result, bail};
    pub fn load() -> Result<Option<String>> {
        bail!("Credential Manager requiere Windows")
    }
    pub fn store(_: &str) -> Result<()> {
        bail!("Credential Manager requiere Windows")
    }
    pub fn remove() -> Result<()> {
        bail!("Credential Manager requiere Windows")
    }
}

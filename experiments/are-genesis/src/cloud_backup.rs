use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, OpenFlags};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read},
    path::Path,
};

const DB: &str = "experience.sqlite3";
const MANIFEST: &str = "manifest.json";

fn digest(path: &Path) -> Result<String> {
    let mut file = File::open(path)?;
    let mut hash = Sha256::new();
    io::copy(&mut file, &mut hash)?;
    Ok(format!("{:x}", hash.finalize()))
}

fn validate(db: &Connection) -> Result<()> {
    let check: String = db.query_row("PRAGMA quick_check(1)", [], |row| row.get(0))?;
    ensure!(check == "ok", "SQLite no pasó quick_check");
    Ok(())
}

pub(crate) fn export(state: &Path, backup: &Path) -> Result<Value> {
    let source = Connection::open_with_flags(state.join(DB), OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    fs::create_dir(backup).context("indica un directorio de respaldo nuevo")?;
    let file = backup.join(DB);
    source.backup("main", &file, None::<fn(rusqlite::backup::Progress)>)?;
    let snapshot = Connection::open(&file)?;
    let exists: bool = snapshot.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='cloud_sessions_v1')", [], |row| row.get(0))?;
    if exists {
        snapshot.execute("UPDATE cloud_sessions_v1 SET payload=json_set(payload,'$.route.resume_after_ms',max(coalesce(json_extract(payload,'$.route.resume_after_ms'),0),json_extract(payload,'$.pending.expires_ms'))) WHERE json_type(payload,'$.route')='object' AND json_type(payload,'$.pending')='object'", [])?;
        snapshot.execute("UPDATE cloud_sessions_v1 SET token_hash='', active=0, payload=json_set(payload,'$.state',CASE WHEN json_extract(payload,'$.state')='active' THEN 'restored_inactive' ELSE json_extract(payload,'$.state') END,'$.pending',json('null'),'$.planning_until_ms',0)", [])?;
        snapshot.execute_batch("VACUUM")?;
    }
    validate(&snapshot)?;
    drop(snapshot);
    let manifest = json!({"schema":1,"sha256":digest(&file)?,"file":DB});
    serde_json::to_writer_pretty(File::create_new(backup.join(MANIFEST))?, &manifest)?;
    Ok(manifest)
}

pub(crate) fn restore(state: &Path, backup: &Path) -> Result<Value> {
    let manifest: Value = serde_json::from_reader(File::open(backup.join(MANIFEST))?.take(4_096))?;
    let source = backup.join(DB);
    ensure!(
        manifest["schema"] == 1 && manifest["file"] == DB && manifest["sha256"] == digest(&source)?,
        "respaldo inválido o modificado"
    );
    let db = Connection::open_with_flags(&source, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    validate(&db)?;
    drop(db);
    fs::create_dir_all(state)?;
    let lock = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(state.join("session.lock"))?;
    lock.try_lock()
        .context("el estado de destino está en uso")?;
    let destination = state.join(DB);
    let mut output = File::create_new(&destination).context("la memoria de destino ya existe")?;
    let copied = (|| -> Result<()> {
        io::copy(&mut File::open(source)?, &mut output)?;
        output.sync_all()?;
        ensure!(
            manifest["sha256"] == digest(&destination)?,
            "el respaldo cambió mientras se copiaba"
        );
        Ok(())
    })();
    drop(output);
    if let Err(error) = copied {
        fs::remove_file(destination).context("no se pudo retirar la copia fallida")?;
        return Err(error);
    }
    Ok(json!({"restored":true,"sha256":manifest["sha256"],"device_tokens_restored":false}))
}

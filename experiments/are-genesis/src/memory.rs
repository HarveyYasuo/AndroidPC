use crate::{
    environment::{Environment, ProcessSample},
    experiment::{Benchmark, Counterexample},
    provider::{ModelCall, Plan, Review},
};
use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions},
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct Checkpoint {
    pub active: Option<String>,
    pub previous: Option<String>,
    pub revision: i64,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum Outcome {
    Running,
    Rejected,
    Accepted,
    Cancelled,
    Interrupted,
}

impl Outcome {
    fn label(self) -> &'static str {
        match self {
            Self::Running => "running",
            Self::Rejected => "rejected",
            Self::Accepted => "accepted",
            Self::Cancelled => "cancelled",
            Self::Interrupted => "interrupted",
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Record {
    pub id: i64,
    pub profile: String,
    pub environment: Environment,
    pub started_ms: u64,
    pub core: String,
    pub runtime: String,
    pub objective: String,
    pub provider: String,
    pub model: String,
    pub baseline: String,
    pub resumed_from: Option<i64>,
    #[serde(default)]
    pub retry_of: Option<i64>,
    #[serde(default)]
    pub investigation: Vec<InvestigationRound>,
    #[serde(default)]
    pub failure: Option<Failure>,
    pub plan: Option<Plan>,
    pub wat: Option<String>,
    pub hash: Option<String>,
    pub correctness_cases: usize,
    pub benchmark: Option<Benchmark>,
    pub review: Option<Review>,
    pub model_calls: Vec<ModelCall>,
    pub before: ProcessSample,
    pub after: Option<ProcessSample>,
    pub duration_ms: u64,
    pub activation_ms: Option<u64>,
    pub outcome: Outcome,
    pub reason: String,
    pub checkpoint_revision: i64,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct InvestigationRound {
    pub plan: Plan,
    pub observations: serde_json::Map<String, serde_json::Value>,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Failure {
    pub phase: String,
    pub technical_error: String,
    pub counterexample: Option<Counterexample>,
}

#[derive(Debug, Serialize)]
pub struct Maintenance {
    pub at_ms: u64,
    pub action: String,
    pub reason: String,
    pub revision: i64,
    pub elapsed_ms: u64,
}

pub struct Memory {
    db: Connection,
    _lock: File,
}

impl Memory {
    pub fn open(directory: &Path) -> Result<Self> {
        fs::create_dir_all(directory)?;
        let lock = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(false)
            .open(directory.join("session.lock"))?;
        lock.try_lock()
            .context("el directorio de estado está en uso por otro proceso")?;
        let db = Connection::open(directory.join("experience.sqlite3"))?;
        db.busy_timeout(Duration::from_secs(3))?;
        db.execute_batch("
            PRAGMA synchronous = FULL;
            CREATE TABLE IF NOT EXISTS checkpoint (
                profile TEXT PRIMARY KEY NOT NULL, active TEXT, previous TEXT, revision INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS artifacts (
                digest TEXT PRIMARY KEY NOT NULL, wat TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS experiments (
                id INTEGER PRIMARY KEY, profile TEXT NOT NULL, status TEXT NOT NULL, report TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS maintenance (
                id INTEGER PRIMARY KEY, profile TEXT NOT NULL, report TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS experiments_by_profile ON experiments(profile, id DESC);
            CREATE TABLE IF NOT EXISTS androidpc_runs (
                id TEXT PRIMARY KEY NOT NULL, hardware_profile TEXT, qa_build TEXT,
                reference_eligible INTEGER NOT NULL, imported_ms INTEGER NOT NULL,
                report TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS androidpc_references
                ON androidpc_runs(hardware_profile, qa_build, imported_ms DESC)
                WHERE reference_eligible = 1;
            CREATE TABLE IF NOT EXISTS gpu_agent_runs (
                id TEXT PRIMARY KEY NOT NULL, report TEXT NOT NULL
            );
        ")?;
        Ok(Self { db, _lock: lock })
    }

    pub fn save_gpu_agent_run(&self, id: &str, report: &impl Serialize) -> Result<()> {
        self.db.execute(
            "INSERT INTO gpu_agent_runs(id, report) VALUES (?1, ?2)
             ON CONFLICT(id) DO UPDATE SET report = excluded.report",
            params![id, serde_json::to_string(report)?],
        )?;
        Ok(())
    }

    pub fn gpu_agent_run<T: serde::de::DeserializeOwned>(&self, id: &str) -> Result<Option<T>> {
        let payload = self
            .db
            .query_row(
                "SELECT report FROM gpu_agent_runs WHERE id = ?1",
                [id],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        payload
            .map(|report| serde_json::from_str(&report).map_err(Into::into))
            .transpose()
    }

    pub fn record_androidpc(
        &self,
        id: &str,
        profile: Option<&str>,
        qa_build: Option<&str>,
        reference_eligible: bool,
        imported_ms: u64,
        report: &impl Serialize,
    ) -> Result<bool> {
        let rows = self.db.execute(
            "INSERT INTO androidpc_runs(id, hardware_profile, qa_build, reference_eligible, imported_ms, report)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT(id) DO NOTHING",
            params![id, profile, qa_build, reference_eligible, i64::try_from(imported_ms)?, serde_json::to_string(report)?],
        )?;
        Ok(rows == 1)
    }

    pub fn androidpc_history(&self, limit: u16) -> Result<Vec<serde_json::Value>> {
        let mut query = self
            .db
            .prepare("SELECT report FROM androidpc_runs ORDER BY imported_ms DESC, id LIMIT ?1")?;
        query
            .query_map([limit], |row| row.get::<_, String>(0))?
            .map(|report| Ok(serde_json::from_str(&report?)?))
            .collect()
    }

    pub fn androidpc_reference_payloads(
        &self,
        profile: &str,
        build: &str,
        exclude: &str,
    ) -> Result<Vec<String>> {
        let mut query = self.db.prepare(
            "SELECT report FROM androidpc_runs
             WHERE hardware_profile = ?1 AND qa_build = ?2 AND id != ?3 AND reference_eligible = 1
             ORDER BY imported_ms DESC, id LIMIT 50",
        )?;
        Ok(query
            .query_map([profile, build, exclude], |row| row.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?)
    }

    pub fn checkpoint(&self, profile: &str) -> Result<Checkpoint> {
        Ok(self
            .db
            .query_row(
                "SELECT active, previous, revision FROM checkpoint WHERE profile = ?1",
                [profile],
                |row| {
                    Ok(Checkpoint {
                        active: row.get(0)?,
                        previous: row.get(1)?,
                        revision: row.get(2)?,
                    })
                },
            )
            .optional()?
            .unwrap_or_default())
    }

    pub fn artifact(&self, digest: &str) -> Result<String> {
        let wat: String = self
            .db
            .query_row(
                "SELECT wat FROM artifacts WHERE digest = ?1",
                [digest],
                |row| row.get(0),
            )
            .context("artefacto de checkpoint ausente")?;
        ensure!(
            hash(&wat) == digest,
            "hash del artefacto de checkpoint incorrecto"
        );
        Ok(wat)
    }

    pub fn begin(&mut self, record: &mut Record) -> Result<()> {
        let tx = self.db.transaction()?;
        tx.execute(
            "INSERT INTO experiments(profile, status, report) VALUES(?1, 'running', '')",
            [&record.profile],
        )?;
        record.id = tx.last_insert_rowid();
        tx.execute(
            "UPDATE experiments SET report = ?1 WHERE id = ?2",
            params![serde_json::to_string(record)?, record.id],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn progress(&self, record: &Record) -> Result<()> {
        ensure!(
            self.db.execute(
                "UPDATE experiments SET report = ?1 WHERE id = ?2 AND status = 'running'",
                params![serde_json::to_string(record)?, record.id]
            )? == 1,
            "experimento no activo"
        );
        Ok(())
    }

    pub fn finish(&mut self, record: &Record, checkpoint: Option<&Checkpoint>) -> Result<()> {
        let tx = self.db.transaction()?;
        if let Some(checkpoint) = checkpoint {
            let wat = record.wat.as_ref().context("falta el WAT validado")?;
            let digest = record.hash.as_ref().context("falta el hash validado")?;
            ensure!(
                record.outcome == Outcome::Accepted
                    && checkpoint.active.as_ref() == Some(digest)
                    && hash(wat) == *digest,
                "checkpoint no coincide con el artefacto validado"
            );
            tx.execute(
                "INSERT INTO artifacts(digest, wat) VALUES (?1, ?2) ON CONFLICT(digest) DO NOTHING",
                params![digest, wat],
            )?;
            save_checkpoint(&tx, &record.profile, checkpoint)?;
        }
        ensure!(tx.execute("UPDATE experiments SET status = ?1, report = ?2 WHERE id = ?3 AND status = 'running'",
            params![record.outcome.label(), serde_json::to_string(record)?, record.id])? == 1, "experimento no activo");
        tx.commit()?;
        Ok(())
    }

    pub fn recover_interrupted(&mut self, profile: &str) -> Result<usize> {
        let mut records = self.records(profile, Some(Outcome::Running), 100)?;
        let tx = self.db.transaction()?;
        for record in &mut records {
            record.outcome = Outcome::Interrupted;
            record.reason = "Proceso terminado antes de confirmar el checkpoint; se conserva la versión confirmada.".into();
            tx.execute(
                "UPDATE experiments SET status = 'interrupted', report = ?1 WHERE id = ?2",
                params![serde_json::to_string(record)?, record.id],
            )?;
        }
        tx.commit()?;
        Ok(records.len())
    }

    pub fn update_checkpoint(
        &mut self,
        profile: &str,
        checkpoint: &Checkpoint,
        event: &Maintenance,
    ) -> Result<()> {
        let tx = self.db.transaction()?;
        save_checkpoint(&tx, profile, checkpoint)?;
        tx.execute(
            "INSERT INTO maintenance(profile, report) VALUES(?1, ?2)",
            params![profile, serde_json::to_string(event)?],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn records(
        &self,
        profile: &str,
        status: Option<Outcome>,
        limit: usize,
    ) -> Result<Vec<Record>> {
        let mut query = self.db.prepare("SELECT report FROM experiments WHERE profile = ?1 AND (?2 IS NULL OR status = ?2) ORDER BY id DESC LIMIT ?3")?;
        query
            .query_map(
                params![profile, status.map(Outcome::label), limit.min(100) as i64],
                |row| row.get::<_, String>(0),
            )?
            .map(|row| Ok(serde_json::from_str(&row?)?))
            .collect()
    }

    pub fn maintenance(&self, profile: &str) -> Result<Vec<serde_json::Value>> {
        let mut query = self.db.prepare(
            "SELECT report FROM maintenance WHERE profile = ?1 ORDER BY id DESC LIMIT 50",
        )?;
        query
            .query_map([profile], |row| row.get::<_, String>(0))?
            .map(|row| Ok(serde_json::from_str(&row?)?))
            .collect()
    }

    pub fn resumable(&self, profile: &str) -> Result<Option<(i64, String)>> {
        Ok(self
            .db
            .query_row(
                "SELECT candidate.id, json_extract(candidate.report, '$.objective')
             FROM experiments candidate
             WHERE candidate.profile = ?1 AND candidate.status = 'interrupted'
               AND NOT EXISTS (SELECT 1 FROM experiments next
                   WHERE next.profile = candidate.profile
                     AND json_extract(next.report, '$.resumed_from') = candidate.id)
             ORDER BY candidate.id DESC LIMIT 1",
                [profile],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?)
    }

    pub fn totals(&self, profile: &str) -> Result<serde_json::Value> {
        let mut query = self.db.prepare(
            "SELECT status, count(*) FROM experiments WHERE profile = ?1 GROUP BY status",
        )?;
        let mut result = serde_json::Map::new();
        for row in query.query_map([profile], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })? {
            let (status, count) = row?;
            result.insert(status, count.into());
        }
        Ok(result.into())
    }
}

fn save_checkpoint(tx: &Transaction<'_>, profile: &str, checkpoint: &Checkpoint) -> Result<()> {
    tx.execute("INSERT INTO checkpoint(profile, active, previous, revision) VALUES (?1, ?2, ?3, ?4)
        ON CONFLICT(profile) DO UPDATE SET active=excluded.active, previous=excluded.previous, revision=excluded.revision",
        params![profile, checkpoint.active, checkpoint.previous, checkpoint.revision])?;
    Ok(())
}

pub fn hash(wat: &str) -> String {
    format!("{:x}", Sha256::digest(wat))
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

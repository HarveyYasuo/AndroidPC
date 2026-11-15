//! 2B.4: opt-in, bounded CDN pilot for up to FIVE small files of an authorized
//! Steam public depot. This is not a game installer and is not unattended.
//!
//! Workflow: QR session -> PICS candidate -> depot key -> manifest request code
//! -> HTTPS Steam CDN manifest -> authenticated, SHA-1 verified chunk streaming
//! -> private app file. No tokens or depot keys cross JNI.
//!
//! SECURITY: maximum one request worker, one chunk at a time, 2 MiB max raw
//! or decoded chunk, 8 MiB per file, 5 files / 16 MiB per batch,
//! 16 MiB raw / 64 MiB unpacked
//! manifest, HTTPS-only endpoints, explicit cancellation, no overwrite.
use crate::{auth, depot, depot_manager, downloads, installation_receipt};
use serde::Serialize;
use sha1::{Digest, Sha1};
use std::io::{Cursor, Read};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use steamroom::cdn::CdnClient;
use steamroom::depot::chunk;
use steamroom::depot::manifest::{DepotManifest, ManifestFile};
use steamroom::depot::{AppId, CellId, ChunkId, DepotId, ManifestId};
use steamroom_client::login::LoginBuilder;
use tokio::sync::oneshot;

const MAX_FILE_BYTES: u64 = 8 * 1024 * 1024;
const MAX_BATCH_BYTES: u64 = 16 * 1024 * 1024;
const MAX_BATCH_FILES: usize = 5;
// Reserve the original 256 MiB even after a full 16-MiB batch.
const BATCH_MIN_FREE_BYTES: u64 = (256 + 16) * 1024 * 1024;
const MAX_MANIFEST_RAW: usize = 16 * 1024 * 1024;
const MAX_MANIFEST_UNPACKED: usize = 64 * 1024 * 1024;
const MAX_MANIFEST_FILES: usize = 100_000;
const MAX_CHUNKS: usize = 64;
const MAX_CDN_CANDIDATES: usize = 8;
const JOB_TIMEOUT: Duration = Duration::from_secs(300);
const BATCH_JOB_TIMEOUT: Duration = Duration::from_secs(600);
const DEPOT_JOB_TIMEOUT: Duration = Duration::from_secs(7200);
const LOGIN_TIMEOUT: Duration = Duration::from_secs(45);
const RPC_TIMEOUT: Duration = Duration::from_secs(30);
const HTTP_TIMEOUT: Duration = Duration::from_secs(35);

// Size ranges are disjoint; 8 MiB remains the hard cap for every mode.
// Range selection never bypasses manifest validation or depot authorization.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SizeBand {
    Any = 0,
    KiB64To256 = 1,
    KiB256ToMiB1 = 2,
    MiB1To8 = 3,
}

impl SizeBand {
    pub fn from_i32(value: i32) -> Option<Self> {
        match value {
            0 => Some(Self::Any),
            1 => Some(Self::KiB64To256),
            2 => Some(Self::KiB256ToMiB1),
            3 => Some(Self::MiB1To8),
            _ => None,
        }
    }

    fn includes(self, bytes: u64) -> bool {
        match self {
            Self::Any => (1..=MAX_FILE_BYTES).contains(&bytes),
            Self::KiB64To256 => (64 * 1024..256 * 1024).contains(&bytes),
            Self::KiB256ToMiB1 => (256 * 1024..1024 * 1024).contains(&bytes),
            Self::MiB1To8 => (1024 * 1024..=MAX_FILE_BYTES).contains(&bytes),
        }
    }
}

#[derive(Clone, Copy)]
enum PilotOutcome {
    Downloaded,
    AllEligibleVerified,
    Planned,
    DepotCompleted,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum RequestMode {
    Pilot,
    DepotPlan,
    DepotDownload,
}

// Fixed error classes only. No CDN URLs, paths, depot keys, tokens or hashes
// are ever included in native diagnostics.
fn finish_error_code(error: &downloads::StageError) -> &'static str {
    match error {
        downloads::StageError::Incomplete => "FILE_SIZE_MISMATCH",
        downloads::StageError::DigestMismatch => "FILE_SHA1_MISMATCH",
        downloads::StageError::FinalizeSync(_) => "FILE_FINALIZE_SYNC_IO",
        downloads::StageError::FinalizePublish(error)
            if error.kind() == std::io::ErrorKind::AlreadyExists =>
        {
            "FILE_FINALIZE_PUBLISH_EXISTS"
        }
        downloads::StageError::FinalizePublish(_) => "FILE_FINALIZE_PUBLISH_IO",
        _ => "FILE_FINALIZE_IO",
    }
}

#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(
        priority: i32,
        tag: *const std::ffi::c_char,
        text: *const std::ffi::c_char,
    ) -> i32;
}

fn finish_errno(error: &downloads::StageError) -> i32 {
    match error {
        downloads::StageError::FinalizeSync(io_error)
        | downloads::StageError::FinalizePublish(io_error)
        | downloads::StageError::Io(io_error) => io_error.raw_os_error().unwrap_or(-1),
        _ => -1,
    }
}

#[cfg(target_os = "android")]
fn finish_diag(phase: &'static str, class: &'static str, written: u64, expected: u64, errno: i32) {
    // Fixed code-owned markers and numeric values only. No credentials or paths.
    let detail = format!(
        "phase={phase} class={class} written_bytes={written} expected_bytes={expected} errno={errno}"
    );
    if let Ok(message) = std::ffi::CString::new(detail) {
        unsafe {
            __android_log_write(4, b"SteamLiteCDN\0".as_ptr().cast(), message.as_ptr());
        }
    }
}

#[cfg(not(target_os = "android"))]
fn finish_diag(
    _phase: &'static str,
    _class: &'static str,
    _written: u64,
    _expected: u64,
    _errno: i32,
) {
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PilotSnapshot {
    pub phase: &'static str,
    pub app_id: u32,
    pub depot_id: u32,
    pub size_band: u8,
    pub file_name: Option<String>,
    pub total_bytes: u64,
    pub verified_bytes: u64,
    pub skipped_verified_files: u32,
    pub mode: &'static str,
    pub depot_manifest_id: u64,
    pub depot_total_files: u32,
    pub depot_existing_files: u32,
    pub depot_downloaded_files: u32,
    pub depot_total_bytes: u64,
    pub depot_existing_bytes: u64,
    pub depot_pending_bytes: u64,
    pub depot_downloaded_bytes: u64,
    pub max_files: u8,
    pub planned_files: u8,
    pub completed_files: u8,
    pub batch_total_bytes: u64,
    pub batch_verified_bytes: u64,
    pub error_code: Option<&'static str>,
}

impl Default for PilotSnapshot {
    fn default() -> Self {
        Self {
            phase: "idle",
            app_id: 0,
            depot_id: 0,
            size_band: 0,
            file_name: None,
            total_bytes: 0,
            verified_bytes: 0,
            skipped_verified_files: 0,
            mode: "pilot",
            depot_manifest_id: 0,
            depot_total_files: 0,
            depot_existing_files: 0,
            depot_downloaded_files: 0,
            depot_total_bytes: 0,
            depot_existing_bytes: 0,
            depot_pending_bytes: 0,
            depot_downloaded_bytes: 0,
            max_files: 1,
            planned_files: 0,
            completed_files: 0,
            batch_total_bytes: 0,
            batch_verified_bytes: 0,
            error_code: None,
        }
    }
}

#[derive(Default)]
struct State {
    generation: u64,
    snapshot: PilotSnapshot,
}

struct Controller {
    state: Arc<Mutex<State>>,
    cancel: Option<oneshot::Sender<()>>,
    worker: Option<JoinHandle<()>>,
}

impl Default for Controller {
    fn default() -> Self {
        Self {
            state: Arc::new(Mutex::new(State::default())),
            cancel: None,
            worker: None,
        }
    }
}

static CONTROLLER: OnceLock<Mutex<Controller>> = OnceLock::new();

fn controller() -> &'static Mutex<Controller> {
    CONTROLLER.get_or_init(|| Mutex::new(Controller::default()))
}

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn publish(state: &Arc<Mutex<State>>, generation: u64, f: impl FnOnce(&mut PilotSnapshot)) {
    let mut guard = lock(state);
    if guard.generation == generation {
        f(&mut guard.snapshot);
    }
}

fn fail(state: &Arc<Mutex<State>>, generation: u64, code: &'static str) {
    publish(state, generation, |s| {
        s.phase = "error";
        s.error_code = Some(code);
    });
}

/// Whether a real CDN worker is still running, including network discovery.
/// Used by the auth service to avoid destroying an independently authorized
/// transfer after an unexpected disconnect of the primary CM connection.
pub fn is_running() -> bool {
    let service = lock(controller());
    service
        .worker
        .as_ref()
        .is_some_and(|worker| !worker.is_finished())
}

pub fn snapshot_json() -> String {
    let snapshot = {
        let service = lock(controller());
        let state = lock(&service.state);
        state.snapshot.clone()
    };
    serde_json::to_string(&snapshot).unwrap_or_else(|_| {
        String::from(r#"{"phase":"error","appId":0,"depotId":0,"sizeBand":0,"fileName":null,"totalBytes":0,"verifiedBytes":0,"skippedVerifiedFiles":0,"mode":"pilot","depotManifestId":0,"depotTotalFiles":0,"depotExistingFiles":0,"depotDownloadedFiles":0,"depotTotalBytes":0,"depotExistingBytes":0,"depotPendingBytes":0,"depotDownloadedBytes":0,"maxFiles":1,"plannedFiles":0,"completedFiles":0,"batchTotalBytes":0,"batchVerifiedBytes":0,"errorCode":"SERIALIZATION_FAILED"}"#)
    })
}

/// JNI request. Root must be the app-specific internal files directory
/// supplied by Kotlin, never an external path or a user-selected directory.
pub fn begin(
    app_id: u32,
    depot_id: u32,
    root: PathBuf,
    available_bytes: u64,
    size_band: SizeBand,
    max_files: usize,
) -> bool {
    if !(1..=MAX_BATCH_FILES).contains(&max_files) {
        return false;
    }
    begin_request(
        app_id,
        depot_id,
        root,
        available_bytes,
        size_band,
        max_files,
        RequestMode::Pilot,
    )
}

pub fn begin_depot(
    app_id: u32,
    depot_id: u32,
    root: PathBuf,
    available_bytes: u64,
    execute: bool,
) -> bool {
    let mode = if execute {
        RequestMode::DepotDownload
    } else {
        RequestMode::DepotPlan
    };
    begin_request(
        app_id,
        depot_id,
        root,
        available_bytes,
        SizeBand::Any,
        1,
        mode,
    )
}

fn begin_request(
    app_id: u32,
    depot_id: u32,
    root: PathBuf,
    available_bytes: u64,
    size_band: SizeBand,
    max_files: usize,
    mode: RequestMode,
) -> bool {
    let mut service = lock(controller());
    if service
        .worker
        .as_ref()
        .is_some_and(|worker| !worker.is_finished())
    {
        return false;
    }

    // A PICS lookup may finish after the PRIMARY CM disconnects.
    // Only a previously issued, same-generation PICS lease allows the user
    // to attempt one independent Steamroom login and *server-side* depot
    // authorization. Never issue a new unscoped operation from cached data.
    let scoped_candidate = depot::public_manifest_lease(app_id, depot_id);
    let scoped_credential = scoped_candidate.and_then(|(_, auth_gen)| {
        auth::credential_for_pics_lease(app_id, auth_gen).map(|credential| (credential, auth_gen))
    });
    let preflight_ok = downloads::preflight(app_id, available_bytes, scoped_credential.is_some())
        .error_code
        .is_none();
    let batch_space_ok =
        mode != RequestMode::Pilot || max_files == 1 || available_bytes >= BATCH_MIN_FREE_BYTES;
    let supported = preflight_ok && batch_space_ok;
    let candidate = scoped_candidate.map(|(manifest, _)| manifest);
    if mode == RequestMode::DepotDownload {
        let state = lock(&service.state);
        if state.snapshot.phase != "planned"
            || state.snapshot.mode != "depot_plan"
            || state.snapshot.app_id != app_id
            || state.snapshot.depot_id != depot_id
            || candidate != Some(state.snapshot.depot_manifest_id)
        {
            return false;
        }
    }

    let generation = {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = PilotSnapshot {
            phase: if supported && candidate.is_some() {
                "connecting"
            } else {
                "error"
            },
            app_id,
            depot_id,
            size_band: size_band as u8,
            max_files: max_files as u8,
            mode: match mode {
                RequestMode::Pilot => "pilot",
                RequestMode::DepotPlan => "depot_plan",
                RequestMode::DepotDownload => "depot_download",
            },
            depot_manifest_id: candidate.unwrap_or(0),
            error_code: if !preflight_ok {
                Some("PREFLIGHT_FAILED")
            } else if !batch_space_ok {
                Some("BATCH_STORAGE_RESERVE")
            } else if candidate.is_none() {
                Some("PICS_CANDIDATE_REQUIRED")
            } else {
                None
            },
            ..PilotSnapshot::default()
        };
        state.generation
    };
    if !supported || candidate.is_none() {
        return false;
    }
    // The selected PICS result remains scoped to the original account
    // generation, even if its PRIMARY CM disconnected. Steamroom must still
    // authenticate this refresh token and obtain authorized depot keys.
    let Some((credential, auth_lease)) = scoped_credential else {
        fail(&service.state, generation, "AUTHENTICATED_LIBRARY_REQUIRED");
        return false;
    };
    if let Some(worker) = service.worker.take() {
        let _ = worker.join();
    }
    service.cancel = None;

    let state = Arc::clone(&service.state);
    let (stop_tx, mut stop_rx) = oneshot::channel();
    let worker = thread::Builder::new()
        .name("steam-lite-cdn".into())
        .spawn(move || {
            let panic_state = Arc::clone(&state);
            let done = catch_unwind(AssertUnwindSafe(|| {
                let runtime = match tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                {
                    Ok(value) => value,
                    Err(_) => {
                        fail(&state, generation, "RUNTIME_INIT");
                        return;
                    }
                };
                runtime.block_on(async {
                    tokio::select! {
                        biased;
                        _ = &mut stop_rx => {
                            publish(&state, generation, |s| {
                                s.phase = "cancelled";
                                s.error_code = None;
                            });
                        }
                        result = tokio::time::timeout(
                            match mode {
                                RequestMode::Pilot if max_files == 1 => JOB_TIMEOUT,
                                RequestMode::Pilot => BATCH_JOB_TIMEOUT,
                                RequestMode::DepotPlan => BATCH_JOB_TIMEOUT,
                                RequestMode::DepotDownload => DEPOT_JOB_TIMEOUT,
                            },
                            run(
                            Arc::clone(&state),
                            generation,
                            app_id,
                            depot_id,
                            candidate.expect("checked candidate"),
                            root,
                            credential,
                            auth_lease,
                            size_band,
                            max_files,
                            mode,
                            available_bytes,
                        )) => {
                            match result {
                                Ok(Ok(PilotOutcome::Downloaded)) => publish(&state, generation, |s| {
                                    s.phase = "completed";
                                    s.error_code = None;
                                }),
                                Ok(Ok(PilotOutcome::AllEligibleVerified)) => publish(&state, generation, |s| {
                                    s.phase = "all_verified";
                                    s.error_code = None;
                                }),
                                Ok(Ok(PilotOutcome::Planned)) => publish(&state, generation, |s| {
                                    s.phase = "planned";
                                    s.error_code = None;
                                }),
                                Ok(Ok(PilotOutcome::DepotCompleted)) => publish(&state, generation, |s| {
                                    s.phase = "depot_files_complete";
                                    s.error_code = None;
                                }),
                                Ok(Err(code)) => fail(&state, generation, code),
                                Err(_) => fail(&state, generation, "DOWNLOAD_TIMEOUT"),
                            }
                        }
                    }
                });
            }));
            if done.is_err() {
                fail(&panic_state, generation, "DOWNLOAD_WORKER_PANIC");
            }
        });
    match worker {
        Ok(handle) => {
            service.worker = Some(handle);
            service.cancel = Some(stop_tx);
            true
        }
        Err(_) => {
            fail(&service.state, generation, "WORKER_INIT");
            false
        }
    }
}

/// Pausing keeps already published, verified files as durable checkpoints.
/// The next resume must be preceded by a new authenticated manifest plan.
pub fn pause_depot() {
    let mut service = lock(controller());
    let is_depot = {
        let mut state = lock(&service.state);
        if state.snapshot.mode != "depot_download" {
            false
        } else {
            state.generation = state.generation.wrapping_add(1);
            state.snapshot.phase = "paused";
            true
        }
    };
    if is_depot {
        if let Some(stop) = service.cancel.take() {
            let _ = stop.send(());
        }
    }
}

/// Send cancellation to the isolated worker without blocking the UI.
/// Any partially staged content is removed by the VerifiedStagedFile guard.
pub fn cancel() {
    let mut service = lock(controller());
    {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = PilotSnapshot::default();
    }
    if let Some(stop) = service.cancel.take() {
        let _ = stop.send(());
    }
}

fn parse_manifest_zip(raw: &[u8]) -> Result<DepotManifest, &'static str> {
    if raw.len() > MAX_MANIFEST_RAW || raw.is_empty() {
        return Err("MANIFEST_RAW_TOO_LARGE");
    }
    let bytes: Vec<u8> = if raw.starts_with(b"PK") {
        let reader = Cursor::new(raw);
        let mut archive = zip::ZipArchive::new(reader).map_err(|_| "MANIFEST_ZIP")?;
        if archive.is_empty() {
            return Err("MANIFEST_ZIP_EMPTY");
        }
        let mut entry = archive.by_index(0).map_err(|_| "MANIFEST_ZIP")?;
        if entry.size() > MAX_MANIFEST_UNPACKED as u64 {
            return Err("MANIFEST_UNPACKED_TOO_LARGE");
        }
        let mut buf = Vec::new();
        let mut limited = (&mut entry).take(MAX_MANIFEST_UNPACKED as u64 + 1);
        limited
            .read_to_end(&mut buf)
            .map_err(|_| "MANIFEST_ZIP_READ")?;
        if buf.len() > MAX_MANIFEST_UNPACKED {
            return Err("MANIFEST_UNPACKED_TOO_LARGE");
        }
        buf
    } else {
        raw.to_vec()
    };
    if bytes.len() > MAX_MANIFEST_UNPACKED {
        return Err("MANIFEST_UNPACKED_TOO_LARGE");
    }
    let manifest = DepotManifest::parse(&bytes).map_err(|_| "MANIFEST_PARSE")?;
    if manifest.files.len() > MAX_MANIFEST_FILES {
        return Err("MANIFEST_FILE_COUNT");
    }
    Ok(manifest)
}

/// A regular file is eligible only with an exact SHA-1, contiguous chunks,
/// <=8 MiB total, <=64 chunks and <=2 MiB raw/decoded per chunk.
fn is_safe_file(file: &ManifestFile) -> bool {
    if file.size == 0
        || file.size > MAX_FILE_BYTES
        || file.sha_content.is_none()
        || file.link_target.is_some()
        || file.chunks.is_empty()
        || file.chunks.len() > MAX_CHUNKS
        || downloads::normalized_path(&file.filename).is_err()
    {
        return false;
    }
    let mut cursor = 0u64;
    for chunk in &file.chunks {
        if chunk.id == ChunkId([0; 20])
            || chunk.uncompressed_size == 0
            || chunk.uncompressed_size as usize > downloads::MAX_WRITE_BYTES
            || chunk
                .compressed_size
                .is_none_or(|n| n as usize > downloads::MAX_WRITE_BYTES)
            || chunk.offset != Some(cursor)
        {
            return false;
        }
        let Some(next) = cursor.checked_add(u64::from(chunk.uncompressed_size)) else {
            return false;
        };
        cursor = next;
    }
    cursor == file.size
}

// Retain the original minimum-size selection rule as a unit-test oracle.
#[cfg(test)]
fn pick_file(manifest: &DepotManifest) -> Result<&ManifestFile, &'static str> {
    manifest
        .files
        .iter()
        .filter(|file| is_safe_file(file))
        .min_by_key(|file| (file.size, file.filename.as_str()))
        .ok_or("NO_SMALL_SAFE_FILE")
}

/// Exactly one immutable plan per explicit request. Existing content
/// is SHA-1/size checked before selecting new files. Every file is eligible
/// independently; the plan can contain at most five files / 16 MiB.
struct BatchSelection<'a> {
    files: Vec<&'a ManifestFile>,
    skipped_verified: u32,
    total_bytes: u64,
}

/// Deterministic ascending-size selection; no network access or writes.
/// On a bad existing file, fail closed without deleting or replacing it.
fn pick_batch<'a>(
    manifest: &'a DepotManifest,
    private_root: &Path,
    size_band: SizeBand,
    max_files: usize,
) -> Result<BatchSelection<'a>, &'static str> {
    if !(1..=MAX_BATCH_FILES).contains(&max_files) {
        return Err("BATCH_LIMIT_INVALID");
    }
    let mut candidates: Vec<_> = manifest
        .files
        .iter()
        .filter(|file| is_safe_file(file) && size_band.includes(file.size))
        .collect();
    if candidates.is_empty() {
        return Err("NO_ELIGIBLE_FILE_IN_RANGE");
    }
    candidates.sort_unstable_by(|a, b| {
        a.size
            .cmp(&b.size)
            .then_with(|| a.filename.cmp(&b.filename))
    });
    let mut selection = BatchSelection {
        files: Vec::with_capacity(max_files),
        skipped_verified: 0,
        total_bytes: 0,
    };
    for file in candidates {
        if selection.files.len() == max_files {
            break;
        }
        let expected = file.sha_content.ok_or("FILE_HASH_MISSING")?;
        match downloads::inspect_existing(private_root, &file.filename, file.size, expected) {
            Ok(downloads::ExistingFile::Verified) => {
                selection.skipped_verified = selection.skipped_verified.saturating_add(1);
            }
            Ok(downloads::ExistingFile::Missing) => {
                let next_total = selection
                    .total_bytes
                    .checked_add(file.size)
                    .ok_or("BATCH_SIZE_OVERFLOW")?;
                if next_total > MAX_BATCH_BYTES {
                    // Candidates are size-sorted. Larger entries cannot fit.
                    break;
                }
                selection.files.push(file);
                selection.total_bytes = next_total;
            }
            Err(downloads::StageError::ExistingSizeMismatch) => {
                return Err("EXISTING_FILE_SIZE_MISMATCH");
            }
            Err(downloads::StageError::ExistingDigestMismatch) => {
                return Err("EXISTING_FILE_SHA1_MISMATCH");
            }
            Err(_) => return Err("EXISTING_FILE_INSPECT_FAILED"),
        }
    }
    Ok(selection)
}

// Preserve the 0.6.5/0.6.6 single-file test contract.
#[cfg(test)]
fn pick_next_file<'a>(
    manifest: &'a DepotManifest,
    private_root: &Path,
    size_band: SizeBand,
) -> Result<(Option<&'a ManifestFile>, u32), &'static str> {
    let selection = pick_batch(manifest, private_root, size_band, 1)?;
    Ok((
        selection.files.into_iter().next(),
        selection.skipped_verified,
    ))
}

async fn run(
    state: Arc<Mutex<State>>,
    generation: u64,
    app_id: u32,
    depot_id: u32,
    expected_manifest: u64,
    root: PathBuf,
    credential: auth::DepotCredential,
    auth_lease: u64,
    size_band: SizeBand,
    max_files: usize,
    mode: RequestMode,
    available_bytes: u64,
) -> Result<PilotOutcome, &'static str> {
    let client = tokio::time::timeout(
        LOGIN_TIMEOUT,
        LoginBuilder::new()
            .device_name("AndroidPC Steam Lite CDN")
            .with_refresh_token(credential.account_name, credential.refresh_token)
            .login(),
    )
    .await
    .map_err(|_| "TOKEN_LOGIN_TIMEOUT")?
    .map_err(|_| "TOKEN_LOGIN_FAILED")?;
    // The main Steam CM connection can drop when Steamroom opens its
    // secondary CM. An already-issued lease remains valid until explicit
    // logout/account replacement, while Steam's fresh login + depot key
    // RPC enforce the real authorization for this transfer.
    if !auth::download_lease_valid(auth_lease)
        || depot::public_manifest_id(app_id, depot_id) != Some(expected_manifest)
    {
        return Err("SESSION_OR_DEPOT_CHANGED");
    }

    publish(&state, generation, |s| s.phase = "checking_license");
    let app = AppId(app_id);
    let depot = DepotId(depot_id);
    let key = tokio::time::timeout(RPC_TIMEOUT, client.get_depot_decryption_key(depot, app))
        .await
        .map_err(|_| "DEPOT_KEY_TIMEOUT")?
        .map_err(|_| "DEPOT_ACCESS_DENIED")?;

    let details = tokio::time::timeout(RPC_TIMEOUT, client.app_details(app))
        .await
        .map_err(|_| "PICS_TIMEOUT")?
        .map_err(|_| "PICS_FAILED")?;
    let depot_details = details.depot(depot).ok_or("DEPOT_REMOVED")?;
    let m = depot_details
        .manifest("public")
        .ok_or("MANIFEST_NOT_PUBLIC")?;
    if m.manifest_id.0 != expected_manifest {
        return Err("MANIFEST_CHANGED");
    }
    let restrictions = &depot_details.config.os_list;
    if !restrictions.is_empty()
        && !restrictions
            .iter()
            .any(|s| s.eq_ignore_ascii_case("windows"))
    {
        return Err("DEPOT_NOT_WINDOWS");
    }

    publish(&state, generation, |s| s.phase = "fetching_manifest");
    let manifest_id = ManifestId(expected_manifest);
    let code = tokio::time::timeout(
        RPC_TIMEOUT,
        client.get_manifest_request_code(app, depot, manifest_id, Some("public"), None),
    )
    .await
    .map_err(|_| "MANIFEST_CODE_TIMEOUT")?
    .map_err(|_| "MANIFEST_CODE_DENIED")?
    .unwrap_or(0);
    let servers = tokio::time::timeout(RPC_TIMEOUT, client.get_cdn_servers(CellId(0), Some(20)))
        .await
        .map_err(|_| "CDN_DIRECTORY_TIMEOUT")?
        .map_err(|_| "CDN_DIRECTORY_FAILED")?;
    // Fail closed: absolutely no HTTP or LANcache for this first pilot.
    let mut servers: Vec<_> = servers
        .into_iter()
        .filter(|s| s.https && !s.host.is_empty())
        .collect();
    // Steam's directory may list internal *.valve.org servers ahead of
    // public CDN hosts. Prefer other HTTPS hosts before trying those.
    servers.sort_by_key(|s| s.host.ends_with(".valve.org"));
    servers.truncate(MAX_CDN_CANDIDATES);
    if servers.is_empty() {
        return Err("NO_HTTPS_CDN");
    }
    let cdn = CdnClient::new().map_err(|_| "CDN_TLS_SETUP")?;
    let mut chosen = None;
    let mut raw_manifest = None;
    let mut auth_token: Option<String> = None;

    for server in servers {
        let token = tokio::time::timeout(
            RPC_TIMEOUT,
            client.get_cdn_auth_token(app, depot, &server.host),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .and_then(|t| t.token);
        let manifest = tokio::time::timeout(
            HTTP_TIMEOUT,
            cdn.download_manifest(&server, depot, manifest_id, code, token.as_deref()),
        )
        .await;
        if let Ok(Ok(bytes)) = manifest {
            if bytes.len() > MAX_MANIFEST_RAW {
                return Err("MANIFEST_RAW_TOO_LARGE");
            }
            auth_token = token;
            chosen = Some(server);
            raw_manifest = Some(bytes);
            break;
        }
    }
    let server = chosen.ok_or("MANIFEST_CDN_UNAVAILABLE")?;
    let raw = raw_manifest.ok_or("MANIFEST_CDN_UNAVAILABLE")?;
    let mut manifest = parse_manifest_zip(&raw)?;
    if manifest.depot_id.is_some_and(|id| id != depot)
        || manifest.manifest_id.is_some_and(|id| id != manifest_id)
    {
        return Err("MANIFEST_ID_MISMATCH");
    }
    if manifest.filenames_encrypted {
        manifest
            .decrypt_filenames(&key)
            .map_err(|_| "MANIFEST_FILENAME_DECRYPT")?;
    }
    let dir = root
        .join("steam-lite-cdn-pilot")
        .join(app_id.to_string())
        .join(depot_id.to_string())
        .join(manifest_id.0.to_string());

    publish(&state, generation, |s| s.phase = "checking_existing");
    if !auth::download_lease_valid(auth_lease) {
        return Err("SESSION_CLOSED");
    }

    let (files, outcome) = if mode == RequestMode::Pilot {
        let plan = pick_batch(&manifest, &dir, size_band, max_files)?;
        publish(&state, generation, |s| {
            s.skipped_verified_files = plan.skipped_verified;
            s.planned_files = plan.files.len() as u8;
            s.batch_total_bytes = plan.total_bytes;
        });
        if plan.files.is_empty() {
            return Ok(PilotOutcome::AllEligibleVerified);
        }
        (plan.files, PilotOutcome::Downloaded)
    } else {
        let plan = depot_manager::build_plan(&manifest, &dir)?;
        publish(&state, generation, |s| {
            s.depot_total_files = plan.total_files;
            s.depot_existing_files = plan.existing_files;
            s.depot_total_bytes = plan.total_bytes;
            s.depot_existing_bytes = plan.existing_bytes;
            s.depot_pending_bytes = plan.pending_bytes;
        });
        if plan.pending.is_empty() {
            installation_receipt::save_verified(
                &root,
                app_id,
                depot_id,
                expected_manifest,
                &manifest,
            )?;
        }
        if mode == RequestMode::DepotPlan {
            return Ok(PilotOutcome::Planned);
        }
        let required_bytes = plan
            .pending_bytes
            .checked_add(depot_manager::MIN_RESERVE_BYTES)
            .ok_or("DEPOT_STORAGE_OVERFLOW")?;
        if available_bytes < required_bytes {
            return Err("DEPOT_LOW_STORAGE");
        }
        if plan.pending.is_empty() {
            return Ok(PilotOutcome::DepotCompleted);
        }
        (plan.pending, PilotOutcome::DepotCompleted)
    };
    if !auth::download_lease_valid(auth_lease) {
        return Err("SESSION_CLOSED");
    }
    // One worker, one file, one chunk at a time. A published file survives
    // pause/failure; only the current .part is discarded by Drop.
    for file in files {
        if !auth::download_lease_valid(auth_lease) {
            return Err("SESSION_CLOSED");
        }
        let expected_sha1 = file.sha_content.ok_or("FILE_HASH_MISSING")?;
        let relative =
            downloads::normalized_path(&file.filename).map_err(|_| "MANIFEST_UNSAFE_PATH")?;
        let label: String = relative.to_string_lossy().chars().take(160).collect();
        publish(&state, generation, |s| {
            s.phase = "downloading";
            s.file_name = Some(label);
            s.total_bytes = file.size;
            s.verified_bytes = 0;
        });

        // An Android process kill can leave a .part file without running
        // Rust Drop. Reclaim only that manifest-scoped orphan on explicit
        // depot execution; published verified files remain immutable.
        if mode == RequestMode::DepotDownload {
            downloads::discard_stale_partial(&dir, &file.filename)
                .map_err(|_| "DEPOT_PARTIAL_RECOVERY_FAILED")?;
        }
        let mut staged =
            downloads::VerifiedStagedFile::new(&dir, &file.filename, file.size, expected_sha1)
                .map_err(|error| match error {
                    downloads::StageError::Io(io_error)
                        if io_error.kind() == std::io::ErrorKind::AlreadyExists =>
                    {
                        "STAGING_ALREADY_EXISTS"
                    }
                    _ => "STAGING_CREATE",
                })?;

        let mut written_bytes = 0u64;
        for chunk_meta in &file.chunks {
            if !auth::download_lease_valid(auth_lease) {
                return Err("SESSION_CLOSED");
            }
            let raw = tokio::time::timeout(
                HTTP_TIMEOUT,
                cdn.download_chunk(&server, depot, &chunk_meta.id, auth_token.as_deref()),
            )
            .await
            .map_err(|_| "CHUNK_TIMEOUT")?
            .map_err(|_| "CHUNK_HTTP")?;
            if raw.len() > downloads::MAX_WRITE_BYTES {
                return Err("CHUNK_RAW_TOO_LARGE");
            }
            let decoded = chunk::process_chunk(
                &raw,
                &key,
                chunk_meta.uncompressed_size,
                chunk_meta.checksum,
            )
            .map_err(|_| "CHUNK_DECRYPT_OR_CHECKSUM")?;
            let actual: [u8; 20] = Sha1::digest(&decoded).into();
            if actual != chunk_meta.id.0 {
                return Err("CHUNK_SHA1_MISMATCH");
            }
            staged.write_chunk(&decoded).map_err(|_| "STAGING_WRITE")?;
            written_bytes = written_bytes.saturating_add(decoded.len() as u64);
            publish(&state, generation, |s| {
                s.verified_bytes = s
                    .verified_bytes
                    .saturating_add(decoded.len() as u64)
                    .min(s.total_bytes);
                s.batch_verified_bytes = s
                    .batch_verified_bytes
                    .saturating_add(decoded.len() as u64)
                    .min(s.batch_total_bytes);
            });
        }
        if !auth::download_lease_valid(auth_lease) {
            return Err("SESSION_CLOSED");
        }
        finish_diag("finalize_begin", "NONE", written_bytes, file.size, -1);
        if let Err(error) = staged.finish() {
            let code = finish_error_code(&error);
            finish_diag(
                "finalize_error",
                code,
                written_bytes,
                file.size,
                finish_errno(&error),
            );
            return Err(code);
        }
        finish_diag("finalize_ok", "NONE", written_bytes, file.size, -1);
        publish(&state, generation, |s| {
            if mode == RequestMode::Pilot {
                s.completed_files = s.completed_files.saturating_add(1);
            } else {
                s.depot_downloaded_files = s.depot_downloaded_files.saturating_add(1);
                s.depot_downloaded_bytes = s.depot_downloaded_bytes.saturating_add(file.size);
            }
        });
    }
    if mode == RequestMode::DepotDownload {
        // Revalidate all local content after the download before certifying
        // that this exact, freshly authorized manifest has been completed.
        let final_plan = depot_manager::build_plan(&manifest, &dir)?;
        if !final_plan.pending.is_empty() {
            return Err("DEPOT_FINAL_RECHECK_INCOMPLETE");
        }
        installation_receipt::save_verified(&root, app_id, depot_id, expected_manifest, &manifest)?;
    }
    Ok(outcome)
}

#[cfg(test)]
mod tests {
    use super::*;
    use steamroom::depot::manifest::{ManifestChunk, ManifestFile};

    #[test]
    fn no_external_filename_or_token_in_idle_snapshot() {
        let json = snapshot_json();
        assert!(!json.contains("refresh_token"));
        assert!(!json.contains("depot_key"));
        assert!(!json.contains("password"));
    }

    #[test]
    fn finalize_errors_have_distinct_stable_codes() {
        use downloads::StageError;
        use std::io;
        assert_eq!(
            finish_error_code(&StageError::Incomplete),
            "FILE_SIZE_MISMATCH"
        );
        assert_eq!(
            finish_error_code(&StageError::DigestMismatch),
            "FILE_SHA1_MISMATCH"
        );
        assert_eq!(
            finish_error_code(&StageError::FinalizeSync(io::Error::other("sync"))),
            "FILE_FINALIZE_SYNC_IO"
        );
        assert_eq!(
            finish_error_code(&StageError::FinalizePublish(io::Error::other("publish"))),
            "FILE_FINALIZE_PUBLISH_IO"
        );
        assert_eq!(
            finish_error_code(&StageError::FinalizePublish(io::Error::from(
                io::ErrorKind::AlreadyExists
            ))),
            "FILE_FINALIZE_PUBLISH_EXISTS"
        );
        assert_eq!(
            finish_errno(&StageError::FinalizePublish(io::Error::from_raw_os_error(
                13
            ))),
            13
        );
        assert_eq!(
            finish_error_code(&StageError::Io(io::Error::other("other"))),
            "FILE_FINALIZE_IO"
        );
    }

    #[test]
    fn pilot_picks_small_contiguous_hashed_file() {
        let mut ok = ManifestFile::new("safe\\app.bin".into(), 3);
        ok.sha_content = Some(Sha1::digest(b"abc").into());
        let mut part = ManifestChunk::new(ChunkId(Sha1::digest(b"abc").into()), 0, 3);
        part.offset = Some(0);
        part.compressed_size = Some(30);
        ok.chunks = vec![part];
        let mut invalid = ManifestFile::new("../outside".into(), 1);
        invalid.sha_content = Some([3; 20]);
        invalid.chunks = ok.chunks.clone();
        let manifest = DepotManifest::new(vec![invalid, ok]);
        assert_eq!(pick_file(&manifest).unwrap().filename, "safe\\app.bin");
    }

    #[test]
    fn next_file_skips_only_verified_existing_content() {
        let mut small = ManifestFile::new("game/first.bin".into(), 3);
        small.sha_content = Some(Sha1::digest(b"abc").into());
        let mut first_chunk = ManifestChunk::new(ChunkId(Sha1::digest(b"abc").into()), 0, 3);
        first_chunk.offset = Some(0);
        first_chunk.compressed_size = Some(30);
        small.chunks = vec![first_chunk];

        let mut large = ManifestFile::new("game/second.bin".into(), 6);
        large.sha_content = Some(Sha1::digest(b"abcdef").into());
        let mut second_chunk = ManifestChunk::new(ChunkId(Sha1::digest(b"abcdef").into()), 0, 6);
        second_chunk.offset = Some(0);
        second_chunk.compressed_size = Some(40);
        large.chunks = vec![second_chunk];
        let manifest = DepotManifest::new(vec![large, small]);
        let dir = tempfile::tempdir().unwrap();

        let (next, verified) = pick_next_file(&manifest, dir.path(), SizeBand::Any).unwrap();
        assert_eq!(verified, 0);
        assert_eq!(next.unwrap().filename, "game/first.bin");

        let mut first = downloads::VerifiedStagedFile::new(
            dir.path(),
            "game/first.bin",
            3,
            Sha1::digest(b"abc").into(),
        )
        .unwrap();
        first.write_chunk(b"abc").unwrap();
        first.finish().unwrap();

        let (next, verified) = pick_next_file(&manifest, dir.path(), SizeBand::Any).unwrap();
        assert_eq!(verified, 1);
        assert_eq!(next.unwrap().filename, "game/second.bin");

        let mut second = downloads::VerifiedStagedFile::new(
            dir.path(),
            "game/second.bin",
            6,
            Sha1::digest(b"abcdef").into(),
        )
        .unwrap();
        second.write_chunk(b"abcdef").unwrap();
        second.finish().unwrap();

        let (next, verified) = pick_next_file(&manifest, dir.path(), SizeBand::Any).unwrap();
        assert_eq!(verified, 2);
        assert!(next.is_none());

        std::fs::write(dir.path().join("game/first.bin"), b"xyz").unwrap();
        assert!(matches!(
            pick_next_file(&manifest, dir.path(), SizeBand::Any),
            Err("EXISTING_FILE_SHA1_MISMATCH")
        ));
        assert_eq!(
            std::fs::read(dir.path().join("game/first.bin")).unwrap(),
            b"xyz"
        );
    }

    // These tests assert exact range boundaries (lower inclusive, upper
    // exclusive except 8 MiB) and reject invalid JNI band identifiers.
    #[test]
    fn size_bands_are_disjoint_and_bound_by_eight_mib() {
        let k = 1024u64;
        assert_eq!(SizeBand::from_i32(0), Some(SizeBand::Any));
        assert_eq!(SizeBand::from_i32(3), Some(SizeBand::MiB1To8));
        assert_eq!(SizeBand::from_i32(-1), None);
        assert_eq!(SizeBand::from_i32(4), None);
        assert!(SizeBand::Any.includes(17));
        assert!(SizeBand::Any.includes(8 * k * k));
        assert!(!SizeBand::Any.includes(8 * k * k + 1));
        assert!(!SizeBand::KiB64To256.includes(64 * k - 1));
        assert!(SizeBand::KiB64To256.includes(64 * k));
        assert!(SizeBand::KiB64To256.includes(256 * k - 1));
        assert!(!SizeBand::KiB64To256.includes(256 * k));
        assert!(SizeBand::KiB256ToMiB1.includes(256 * k));
        assert!(SizeBand::KiB256ToMiB1.includes(k * k - 1));
        assert!(!SizeBand::KiB256ToMiB1.includes(k * k));
        assert!(SizeBand::MiB1To8.includes(k * k));
        assert!(SizeBand::MiB1To8.includes(8 * k * k));
        assert!(!SizeBand::MiB1To8.includes(8 * k * k + 1));
    }

    #[test]
    fn selected_band_does_not_fall_back_to_small_files() {
        let mut only_small = ManifestFile::new("small.bin".into(), 3);
        only_small.sha_content = Some(Sha1::digest(b"abc").into());
        let mut chunk = ManifestChunk::new(ChunkId(Sha1::digest(b"abc").into()), 0, 3);
        chunk.offset = Some(0);
        chunk.compressed_size = Some(30);
        only_small.chunks = vec![chunk];
        let manifest = DepotManifest::new(vec![only_small]);
        let dir = tempfile::tempdir().unwrap();
        assert!(matches!(
            pick_next_file(&manifest, dir.path(), SizeBand::KiB64To256),
            Err("NO_ELIGIBLE_FILE_IN_RANGE")
        ));
        assert!(matches!(
            pick_next_file(&manifest, dir.path(), SizeBand::MiB1To8),
            Err("NO_ELIGIBLE_FILE_IN_RANGE")
        ));
        let (next, skipped) = pick_next_file(&manifest, dir.path(), SizeBand::Any).unwrap();
        assert_eq!(skipped, 0);
        assert_eq!(next.unwrap().filename, "small.bin");
    }

    #[test]
    fn selected_band_skips_verified_matching_file() {
        let payload = vec![19u8; 64 * 1024];
        let hash: [u8; 20] = Sha1::digest(&payload).into();
        let mut file = ManifestFile::new("medium.bin".into(), payload.len() as u64);
        file.sha_content = Some(hash);
        let mut chunk = ManifestChunk::new(ChunkId(hash), 0, payload.len() as u32);
        chunk.offset = Some(0);
        chunk.compressed_size = Some(payload.len() as u32);
        file.chunks = vec![chunk];
        let manifest = DepotManifest::new(vec![file]);
        let dir = tempfile::tempdir().unwrap();
        let (next, skipped) = pick_next_file(&manifest, dir.path(), SizeBand::KiB64To256).unwrap();
        assert!(next.is_some());
        assert_eq!(skipped, 0);
        let mut staged = downloads::VerifiedStagedFile::new(
            dir.path(),
            "medium.bin",
            payload.len() as u64,
            hash,
        )
        .unwrap();
        staged.write_chunk(&payload).unwrap();
        staged.finish().unwrap();
        let (next, skipped) = pick_next_file(&manifest, dir.path(), SizeBand::KiB64To256).unwrap();
        assert!(next.is_none());
        assert_eq!(skipped, 1);
        assert!(matches!(
            pick_next_file(&manifest, dir.path(), SizeBand::KiB256ToMiB1),
            Err("NO_ELIGIBLE_FILE_IN_RANGE")
        ));
    }

    #[test]
    fn batch_plan_respects_file_and_byte_caps() {
        // Five 4-MiB candidates would require 20 MiB. Only the first
        // four can enter a 16-MiB batch even with max_files=5.
        let mut files = Vec::new();
        for i in 0..5 {
            let mut file = ManifestFile::new(format!("f{i}.bin"), 4 * 1024 * 1024);
            file.sha_content = Some([7; 20]);
            for offset in [0u64, 2 * 1024 * 1024] {
                let mut chunk = ManifestChunk::new(ChunkId([3; 20]), 0, (2 * 1024 * 1024) as u32);
                chunk.offset = Some(offset);
                chunk.compressed_size = Some(128);
                file.chunks.push(chunk);
            }
            files.push(file);
        }
        let manifest = DepotManifest::new(files);
        let dir = tempfile::tempdir().unwrap();
        let selection = pick_batch(&manifest, dir.path(), SizeBand::Any, 5).unwrap();
        assert_eq!(selection.files.len(), 4);
        assert_eq!(selection.total_bytes, MAX_BATCH_BYTES);
        assert_eq!(selection.skipped_verified, 0);
        let only_one = pick_batch(&manifest, dir.path(), SizeBand::Any, 1).unwrap();
        assert_eq!(only_one.files.len(), 1);
        assert_eq!(only_one.total_bytes, 4 * 1024 * 1024);
        assert!(matches!(
            pick_batch(&manifest, dir.path(), SizeBand::Any, 0),
            Err("BATCH_LIMIT_INVALID")
        ));
        assert!(matches!(
            pick_batch(&manifest, dir.path(), SizeBand::Any, 6),
            Err("BATCH_LIMIT_INVALID")
        ));
    }

    #[test]
    fn batch_skips_verified_and_keeps_completed_files() {
        let mut files = Vec::new();
        for i in 0..6u8 {
            let name = format!("file{i}.bin");
            let bytes = [i + 1; 8];
            let digest: [u8; 20] = Sha1::digest(bytes).into();
            let mut file = ManifestFile::new(name.clone(), 8);
            file.sha_content = Some(digest);
            let mut chunk = ManifestChunk::new(ChunkId(digest), 0, 8);
            chunk.offset = Some(0);
            chunk.compressed_size = Some(32);
            file.chunks = vec![chunk];
            files.push(file);
        }
        let manifest = DepotManifest::new(files);
        let dir = tempfile::tempdir().unwrap();
        let plan = pick_batch(&manifest, dir.path(), SizeBand::Any, 5).unwrap();
        assert_eq!(plan.files.len(), 5);
        assert_eq!(plan.total_bytes, 40);
        for file in &plan.files {
            let bytes = [file.filename.as_bytes()[4] - b'0' + 1; 8];
            let mut staged = downloads::VerifiedStagedFile::new(
                dir.path(),
                &file.filename,
                file.size,
                file.sha_content.unwrap(),
            )
            .unwrap();
            staged.write_chunk(&bytes).unwrap();
            staged.finish().unwrap();
        }
        let next = pick_batch(&manifest, dir.path(), SizeBand::Any, 5).unwrap();
        assert_eq!(next.skipped_verified, 5);
        assert_eq!(next.files.len(), 1);
        assert_eq!(next.total_bytes, 8);
        assert_eq!(next.files[0].filename, "file5.bin");
        // A failed/incomplete later staging must not erase an earlier
        // completely verified and published file.
        let mut staged = downloads::VerifiedStagedFile::new(
            dir.path(),
            "file5.bin",
            8,
            manifest.files[5].sha_content.unwrap(),
        )
        .unwrap();
        staged.write_chunk(b"a").unwrap();
        drop(staged);
        assert!(!dir.path().join("file5.bin").exists());
        assert_eq!(std::fs::read(dir.path().join("file0.bin")).unwrap(), [1; 8]);
        assert_eq!(
            pick_batch(&manifest, dir.path(), SizeBand::Any, 5)
                .unwrap()
                .files
                .len(),
            1
        );
    }

    #[test]
    fn reject_no_checksum_or_oversized_file() {
        let mut invalid = ManifestFile::new("big.dat".into(), MAX_FILE_BYTES + 1);
        invalid.sha_content = Some([1; 20]);
        let manifest = DepotManifest::new(vec![invalid]);
        assert!(pick_file(&manifest).is_err());
    }
}

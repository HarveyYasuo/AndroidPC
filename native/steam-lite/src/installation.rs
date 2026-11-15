//! 0.6.9 explicit, offline, multi-depot assembly. Receipts only index
//! content verified with a live authorized Steam manifest in 0.6.9.
//! The caller must possess a current same-generation PICS lease for EACH
//! selected depot. Does NOT claim selection includes every needed depot.
use crate::{auth, depot, downloads, install_metadata, installation_receipt};
use installation_receipt::DepotReceipt;
use serde::Serialize;
use sha1::{Digest, Sha1};
use std::collections::{BTreeMap, HashSet};
use std::fs::{self, OpenOptions};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};

const MAX_SELECTED_DEPOTS: usize = 12;
const RESERVE_BYTES: u64 = 256 * 1024 * 1024;
const BUFFER_BYTES: usize = 64 * 1024;

#[derive(Clone)]
struct InstallEntry {
    relative: String,
    size: u64,
    sha: [u8; 20],
    source: PathBuf,
}

struct InstallPlan {
    entries: Vec<InstallEntry>,
    duplicate_files: u32,
    total_bytes: u64,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InstallSnapshot {
    pub phase: &'static str,
    pub app_id: u32,
    pub selected_depots: u32,
    pub verified_depots: u32,
    pub total_files: u32,
    pub duplicate_files: u32,
    pub bytes_total: u64,
    pub files_copied: u32,
    pub bytes_copied: u64,
    /// Complete staged files reused from an interrupted previous assembly.
    pub files_reused: u32,
    pub bytes_reused: u64,
    pub executable_count: u32,
    pub executables: Vec<install_metadata::PeReport>,
    pub error_code: Option<&'static str>,
}

impl Default for InstallSnapshot {
    fn default() -> Self {
        Self {
            phase: "idle",
            app_id: 0,
            selected_depots: 0,
            verified_depots: 0,
            total_files: 0,
            duplicate_files: 0,
            bytes_total: 0,
            files_copied: 0,
            bytes_copied: 0,
            files_reused: 0,
            bytes_reused: 0,
            executable_count: 0,
            executables: Vec::new(),
            error_code: None,
        }
    }
}

#[derive(Default)]
struct State {
    generation: u64,
    snapshot: InstallSnapshot,
    // Never serialized: the exact depot+manifest set approved in the plan.
    approved: Vec<(u32, u64)>,
}

struct Controller {
    state: Arc<Mutex<State>>,
    cancelled: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}

impl Default for Controller {
    fn default() -> Self {
        Self {
            state: Arc::new(Mutex::new(State::default())),
            cancelled: Arc::new(AtomicBool::new(false)),
            worker: None,
        }
    }
}
static CONTROLLER: OnceLock<Mutex<Controller>> = OnceLock::new();

fn ctrl() -> &'static Mutex<Controller> {
    CONTROLLER.get_or_init(|| Mutex::new(Controller::default()))
}
fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}
fn publish(state: &Arc<Mutex<State>>, gen: u64, update: impl FnOnce(&mut InstallSnapshot)) {
    let mut state = lock(state);
    if state.generation == gen {
        update(&mut state.snapshot);
    }
}
pub fn snapshot_json() -> String {
    let snapshot = {
        let service = lock(ctrl());
        let state = lock(&service.state);
        state.snapshot.clone()
    };
    serde_json::to_string(&snapshot).unwrap_or_else(|_| {
        String::from(r#"{"phase":"error","appId":0,"selectedDepots":0,"verifiedDepots":0,"totalFiles":0,"duplicateFiles":0,"bytesTotal":0,"filesCopied":0,"bytesCopied":0,"errorCode":"SERIALIZATION_FAILED"}"#)
    })
}

pub fn begin(
    app_id: u32,
    depot_ids: Vec<u32>,
    root: PathBuf,
    available_bytes: u64,
    execute: bool,
) -> bool {
    if app_id == 0 || depot_ids.is_empty() || depot_ids.len() > MAX_SELECTED_DEPOTS {
        return false;
    }
    if depot_ids.iter().any(|id| *id == 0) {
        return false;
    }
    let mut set = HashSet::new();
    if !depot_ids.iter().all(|id| set.insert(*id)) {
        return false;
    }
    if crate::cdn_pilot::is_running() || depot::is_running() {
        return false;
    }
    let mut service = lock(ctrl());
    if service
        .worker
        .as_ref()
        .is_some_and(|worker| !worker.is_finished())
    {
        return false;
    }
    // Every selection is explicitly supplied by the user. We do not guess
    // which language/architecture depots make a complete Steam installation.
    let mut resolved = Vec::new();
    let mut auth_generation = None;
    for depot_id in depot_ids {
        let Some((manifest_id, generation)) = depot::public_manifest_lease(app_id, depot_id) else {
            return false;
        };
        if auth_generation.is_some_and(|g| g != generation)
            || auth::credential_for_pics_lease(app_id, generation).is_none()
        {
            return false;
        }
        auth_generation = Some(generation);
        resolved.push((depot_id, manifest_id));
    }
    resolved.sort_unstable_by_key(|p| p.0);
    if execute {
        let state = lock(&service.state);
        if state.snapshot.phase != "planned"
            || state.snapshot.app_id != app_id
            || state.approved != resolved
        {
            return false;
        }
    }
    if let Some(worker) = service.worker.take() {
        let _ = worker.join();
    }
    service.cancelled.store(false, Ordering::SeqCst);
    let generation = {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = InstallSnapshot {
            phase: if execute { "checking" } else { "planning" },
            app_id,
            selected_depots: resolved.len() as u32,
            ..InstallSnapshot::default()
        };
        // Do not leave a previous successful plan authorised on failure.
        state.approved.clear();
        state.generation
    };
    let state = Arc::clone(&service.state);
    let cancel = Arc::clone(&service.cancelled);
    let worker = thread::Builder::new()
        .name("steam-lite-install".into())
        .spawn(move || {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                run(
                    &state,
                    &cancel,
                    generation,
                    app_id,
                    &resolved,
                    &root,
                    available_bytes,
                    execute,
                )
            }));
            let outcome = result.unwrap_or(Err("INSTALL_WORKER_PANIC"));
            match outcome {
                Ok(outcome) => {
                    let mut current = lock(&state);
                    if current.generation == generation {
                        current.snapshot.phase = match outcome {
                            RunOutcome::Planned => "planned",
                            RunOutcome::ExistingVerified => "existing_verified",
                            RunOutcome::Assembled => "assembled",
                        };
                        if outcome == RunOutcome::Planned {
                            current.approved = resolved;
                        }
                        current.snapshot.error_code = None;
                    }
                }
                Err(code) => publish(&state, generation, |s| {
                    s.phase = if code == "INSTALL_CANCELLED" {
                        "cancelled"
                    } else {
                        "error"
                    };
                    s.error_code = if code == "INSTALL_CANCELLED" {
                        None
                    } else {
                        Some(code)
                    };
                }),
            }
        });
    match worker {
        Ok(worker) => {
            service.worker = Some(worker);
            true
        }
        Err(_) => {
            publish(&service.state, generation, |s| {
                s.phase = "error";
                s.error_code = Some("INSTALL_THREAD_FAILED");
            });
            false
        }
    }
}

pub fn cancel() {
    let service = lock(ctrl());
    service.cancelled.store(true, Ordering::SeqCst);
}

/// A diagnostic may inspect only an executable shown by the most recent
/// in-memory, fully revalidated installation of this exact AppID.
pub fn current_verified_executable(app_id: u32, relative: &str) -> bool {
    let service = lock(ctrl());
    let state = lock(&service.state);
    state.snapshot.app_id == app_id
        && matches!(state.snapshot.phase, "existing_verified" | "assembled")
        && state
            .snapshot
            .executables
            .iter()
            .any(|entry| entry.path == relative)
}
fn check_live(cancel: &AtomicBool, lease: u64) -> Result<(), &'static str> {
    if cancel.load(Ordering::SeqCst) {
        return Err("INSTALL_CANCELLED");
    }
    if !auth::download_lease_valid(lease) {
        return Err("INSTALL_AUTH_CHANGED");
    }
    Ok(())
}

fn digest_from_hex(value: &str) -> Result<[u8; 20], &'static str> {
    if value.len() != 40 || !value.is_ascii() {
        return Err("INSTALL_DIGEST_INVALID");
    }
    let mut digest = [0u8; 20];
    for (i, byte) in digest.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&value[i * 2..i * 2 + 2], 16)
            .map_err(|_| "INSTALL_DIGEST_INVALID")?;
    }
    Ok(digest)
}

/// Reject conflicting paths between depots; allow exact-identical payloads.
fn combine(
    root: &Path,
    app_id: u32,
    receipts: &[(u32, u64, DepotReceipt)],
) -> Result<InstallPlan, &'static str> {
    let mut paths = BTreeMap::<String, InstallEntry>::new();
    let mut duplicates = 0u32;
    let mut bytes = 0u64;
    for (depot_id, manifest_id, receipt) in receipts {
        let source = installation_receipt::depot_source(root, app_id, *depot_id, *manifest_id);
        for file in &receipt.files {
            let normalized =
                downloads::normalized_path(&file.path).map_err(|_| "INSTALL_UNSAFE_PATH")?;
            let relative = normalized.to_string_lossy().replace('\\', "/");
            let key = relative.to_lowercase();
            let sha = digest_from_hex(&file.sha1)?;
            if key == install_metadata::RECORD_NAME || key == ".steam-lite-install-record.json.part"
            {
                return Err("INSTALL_RESERVED_METADATA_PATH");
            }
            if let Some(existing) = paths.get(&key) {
                if existing.sha != sha || existing.size != file.size {
                    return Err("INSTALL_DEPOT_FILE_CONFLICT");
                }
                duplicates += 1;
                continue;
            }
            bytes = bytes
                .checked_add(file.size)
                .ok_or("INSTALL_SIZE_OVERFLOW")?;
            paths.insert(
                key,
                InstallEntry {
                    relative,
                    size: file.size,
                    sha,
                    source: source.join(normalized),
                },
            );
        }
    }
    // Prevent collisions against names used by the atomic staging writer.
    // A manifest filename may otherwise be mistaken for another file's
    // temporary artifact, causing data loss or a blocked publication.
    for key in paths.keys() {
        let (prefix, leaf) = match key.rsplit_once('/') {
            Some((parent, leaf)) => (format!("{parent}/"), leaf),
            None => (String::new(), key.as_str()),
        };
        let partial = format!("{prefix}.{leaf}.steam-lite.part");
        let nested = format!("{partial}/");
        if paths.contains_key(&partial)
            || paths
                .range(nested.clone()..)
                .next()
                .is_some_and(|(name, _)| name.starts_with(&nested))
        {
            return Err("INSTALL_STAGING_NAME_COLLISION");
        }
    }
    // Check EVERY ancestor, not only adjacent sorted entries: "a!",
    // "a-1", etc. can sort between "a" and "a/b".
    for key in paths.keys() {
        let mut remaining = key.as_str();
        while let Some((parent, _)) = remaining.rsplit_once('/') {
            if paths.contains_key(parent) {
                return Err("INSTALL_FILE_DIRECTORY_COLLISION");
            }
            remaining = parent;
        }
    }
    let total_bytes = bytes;
    Ok(InstallPlan {
        entries: paths.into_values().collect(),
        duplicate_files: duplicates,
        total_bytes,
    })
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum RunOutcome {
    Planned,
    ExistingVerified,
    Assembled,
}

fn verify_existing_assembly(
    dir: &Path,
    plan: &InstallPlan,
    should_abort: &dyn Fn() -> bool,
) -> Result<(), &'static str> {
    let metadata = fs::symlink_metadata(dir).map_err(|_| "INSTALL_EXISTING_MISSING")?;
    if !metadata.file_type().is_dir() {
        return Err("INSTALL_EXISTING_NOT_DIRECTORY");
    }
    let mut expected = HashSet::new();
    for entry in &plan.entries {
        if should_abort() {
            return Err("INSTALL_VERIFY_INTERRUPTED");
        }
        match downloads::inspect_existing_with_abort(
            dir,
            &entry.relative,
            entry.size,
            entry.sha,
            should_abort,
        ) {
            Ok(downloads::ExistingFile::Verified) => {}
            Err(downloads::StageError::Aborted) => {
                return Err("INSTALL_VERIFY_INTERRUPTED");
            }
            _ => return Err("INSTALL_EXISTING_FILE_MISMATCH"),
        }
        expected.insert(entry.relative.to_lowercase());
    }
    let mut stack = vec![dir.to_path_buf()];
    let mut visited = 0usize;
    while let Some(current) = stack.pop() {
        for item in fs::read_dir(&current).map_err(|_| "INSTALL_EXISTING_SCAN")? {
            let item = item.map_err(|_| "INSTALL_EXISTING_SCAN")?;
            visited += 1;
            if visited > 100_000 {
                return Err("INSTALL_EXISTING_TOO_MANY_ENTRIES");
            }
            let type_ = item.file_type().map_err(|_| "INSTALL_EXISTING_SCAN")?;
            if type_.is_dir() {
                stack.push(item.path());
            } else if type_.is_file() {
                let path = item.path();
                let rel = path
                    .strip_prefix(dir)
                    .map_err(|_| "INSTALL_EXISTING_PATH")?;
                let rel = rel.to_string_lossy().replace('\\', "/").to_lowercase();
                if rel != install_metadata::RECORD_NAME && !expected.remove(&rel) {
                    return Err("INSTALL_EXISTING_EXTRA_FILE");
                }
            } else {
                return Err("INSTALL_EXISTING_UNSAFE_ENTRY");
            }
        }
    }
    if !expected.is_empty() {
        return Err("INSTALL_EXISTING_MISSING_FILE");
    }
    Ok(())
}

/// Restore a crash-interrupted installation in the app-private staging
/// directory. No unknown file, directory, or symlink is ever deleted or
/// followed. Only exact manifest-named regular files are reused after SHA-1
/// revalidation. Interrupted .part files are discarded and copied anew.
fn prepare_stage(
    stage: &Path,
    plan: &InstallPlan,
    should_abort: &dyn Fn() -> bool,
) -> Result<HashSet<String>, &'static str> {
    if should_abort() {
        return Err("INSTALL_VERIFY_INTERRUPTED");
    }
    match fs::symlink_metadata(stage) {
        Ok(meta) if !meta.file_type().is_dir() => return Err("INSTALL_STAGE_NOT_DIRECTORY"),
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir(stage).map_err(|_| "INSTALL_STAGE_CREATE")?;
        }
        Err(_) => return Err("INSTALL_STAGE_INSPECT"),
    }
    let mut expected_files = HashSet::<String>::new();
    let mut expected_partials = HashSet::<String>::new();
    let mut expected_directories = HashSet::<String>::new();
    for entry in &plan.entries {
        let relative =
            downloads::normalized_path(&entry.relative).map_err(|_| "INSTALL_STAGE_UNSAFE_PATH")?;
        let relative = relative
            .to_str()
            .ok_or("INSTALL_STAGE_UNSAFE_PATH")?
            .to_owned();
        expected_files.insert(relative.clone());
        let leaf = relative
            .rsplit('/')
            .next()
            .ok_or("INSTALL_STAGE_UNSAFE_PATH")?;
        let partial = match relative.rsplit_once('/') {
            Some((parent, _)) => format!("{parent}/.{leaf}.steam-lite.part"),
            None => format!(".{leaf}.steam-lite.part"),
        };
        expected_partials.insert(partial);
        let mut prefix = String::new();
        let components: Vec<&str> = relative.split('/').collect();
        for component in &components[..components.len() - 1] {
            if !prefix.is_empty() {
                prefix.push('/');
            }
            prefix.push_str(component);
            expected_directories.insert(prefix.clone());
        }
    }
    const RECORD_PART: &str = ".steam-lite-install-record.json.part";
    let mut stack = vec![stage.to_path_buf()];
    let mut visited = 0usize;
    while let Some(parent) = stack.pop() {
        if should_abort() {
            return Err("INSTALL_VERIFY_INTERRUPTED");
        }
        for item in fs::read_dir(&parent).map_err(|_| "INSTALL_STAGE_SCAN")? {
            let item = item.map_err(|_| "INSTALL_STAGE_SCAN")?;
            visited += 1;
            if visited > 100_000 {
                return Err("INSTALL_STAGE_TOO_MANY_ENTRIES");
            }
            let path = item.path();
            let relative = path
                .strip_prefix(stage)
                .map_err(|_| "INSTALL_STAGE_UNSAFE_PATH")?
                .to_str()
                .ok_or("INSTALL_STAGE_UNSAFE_PATH")?
                .to_owned();
            let kind = item.file_type().map_err(|_| "INSTALL_STAGE_SCAN")?;
            if kind.is_dir() && expected_directories.contains(&relative) {
                stack.push(path);
            } else if kind.is_file()
                && (expected_files.contains(&relative)
                    || expected_partials.contains(&relative)
                    || relative == install_metadata::RECORD_NAME
                    || relative == RECORD_PART)
            {
                // Accepted known name; hashes and sizes are checked below.
            } else {
                return Err("INSTALL_STAGE_UNEXPECTED_ENTRY");
            }
        }
    }
    let mut reused = HashSet::<String>::new();
    for entry in &plan.entries {
        if should_abort() {
            return Err("INSTALL_VERIFY_INTERRUPTED");
        }
        match downloads::inspect_existing_with_abort(
            stage,
            &entry.relative,
            entry.size,
            entry.sha,
            should_abort,
        ) {
            Ok(downloads::ExistingFile::Verified) => {
                reused.insert(entry.relative.clone());
                // A partial alongside a published file is ambiguous; preserve it
                // for inspection rather than deleting unknown content.
                let relative = downloads::normalized_path(&entry.relative)
                    .map_err(|_| "INSTALL_STAGE_UNSAFE_PATH")?;
                let parent = stage
                    .join(relative)
                    .parent()
                    .ok_or("INSTALL_STAGE_UNSAFE_PATH")?
                    .to_path_buf();
                let leaf = entry
                    .relative
                    .rsplit('/')
                    .next()
                    .ok_or("INSTALL_STAGE_UNSAFE_PATH")?;
                let partial = parent.join(format!(".{leaf}.steam-lite.part"));
                if fs::symlink_metadata(partial).is_ok() {
                    return Err("INSTALL_STAGE_PARTIAL_CONFLICT");
                }
            }
            Ok(downloads::ExistingFile::Missing) => {}
            Err(downloads::StageError::Aborted) => {
                return Err("INSTALL_VERIFY_INTERRUPTED");
            }
            Err(_) => return Err("INSTALL_STAGE_FILE_MISMATCH"),
        }
    }
    // The scan and all staged content verification succeeded. Remove only
    // previously written temporary files with paths derived from the plan.
    for entry in &plan.entries {
        if !reused.contains(&entry.relative) {
            downloads::discard_stale_partial(stage, &entry.relative)
                .map_err(|_| "INSTALL_STAGE_PARTIAL_CLEANUP")?;
        }
    }
    let record_part = stage.join(RECORD_PART);
    match fs::symlink_metadata(&record_part) {
        Ok(meta) if meta.file_type().is_file() => {
            fs::remove_file(record_part).map_err(|_| "INSTALL_STAGE_RECORD_CLEANUP")?;
        }
        Ok(_) => return Err("INSTALL_STAGE_UNEXPECTED_ENTRY"),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err("INSTALL_STAGE_SCAN"),
    }
    Ok(reused)
}

fn required_copy_bytes(plan: &InstallPlan, reused: &HashSet<String>) -> Result<u64, &'static str> {
    plan.entries
        .iter()
        .filter(|entry| !reused.contains(&entry.relative))
        .try_fold(RESERVE_BYTES, |sum, entry| {
            sum.checked_add(entry.size).ok_or("INSTALL_SIZE_OVERFLOW")
        })
}

struct StageCleanup(PathBuf);
impl Drop for StageCleanup {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn publish_directory_no_replace(source: &Path, destination: &Path) -> Result<(), &'static str> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::ffi::CString;
        use std::os::unix::ffi::OsStrExt;
        let src =
            CString::new(source.as_os_str().as_bytes()).map_err(|_| "INSTALL_PUBLISH_PATH")?;
        let dst =
            CString::new(destination.as_os_str().as_bytes()).map_err(|_| "INSTALL_PUBLISH_PATH")?;
        let result = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                src.as_ptr(),
                libc::AT_FDCWD,
                dst.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if result == 0 {
            return Ok(());
        }
        Err("INSTALL_PUBLISH_FAILED")
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (source, destination);
        Err("INSTALL_PUBLISH_UNSUPPORTED")
    }
}

fn run(
    state: &Arc<Mutex<State>>,
    cancel: &AtomicBool,
    generation: u64,
    app_id: u32,
    depots: &[(u32, u64)],
    root: &Path,
    available_bytes: u64,
    execute: bool,
) -> Result<RunOutcome, &'static str> {
    let mut receipts = Vec::new();
    for (depot_id, manifest_id) in depots {
        let (_, lease) =
            depot::public_manifest_lease(app_id, *depot_id).ok_or("INSTALL_DEPOT_LEASE_LOST")?;
        check_live(cancel, lease)?;
        let abort = || cancel.load(Ordering::SeqCst) || !auth::download_lease_valid(lease);
        let receipt = match installation_receipt::load_verified_with_abort(
            root,
            app_id,
            *depot_id,
            *manifest_id,
            &abort,
        ) {
            Err("RECEIPT_VERIFICATION_INTERRUPTED") => {
                check_live(cancel, lease)?;
                return Err("INSTALL_VERIFY_INTERRUPTED");
            }
            result => result?,
        };
        receipts.push((*depot_id, *manifest_id, receipt));
        publish(state, generation, |s| s.verified_depots += 1);
    }
    let plan = combine(root, app_id, &receipts)?;
    publish(state, generation, |s| {
        s.total_files = plan.entries.len() as u32;
        s.duplicate_files = plan.duplicate_files;
        s.bytes_total = plan.total_bytes;
    });
    let installed_dir = install_metadata::installation_dir(root, app_id);
    let entry_details: Vec<(String, u64)> = plan
        .entries
        .iter()
        .map(|entry| (entry.relative.clone(), entry.size))
        .collect();
    if !execute {
        match fs::symlink_metadata(&installed_dir) {
            Ok(_) => {
                // Upgrade a 0.6.9 copy after fully revalidating all content.
                // Create a tiny registry record; never allocate another copy.
                let (_, lease) = depot::public_manifest_lease(app_id, depots[0].0)
                    .ok_or("INSTALL_DEPOT_LEASE_LOST")?;
                let abort = || cancel.load(Ordering::SeqCst) || !auth::download_lease_valid(lease);
                if let Err(code) = verify_existing_assembly(&installed_dir, &plan, &abort) {
                    if code == "INSTALL_VERIFY_INTERRUPTED" {
                        check_live(cancel, lease)?;
                    }
                    return Err(code);
                }
                let record = install_metadata::create_record(
                    app_id,
                    depots,
                    &installed_dir,
                    &entry_details,
                )?;
                check_live(cancel, lease)?;
                install_metadata::write_record(&installed_dir, &record)?;
                publish(state, generation, |s| {
                    s.executable_count = record.executable_count;
                    s.executables = record.executables.clone();
                });
                return Ok(RunOutcome::ExistingVerified);
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => return Err("INSTALL_EXISTING_INSPECT"),
        }
        return Ok(RunOutcome::Planned);
    }
    let output_parent = root
        .join("steam-lite-installations")
        .join(app_id.to_string());
    fs::create_dir_all(&output_parent).map_err(|_| "INSTALL_CREATE_ROOT")?;
    let dest = output_parent.join("public-windows");
    match fs::symlink_metadata(&dest) {
        Ok(_) => return Err("INSTALL_ALREADY_EXISTS"),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err("INSTALL_OUTPUT_INSPECT"),
    }
    let stage = output_parent.join(".public-windows.stage");
    let (_, lease) =
        depot::public_manifest_lease(app_id, depots[0].0).ok_or("INSTALL_DEPOT_LEASE_LOST")?;
    let abort = || cancel.load(Ordering::SeqCst) || !auth::download_lease_valid(lease);
    let reused = match prepare_stage(&stage, &plan, &abort) {
        Err("INSTALL_VERIFY_INTERRUPTED") => {
            check_live(cancel, lease)?;
            return Err("INSTALL_VERIFY_INTERRUPTED");
        }
        result => result?,
    };
    let needed = required_copy_bytes(&plan, &reused)?;
    if available_bytes < needed {
        // Preserve a recovered stage when storage is insufficient. Another
        // attempt can reuse those verified files after freeing space.
        return Err("INSTALL_LOW_STORAGE");
    }
    let cleanup = StageCleanup(stage.clone());
    publish(state, generation, |s| s.phase = "copying");
    let mut buffer = [0u8; BUFFER_BYTES];
    for entry in plan.entries {
        if reused.contains(&entry.relative) {
            publish(state, generation, |s| {
                s.files_reused += 1;
                s.bytes_reused = s.bytes_reused.saturating_add(entry.size);
            });
            continue;
        }
        let (_, lease) =
            depot::public_manifest_lease(app_id, depots[0].0).ok_or("INSTALL_DEPOT_LEASE_LOST")?;
        check_live(cancel, lease)?;
        let mut options = OpenOptions::new();
        options.read(true);
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.custom_flags(libc::O_NOFOLLOW);
        }
        let mut src = options
            .open(&entry.source)
            .map_err(|_| "INSTALL_SOURCE_OPEN")?;
        let mut output =
            downloads::VerifiedStagedFile::new(&stage, &entry.relative, entry.size, entry.sha)
                .map_err(|_| "INSTALL_TARGET_STAGE")?;
        loop {
            check_live(cancel, lease)?;
            let n = src.read(&mut buffer).map_err(|_| "INSTALL_SOURCE_READ")?;
            if n == 0 {
                break;
            }
            output
                .write_chunk(&buffer[..n])
                .map_err(|_| "INSTALL_TARGET_WRITE")?;
            publish(state, generation, |s| {
                s.bytes_copied = s.bytes_copied.saturating_add(n as u64);
            });
        }
        output.finish().map_err(|_| "INSTALL_FILE_SHA1_MISMATCH")?;
        publish(state, generation, |s| s.files_copied += 1);
    }
    // Every staged file was already SHA-1 verified; check for unexpected
    // files and build an immutable metadata index BEFORE atomic directory
    // publication. The index moves together with the verified directory.
    let record = install_metadata::create_record(app_id, depots, &stage, &entry_details)?;
    install_metadata::write_record(&stage, &record)?;
    // Re-check ALL exact manifest leases and cancellation immediately before
    // publishing, not before potentially slow record/PE metadata writes.
    // All selected depot leases must still be valid immediately before publish.
    for (depot_id, manifest) in depots {
        let (current, lease) =
            depot::public_manifest_lease(app_id, *depot_id).ok_or("INSTALL_DEPOT_LEASE_LOST")?;
        if current != *manifest {
            return Err("INSTALL_MANIFEST_CHANGED");
        }
        check_live(cancel, lease)?;
    }
    publish_directory_no_replace(&stage, &dest)?;
    std::mem::forget(cleanup);
    publish(state, generation, |s| {
        s.executable_count = record.executable_count;
        s.executables = record.executables.clone();
    });
    Ok(RunOutcome::Assembled)
}

#[cfg(test)]
mod tests {
    use super::*;
    use installation_receipt::ReceiptFile;
    use std::fs;

    fn r(app: u32, depot: u32, manifest: u64, pairs: &[(&str, &[u8])]) -> (u32, u64, DepotReceipt) {
        (
            depot,
            manifest,
            DepotReceipt {
                schema: 1,
                app_id: app,
                depot_id: depot,
                manifest_id: manifest.to_string(),
                files: pairs
                    .iter()
                    .map(|(path, data)| ReceiptFile {
                        path: path.to_string(),
                        size: data.len() as u64,
                        sha1: Sha1::digest(data)
                            .iter()
                            .map(|b| format!("{b:02x}"))
                            .collect(),
                    })
                    .collect(),
            },
        )
    }

    #[test]
    fn exact_duplicates_deduplicate_conflicting_payloads_stop() {
        let root = tempfile::tempdir().unwrap();
        let first = r(22, 1, 10, &[("a.bin", b"same")]);
        let second = r(22, 2, 20, &[("a.bin", b"same"), ("b.bin", b"other")]);
        let plan = combine(root.path(), 22, &[first.clone(), second]).unwrap();
        assert_eq!(plan.entries.len(), 2);
        assert_eq!(plan.duplicate_files, 1);
        assert_eq!(plan.total_bytes, 9);
        let different = r(22, 2, 20, &[("a.bin", b"bad")]);
        assert!(matches!(
            combine(root.path(), 22, &[first, different]),
            Err("INSTALL_DEPOT_FILE_CONFLICT")
        ));
    }

    #[test]
    fn file_as_directory_and_traversal_are_rejected() {
        let root = tempfile::tempdir().unwrap();
        assert!(matches!(
            combine(
                root.path(),
                2,
                &[r(2, 1, 10, &[("a", b"x")]), r(2, 2, 11, &[("a/b", b"x")]),]
            ),
            Err("INSTALL_FILE_DIRECTORY_COLLISION")
        ));
        assert!(matches!(
            combine(root.path(), 2, &[r(2, 1, 10, &[("../bad", b"x")])]),
            Err("INSTALL_UNSAFE_PATH")
        ));
    }

    #[test]
    fn nonadjacent_parent_path_collision_is_rejected() {
        let root = tempfile::tempdir().unwrap();
        assert!(matches!(
            combine(
                root.path(),
                2,
                &[
                    r(2, 1, 10, &[("a", b"x")]),
                    r(2, 2, 11, &[("a!", b"x")]),
                    r(2, 3, 12, &[("a/b", b"x")]),
                ]
            ),
            Err("INSTALL_FILE_DIRECTORY_COLLISION")
        ));
    }

    #[test]
    fn validates_legacy_assembly_without_creating_duplicate_copy() {
        let root = tempfile::tempdir().unwrap();
        let installed = install_metadata::installation_dir(root.path(), 42);
        let sha: [u8; 20] = Sha1::digest(b"original").into();
        let mut stage =
            downloads::VerifiedStagedFile::new(&installed, "data/test.bin", 8, sha).unwrap();
        stage.write_chunk(b"original").unwrap();
        stage.finish().unwrap();
        let plan = InstallPlan {
            entries: vec![InstallEntry {
                relative: "data/test.bin".into(),
                size: 8,
                sha,
                source: installed.join("data/test.bin"),
            }],
            duplicate_files: 0,
            total_bytes: 8,
        };
        verify_existing_assembly(&installed, &plan, &|| false).unwrap();
        let index = install_metadata::create_record(
            42,
            &[(123, 456)],
            &installed,
            &[("data/test.bin".into(), 8)],
        )
        .unwrap();
        install_metadata::write_record(&installed, &index).unwrap();
        verify_existing_assembly(&installed, &plan, &|| false).unwrap();
        assert_eq!(
            fs::read(installed.join("data/test.bin")).unwrap(),
            b"original"
        );
        fs::write(installed.join("other.bin"), b"x").unwrap();
        assert!(matches!(
            verify_existing_assembly(&installed, &plan, &|| false),
            Err("INSTALL_EXISTING_EXTRA_FILE")
        ));
        fs::remove_file(installed.join("other.bin")).unwrap();
        fs::write(installed.join("data/test.bin"), b"modified").unwrap();
        assert!(matches!(
            verify_existing_assembly(&installed, &plan, &|| false),
            Err("INSTALL_EXISTING_FILE_MISMATCH")
        ));
    }

    #[test]
    fn rejects_manifest_names_colliding_with_internal_stage_files() {
        let root = tempfile::tempdir().unwrap();
        let a = r(42, 1, 100, &[("a.bin", b"abc")]);
        let b = r(42, 2, 101, &[(".a.bin.steam-lite.part", b"abc")]);
        assert!(matches!(
            combine(root.path(), 42, &[a, b]),
            Err("INSTALL_STAGING_NAME_COLLISION")
        ));
        let a = r(42, 1, 100, &[("a.bin", b"abc")]);
        let b = r(42, 2, 101, &[(".a.bin.steam-lite.part/child", b"abc")]);
        assert!(matches!(
            combine(root.path(), 42, &[a, b]),
            Err("INSTALL_STAGING_NAME_COLLISION")
        ));
        let a = r(
            42,
            1,
            100,
            &[(".steam-lite-install-record.json.part", b"abc")],
        );
        assert!(matches!(
            combine(root.path(), 42, &[a]),
            Err("INSTALL_RESERVED_METADATA_PATH")
        ));
    }

    #[test]
    fn interrupted_multidepot_assembly_reuses_only_verified_staged_files() {
        let root = tempfile::tempdir().unwrap();
        let plan = combine(
            root.path(),
            42,
            &[
                r(
                    42,
                    1,
                    100,
                    &[("data/first.bin", b"abc"), ("shared.bin", b"same")],
                ),
                r(
                    42,
                    2,
                    101,
                    &[("shared.bin", b"same"), ("data/second.bin", b"second")],
                ),
            ],
        )
        .unwrap();
        assert_eq!(plan.entries.len(), 3);
        assert_eq!(plan.duplicate_files, 1);
        let stage = root.path().join("stage");
        fs::create_dir(&stage).unwrap();
        let sha: [u8; 20] = Sha1::digest(b"abc").into();
        let mut first =
            downloads::VerifiedStagedFile::new(&stage, "data/first.bin", 3, sha).unwrap();
        first.write_chunk(b"abc").unwrap();
        first.finish().unwrap();
        let partial = stage.join("data/.second.bin.steam-lite.part");
        fs::write(&partial, b"interrupted").unwrap();
        let recovered = prepare_stage(&stage, &plan, &|| false).unwrap();
        assert_eq!(recovered.len(), 1);
        assert!(recovered.contains("data/first.bin"));
        assert!(!partial.exists());
        assert_eq!(
            required_copy_bytes(&plan, &recovered).unwrap(),
            RESERVE_BYTES + 4 + 6
        );
        assert_eq!(fs::read(stage.join("data/first.bin")).unwrap(), b"abc");
        // The verified file can be reused in a second pass too.
        assert_eq!(prepare_stage(&stage, &plan, &|| false).unwrap(), recovered);
    }

    #[test]
    fn interrupted_stage_rejects_corruption_and_symlinks_without_deleting() {
        let root = tempfile::tempdir().unwrap();
        let plan = combine(root.path(), 42, &[r(42, 1, 100, &[("ok.bin", b"abc")])]).unwrap();
        let stage = root.path().join("stage");
        fs::create_dir(&stage).unwrap();
        fs::write(stage.join("ok.bin"), b"tampered").unwrap();
        assert!(matches!(
            prepare_stage(&stage, &plan, &|| false),
            Err("INSTALL_STAGE_FILE_MISMATCH")
        ));
        assert_eq!(fs::read(stage.join("ok.bin")).unwrap(), b"tampered");
        fs::remove_file(stage.join("ok.bin")).unwrap();
        fs::write(stage.join("unrelated.bin"), b"do not delete").unwrap();
        assert!(matches!(
            prepare_stage(&stage, &plan, &|| false),
            Err("INSTALL_STAGE_UNEXPECTED_ENTRY")
        ));
        assert_eq!(
            fs::read(stage.join("unrelated.bin")).unwrap(),
            b"do not delete"
        );
        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            fs::remove_file(stage.join("unrelated.bin")).unwrap();
            symlink("/tmp", stage.join("bad-link")).unwrap();
            assert!(matches!(
                prepare_stage(&stage, &plan, &|| false),
                Err("INSTALL_STAGE_UNEXPECTED_ENTRY")
            ));
        }
    }

    #[test]
    fn publication_never_overwrites_existing_destination() {
        let dir = tempfile::tempdir().unwrap();
        let source = dir.path().join("stage");
        let output = dir.path().join("installed");
        fs::create_dir(&source).unwrap();
        fs::create_dir(&output).unwrap();
        fs::write(output.join("keep.txt"), b"safe").unwrap();
        assert!(publish_directory_no_replace(&source, &output).is_err());
        assert_eq!(fs::read(output.join("keep.txt")).unwrap(), b"safe");
        assert!(source.exists());
    }
}

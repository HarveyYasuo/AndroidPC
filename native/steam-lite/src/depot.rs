//! On-demand Steam PICS depot discovery for the public branch.
//!
//! This code does NOT download any Steam content, request depot keys, store
//! credentials, or modify files. It uses a short-lived second CM connection
//! with the in-memory refresh token from the already approved QR session.
//! No credential or challenge is ever returned over JNI.

use crate::auth;
use serde::Serialize;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use steamroom::apps::AppDetails;
use steamroom::depot::AppId;
use steamroom_client::login::LoginBuilder;
use tokio::sync::oneshot;

// These fixed markers contain no Steam credentials, QR codes, URLs or
// untrusted server messages. They make native crashes diagnosable via
// adb logcat -s SteamLitePICS:I AndroidRuntime:E libc:F.
#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(
        priority: i32,
        tag: *const std::ffi::c_char,
        text: *const std::ffi::c_char,
    ) -> i32;
}

#[cfg(target_os = "android")]
fn diag(message: &'static [u8]) {
    // Every caller passes a fixed, NUL-terminated byte literal.
    if message.last() != Some(&0) {
        return;
    }
    unsafe {
        __android_log_write(
            4, // ANDROID_LOG_INFO
            b"SteamLitePICS\0".as_ptr().cast(),
            message.as_ptr().cast(),
        );
    }
}

#[cfg(not(target_os = "android"))]
fn diag(_message: &'static [u8]) {}

const LOGIN_TIMEOUT: Duration = Duration::from_secs(45);
const PICS_TIMEOUT: Duration = Duration::from_secs(45);
const MAX_DEPOTS: usize = 48;

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DepotInfo {
    pub depot_id: u32,
    pub name: Option<String>,
    // Steam manifest IDs are unsigned 64-bit integers: keep as decimal text.
    pub manifest_id: String,
    pub installed_size_bytes: Option<u64>,
    pub download_size_bytes: Option<u64>,
    pub os_list: Vec<String>,
    pub os_arch: Option<String>,
    pub language: Option<String>,
    pub shared: bool,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DepotSnapshot {
    pub phase: &'static str,
    pub app_id: u32,
    pub branch: &'static str,
    pub depots: Vec<DepotInfo>,
    pub truncated: bool,
    // Stable codes, never raw protocol errors containing session details.
    pub error_code: Option<&'static str>,
}

impl Default for DepotSnapshot {
    fn default() -> Self {
        Self {
            phase: "idle",
            app_id: 0,
            branch: "public",
            depots: Vec::new(),
            truncated: false,
            error_code: None,
        }
    }
}

#[derive(Default)]
struct State {
    generation: u64,
    snapshot: DepotSnapshot,
    // In-memory only, never included in the JNI snapshot.
    // Issued while the primary CM session was authenticated.
    auth_lease: Option<u64>,
}

struct Controller {
    state: Arc<Mutex<State>>,
    stop: Option<oneshot::Sender<()>>,
    worker: Option<JoinHandle<()>>,
}

impl Default for Controller {
    fn default() -> Self {
        Self {
            state: Arc::new(Mutex::new(State::default())),
            stop: None,
            worker: None,
        }
    }
}

static CONTROLLER: OnceLock<Mutex<Controller>> = OnceLock::new();

fn controller() -> &'static Mutex<Controller> {
    CONTROLLER.get_or_init(|| Mutex::new(Controller::default()))
}

fn lock<T>(value: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    value
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn publish(state: &Arc<Mutex<State>>, generation: u64, update: impl FnOnce(&mut DepotSnapshot)) {
    let mut current = lock(state);
    if current.generation == generation {
        update(&mut current.snapshot);
    }
}

fn fail(state: &Arc<Mutex<State>>, generation: u64, code: &'static str) {
    publish(state, generation, |s| {
        s.phase = "error";
        s.depots.clear();
        s.error_code = Some(code);
    });
}

/// Manifest candidate previously obtained by an explicit, successful PICS lookup.
/// It is checked again against Steam on each CDN pilot request.
fn scoped_public_manifest(state: &State, app_id: u32, depot_id: u32) -> Option<(u64, u64)> {
    if state.snapshot.phase != "ready" || state.snapshot.app_id != app_id {
        return None;
    }
    let generation = state.auth_lease?;
    let manifest = state
        .snapshot
        .depots
        .iter()
        .find(|d| d.depot_id == depot_id)?
        .manifest_id
        .parse::<u64>()
        .ok()?;
    Some((manifest, generation))
}

pub fn public_manifest_lease(app_id: u32, depot_id: u32) -> Option<(u64, u64)> {
    let service = lock(controller());
    let state = lock(&service.state);
    scoped_public_manifest(&state, app_id, depot_id)
}

pub fn public_manifest_id(app_id: u32, depot_id: u32) -> Option<u64> {
    public_manifest_lease(app_id, depot_id).map(|(manifest, _)| manifest)
}

/// A UI selection suggestion may use only the currently authenticated,
/// non-stale PICS snapshot. Metadata does not grant download permission.
pub fn authorized_depot_candidates(app_id: u32) -> Option<(Vec<DepotInfo>, bool)> {
    let (depots, truncated, lease) = {
        let service = lock(controller());
        let state = lock(&service.state);
        if state.snapshot.phase != "ready" || state.snapshot.app_id != app_id {
            return None;
        }
        (
            state.snapshot.depots.clone(),
            state.snapshot.truncated,
            state.auth_lease?,
        )
    };
    if !auth::download_lease_valid(lease)
        || auth::credential_for_pics_lease(app_id, lease).is_none()
    {
        return None;
    }
    Some((depots, truncated))
}

/// Used only to defer automatic reconnect while a PICS network request
/// legitimately holds its pre-disconnect auth lease.
pub fn is_running() -> bool {
    let service = lock(controller());
    service
        .worker
        .as_ref()
        .is_some_and(|worker| !worker.is_finished())
}

pub fn snapshot_json() -> String {
    let current = {
        let service = lock(controller());
        let state = lock(&service.state);
        state.snapshot.clone()
    };
    serde_json::to_string(&current).unwrap_or_else(|_| {
        String::from(r#"{"phase":"error","appId":0,"branch":"public","depots":[],"truncated":false,"errorCode":"SERIALIZATION_FAILED"}"#)
    })
}

/// The UI calls this ONLY after successful 2A preflight and user action.
/// Failure does not expose whether the account possesses any specific token.
pub fn begin(app_id: u32) -> bool {
    diag(b"PICS_START_REQUESTED\0");
    let (credential, auth_lease) = match auth::download_credential_and_lease(app_id) {
        Some(value) => value,
        None => {
            let service = lock(controller());
            let mut state = lock(&service.state);
            state.generation = state.generation.wrapping_add(1);
            state.snapshot = DepotSnapshot {
                phase: "error",
                app_id,
                error_code: Some("AUTHENTICATED_LIBRARY_REQUIRED"),
                ..DepotSnapshot::default()
            };
            diag(b"PICS_NO_SESSION\0");
            return false;
        }
    };

    let mut service = lock(controller());
    if service
        .worker
        .as_ref()
        .is_some_and(|worker| !worker.is_finished())
    {
        return false;
    }
    if let Some(worker) = service.worker.take() {
        let _ = worker.join();
    }
    service.stop = None;

    let generation = {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = DepotSnapshot {
            phase: "connecting",
            app_id,
            ..DepotSnapshot::default()
        };
        state.auth_lease = Some(auth_lease);
        state.generation
    };

    let state = Arc::clone(&service.state);
    let (stop_tx, stop_rx) = oneshot::channel();
    let worker = thread::Builder::new()
        .name("steam-lite-pics".to_owned())
        .spawn(move || {
            diag(b"PICS_WORKER_STARTED\0");
            let panic_state = Arc::clone(&state);
            let completed = catch_unwind(AssertUnwindSafe(|| {
                let runtime = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build();
                match runtime {
                    Ok(rt) => rt.block_on(discover(
                        state, generation, app_id, credential, auth_lease, stop_rx,
                    )),
                    Err(_) => fail(&state, generation, "RUNTIME_INIT"),
                }
            }));
            if completed.is_err() {
                // Do not let a Rust panic abort AndroidPC: report a stable
                // code without forwarding any untrusted panic payload.
                diag(b"PICS_WORKER_PANIC\0");
                fail(&panic_state, generation, "PICS_WORKER_PANIC");
            }
            diag(b"PICS_WORKER_DONE\0");
        });

    match worker {
        Ok(worker) => {
            service.worker = Some(worker);
            service.stop = Some(stop_tx);
            true
        }
        Err(_) => {
            fail(&service.state, generation, "WORKER_START");
            false
        }
    }
}

pub fn cancel() {
    let mut service = lock(controller());
    {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = DepotSnapshot::default();
        state.auth_lease = None;
    }
    if let Some(tx) = service.stop.take() {
        let _ = tx.send(());
    }
    // Avoid joining on Android's UI thread.
    drop(service);
    // A new account, cancelled PICS flow or sign-out must not leave a CDN
    // transfer attached to stale authorization.
    crate::cdn_pilot::cancel();
}

fn to_depot_info(details: &AppDetails) -> (Vec<DepotInfo>, bool) {
    let mut depots = Vec::new();
    let mut truncated = false;
    for depot in &details.depots {
        let windows_or_unrestricted = depot.config.os_list.is_empty()
            || depot
                .config
                .os_list
                .iter()
                .any(|platform| platform.eq_ignore_ascii_case("windows"));
        if !windows_or_unrestricted {
            continue;
        }
        let Some(manifest) = depot.manifest("public") else {
            continue;
        };
        if depots.len() >= MAX_DEPOTS {
            truncated = true;
            break;
        }
        depots.push(DepotInfo {
            depot_id: depot.id.0,
            name: depot.name.as_ref().map(|s| s.chars().take(120).collect()),
            manifest_id: manifest.manifest_id.0.to_string(),
            installed_size_bytes: manifest.size,
            download_size_bytes: manifest.download_size,
            os_list: depot.config.os_list.clone(),
            os_arch: depot.config.os_arch.clone(),
            language: depot.config.language.clone(),
            shared: depot.is_shared(),
        });
    }
    (depots, truncated)
}

async fn discover(
    state: Arc<Mutex<State>>,
    generation: u64,
    app_id: u32,
    credential: auth::DepotCredential,
    auth_lease: u64,
    mut stop: oneshot::Receiver<()>,
) {
    diag(b"PICS_TOKEN_LOGIN_BEGIN\0");
    let login = LoginBuilder::new()
        .device_name("AndroidPC Steam Lite")
        .with_refresh_token(credential.account_name, credential.refresh_token)
        .login();

    let logged_in = tokio::select! {
        biased;
        _ = &mut stop => return,
        result = tokio::time::timeout(LOGIN_TIMEOUT, login) => {
            match result {
                Ok(Ok(client)) => client,
                Ok(Err(_)) => {
                    diag(b"PICS_TOKEN_LOGIN_FAILED\0");
                    fail(&state, generation, "TOKEN_LOGIN_FAILED");
                    return;
                },
                Err(_) => {
                    diag(b"PICS_TOKEN_LOGIN_TIMEOUT\0");
                    fail(&state, generation, "TOKEN_LOGIN_TIMEOUT");
                    return;
                },
            }
        }
    };
    diag(b"PICS_TOKEN_LOGIN_OK\0");
    if !auth::download_lease_valid(auth_lease) {
        diag(b"PICS_SESSION_ENDED\0");
        fail(&state, generation, "SESSION_CHANGED");
        return;
    }
    diag(b"PICS_METADATA_BEGIN\0");
    publish(&state, generation, |s| s.phase = "querying_pics");

    let details = tokio::select! {
        biased;
        _ = &mut stop => return,
        result = tokio::time::timeout(PICS_TIMEOUT, logged_in.app_details(AppId(app_id))) => {
            match result {
                Ok(Ok(value)) => value,
                Ok(Err(_)) => {
                    diag(b"PICS_REQUEST_FAILED\0");
                    fail(&state, generation, "PICS_REQUEST_FAILED");
                    return;
                },
                Err(_) => {
                    diag(b"PICS_REQUEST_TIMEOUT\0");
                    fail(&state, generation, "PICS_REQUEST_TIMEOUT");
                    return;
                },
            }
        }
    };
    if !auth::download_lease_valid(auth_lease) {
        fail(&state, generation, "SESSION_CHANGED");
        return;
    }
    diag(b"PICS_METADATA_OK\0");
    let (depots, truncated) = to_depot_info(&details);
    publish(&state, generation, |s| {
        s.phase = "ready";
        s.depots = depots;
        s.truncated = truncated;
        s.error_code = None;
    });
    diag(b"PICS_RESULT_PUBLISHED\0");
    // The temporary Steamroom CM connection is dropped immediately.
    // No credentials, depot key, or manifest body is returned over JNI.
}

#[cfg(test)]
mod tests {
    use super::*;
    use steamroom::apps::AppDetails;
    use steamroom::depot::AppId;
    use steamroom::types::key_value::parse_text_kv;

    #[test]
    fn public_depot_candidate_requires_ready_pics_and_original_auth_lease() {
        let mut state = State::default();
        state.snapshot.app_id = 3165680;
        state.snapshot.phase = "ready";
        state.snapshot.depots = vec![DepotInfo {
            depot_id: 3165681,
            manifest_id: "18446744073709550001".into(),
            ..DepotInfo::default()
        }];
        // A cached PICS document alone cannot grant a CDN attempt.
        assert_eq!(scoped_public_manifest(&state, 3165680, 3165681), None);
        state.auth_lease = Some(7);
        assert_eq!(
            scoped_public_manifest(&state, 3165680, 3165681),
            Some((18446744073709550001, 7)),
        );
        assert_eq!(scoped_public_manifest(&state, 3165680, 1), None);
        assert_eq!(scoped_public_manifest(&state, 42, 3165681), None);
        state.snapshot.phase = "error";
        assert_eq!(scoped_public_manifest(&state, 3165680, 3165681), None);
    }

    #[test]
    fn filters_macos_only_and_preserves_decimal_manifest_id() {
        let data = r#""123" {
            "depots" {
                "2" {
                    "name" "macOS"
                    "config" { "oslist" "macos" }
                    "manifests" { "public" { "gid" "18446744073709550001" } }
                }
                "4" {
                    "name" "Windows x64"
                    "config" { "oslist" "windows" "osarch" "64" }
                    "manifests" { "public" { "gid" "18446744073709550001" "size" "1024" } }
                }
            }
        }"#;
        let kv = parse_text_kv(data).unwrap();
        let app = AppDetails::from_key_values(AppId(123), kv);
        let (depots, truncated) = to_depot_info(&app);
        assert!(!truncated);
        assert_eq!(depots.len(), 1);
        assert_eq!(depots[0].depot_id, 4);
        assert_eq!(depots[0].manifest_id, "18446744073709550001");
        assert_eq!(depots[0].installed_size_bytes, Some(1024));
    }

    #[test]
    fn fresh_snapshot_has_no_credentials() {
        let json = serde_json::to_string(&DepotSnapshot::default()).unwrap();
        assert_eq!(DepotSnapshot::default().phase, "idle");
        assert!(!json.contains("refresh"));
        assert!(!json.contains("password"));
        assert!(!json.contains("token"));
    }
}

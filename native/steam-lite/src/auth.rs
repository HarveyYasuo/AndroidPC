//! Experimental, explicit opt-in Steam CM authentication.
//!
//! No passwords or credentials in logs. The optional Android Keystore vault
//! encrypts the refresh token; QR challenges remain only in process memory.
//! This is an experimental non-Valve client and must not ship to Play without
//! review of Valve's terms and the dependency's protocol behavior.

use serde::Serialize;
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use steam_cm_protocol::{AuthEvent, AuthMethod, FriendsEvent, RunCommand, SteamClient};
use tokio::sync::{mpsc, oneshot};

const QR_TIMEOUT: Duration = Duration::from_secs(300);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(60);
const LIBRARY_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_GAME_PREVIEW: usize = 40;
const MAX_QR_URL: usize = 2048;

#[derive(Clone, Default, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GamePreview {
    pub app_id: u32,
    pub name: String,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AuthSnapshot {
    pub phase: String,
    // Treat the QR challenge like a credential: never write it to a log or disk.
    pub qr_url: Option<String>,
    pub account_name: Option<String>,
    // SteamIDs are u64 and cannot be represented exactly as JS doubles.
    pub steam_id: Option<String>,
    pub owned_count: Option<usize>,
    pub games: Vec<GamePreview>,
    // Fixed error codes only, no free-form error text that could contain tokens.
    pub error_code: Option<String>,
    // Whether the active refresh token was stored encrypted in Android Keystore.
    pub session_saved: bool,
}

impl Default for AuthSnapshot {
    fn default() -> Self {
        Self {
            phase: "idle".to_owned(),
            qr_url: None,
            account_name: None,
            steam_id: None,
            owned_count: None,
            games: Vec::new(),
            error_code: None,
            session_saved: false,
        }
    }
}

/// Session token is never serialized in UI state or logged. It crosses JNI
/// only to the internal Android Keystore vault implementation.
#[derive(Clone)]
pub(crate) struct DepotCredential {
    pub account_name: String,
    pub refresh_token: String,
}

#[derive(Default)]
struct SessionState {
    generation: u64,
    snapshot: AuthSnapshot,
    // Complete list of library appids, never serialized through the QR state.
    owned_app_ids: Vec<u32>,
    depot_credential: Option<DepotCredential>,
}

struct Controller {
    state: Arc<Mutex<SessionState>>,
    cancel: Option<oneshot::Sender<()>>,
    worker: Option<JoinHandle<()>>,
}

impl Default for Controller {
    fn default() -> Self {
        Self {
            state: Arc::new(Mutex::new(SessionState::default())),
            cancel: None,
            worker: None,
        }
    }
}

static CONTROLLER: OnceLock<Mutex<Controller>> = OnceLock::new();

fn controller() -> &'static Mutex<Controller> {
    CONTROLLER.get_or_init(|| Mutex::new(Controller::default()))
}

// Recover a poisoned lock after an unexpected panic; never panic over JNI.
fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn change(
    state: &Arc<Mutex<SessionState>>,
    generation: u64,
    modify: impl FnOnce(&mut AuthSnapshot),
) {
    let mut guard = lock(state);
    if guard.generation == generation {
        modify(&mut guard.snapshot);
    }
}

fn fail(state: &Arc<Mutex<SessionState>>, generation: u64, code: &'static str) {
    let mut current = lock(state);
    let matched = current.generation == generation;
    if matched {
        current.depot_credential = None;
        current.owned_app_ids.clear();
        current.snapshot.phase = "error".into();
        current.snapshot.qr_url = None;
        current.snapshot.error_code = Some(code.into());
    }
    drop(current);
    // A stale QR worker must never cancel the newer session's depot lookup.
    if matched {
        crate::depot::cancel();
    }
}

/// True only while the logged-in Steam library is available.
pub fn library_contains(app_id: u32) -> bool {
    if app_id == 0 {
        return false;
    }
    let service = lock(controller());
    let state = lock(&service.state);
    state.snapshot.phase == "ready" && state.owned_app_ids.binary_search(&app_id).is_ok()
}

/// Clone the in-memory credential only for an explicit request from a
/// logged-in account with the selected app present in the loaded library.
/// Library membership is NOT authorization to download an individual depot.
pub(crate) fn active_depot_credential(app_id: u32) -> Option<DepotCredential> {
    download_credential_and_lease(app_id).map(|(credential, _lease)| credential)
}

/// Issue a short-lived lease ONLY while the user has a live authenticated
/// session, the app appears in Steam's loaded library, and a credential is
/// available. A CM drop does not revoke this already-issued lease: the
/// independent Steamroom connection still must authorize the depot itself.
/// Explicit sign-out or a replaced auth generation always invalidates it.
pub(crate) fn download_credential_and_lease(app_id: u32) -> Option<(DepotCredential, u64)> {
    if app_id == 0 {
        return None;
    }
    let service = lock(controller());
    let state = lock(&service.state);
    if state.snapshot.phase == "ready" && state.owned_app_ids.binary_search(&app_id).is_ok() {
        state
            .depot_credential
            .clone()
            .map(|credential| (credential, state.generation))
    } else {
        None
    }
}

/// Protect an ongoing transfer from continued work after explicit logout,
/// switch of Steam account or a failed authorization session. An unexpected
/// primary CM disconnect does not by itself invalidate a previously issued
/// download lease; the SECOND CM session and depot key must be authorized by
/// Steam before any content is accepted.
fn lease_matches(state: &SessionState, generation: u64) -> bool {
    state.generation == generation
        && !matches!(state.snapshot.phase.as_str(), "idle" | "error")
}

pub(crate) fn download_lease_valid(generation: u64) -> bool {
    let service = lock(controller());
    let state = lock(&service.state);
    lease_matches(&state, generation)
}

pub fn snapshot_json() -> String {
    let current = {
        let service = lock(controller());
        let state = lock(&service.state);
        state.snapshot.clone()
    };
    serde_json::to_string(&current).unwrap_or_else(|_| {
        r#"{"phase":"error","qrUrl":null,"accountName":null,"steamId":null,"ownedCount":null,"games":[],"errorCode":"STATE_SERIALIZATION"}"#.to_owned()
    })
}

/// Starts one explicit QR session. Returns false when a worker is still active.
/// The caller must not display success until the snapshot phase actually changes.
enum StartMode {
    Qr,
    Saved(DepotCredential),
}

pub fn begin_qr() -> bool {
    begin(StartMode::Qr)
}

/// Re-authenticate using an encrypted token restored from the app-private
/// Android Keystore vault. No QR is needed if Steam accepts the token.
pub fn begin_saved(credential: DepotCredential) -> bool {
    if credential.account_name.is_empty() || credential.refresh_token.is_empty() {
        return false;
    }
    begin(StartMode::Saved(credential))
}

fn begin(mode: StartMode) -> bool {
    // Prevent a prior account's depot catalog from surviving a new login.
    crate::depot::cancel();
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
    service.cancel = None;

    let generation = {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = AuthSnapshot {
            phase: match &mode {
                StartMode::Qr => "connecting",
                StartMode::Saved(_) => "restoring_session",
            }
            .into(),
            ..AuthSnapshot::default()
        };
        state.owned_app_ids.clear();
        state.depot_credential = None;
        state.generation
    };
    let state = Arc::clone(&service.state);
    let (stop_tx, stop_rx) = oneshot::channel();
    match thread::Builder::new()
        .name("steam-lite-qr".to_owned())
        .spawn(move || {
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build();
            match runtime {
                Ok(rt) => rt.block_on(authenticate(state, generation, stop_rx, mode)),
                Err(_) => fail(&state, generation, "RUNTIME_INIT"),
            }
        }) {
        Ok(worker) => {
            service.worker = Some(worker);
            service.cancel = Some(stop_tx);
            true
        }
        Err(_) => {
            fail(&service.state, generation, "THREAD_INIT");
            false
        }
    }
}

/// Invalidate the generation *before* asking the worker to terminate.
/// Any late callback from the cancelled worker is ignored.
pub fn cancel() {
    let mut service = lock(controller());
    {
        let mut state = lock(&service.state);
        state.generation = state.generation.wrapping_add(1);
        state.snapshot = AuthSnapshot::default();
        state.owned_app_ids.clear();
        state.depot_credential = None;
    }
    if let Some(tx) = service.cancel.take() {
        let _ = tx.send(());
    }
    // No blocking join here: the JNI call is usually made on the UI thread.
    drop(service);
    crate::depot::cancel();
}

async fn authenticate(
    state: Arc<Mutex<SessionState>>,
    generation: u64,
    mut stop: oneshot::Receiver<()>,
    mode: StartMode,
) {
    let mut client = SteamClient::new();
    let method = match mode {
        StartMode::Qr => AuthMethod::Qr,
        StartMode::Saved(credential) => {
            client.set_account_name_hint(credential.account_name);
            AuthMethod::RefreshToken(credential.refresh_token)
        }
    };
    let mut events = tokio::select! {
        biased;
        _ = &mut stop => return,
        response = tokio::time::timeout(CONNECT_TIMEOUT, client.begin_auth(method)) => {
            match response {
                Ok(Ok(receiver)) => receiver,
                Ok(Err(_)) => { fail(&state, generation, "CM_CONNECT"); return; }
                Err(_) => { fail(&state, generation, "CM_TIMEOUT"); return; }
            }
        }
    };

    let auth_timeout = tokio::time::sleep(QR_TIMEOUT);
    tokio::pin!(auth_timeout);

    loop {
        let event = tokio::select! {
            biased;
            _ = &mut stop => return,
            _ = &mut auth_timeout => { fail(&state, generation, "QR_TIMEOUT"); return; }
            ev = events.recv() => ev,
        };
        match event {
            Some(AuthEvent::QrChallenge(url)) => {
                // Restrict the data we forward to a QR bitmap. This is not a
                // general-purpose URL opener and does not launch another app.
                if !url.starts_with("https://") || url.len() > MAX_QR_URL {
                    fail(&state, generation, "INVALID_QR_CHALLENGE");
                    return;
                }
                change(&state, generation, |s| {
                    s.phase = "waiting_for_scan".into();
                    s.qr_url = Some(url);
                });
            }
            Some(AuthEvent::GuardRequired(_)) => {
                // If a saved token is no longer accepted, the user must
                // explicitly start a new Steam Guard QR challenge.
                change(&state, generation, |s| s.phase = "waiting_for_guard".into());
            }
            Some(AuthEvent::Success(session)) => {
                let credential = DepotCredential {
                    account_name: session.account_name,
                    refresh_token: session.refresh_token,
                };
                let mut current = lock(&state);
                if current.generation != generation {
                    return;
                }
                // Hold the generation lock during saving: explicit logout
                // waits until save completes before clearing the vault.
                let session_saved = crate::vault::save(&credential);
                current.depot_credential = Some(credential.clone());
                current.snapshot.phase = "library_loading".into();
                current.snapshot.qr_url = None;
                current.snapshot.account_name = Some(credential.account_name);
                current.snapshot.steam_id = Some(session.steamid.to_string());
                current.snapshot.session_saved = session_saved;
                current.snapshot.error_code = None;
                drop(current);
                break;
            }
            Some(AuthEvent::Failure(_)) => {
                fail(&state, generation, "AUTH_REJECTED");
                return;
            }
            None => {
                fail(&state, generation, "AUTH_CHANNEL_CLOSED");
                return;
            }
        }
    }

    // Keep the CM connection alive to obtain the library, then until sign-out.
    let (command_tx, command_rx) = mpsc::unbounded_channel();
    let (event_tx, mut event_rx) = mpsc::unbounded_channel();
    if command_tx.send(RunCommand::GetLibrary).is_err() {
        fail(&state, generation, "LIBRARY_REQUEST");
        return;
    }
    let keep_commands_alive = command_tx;

    let runner = client.run(command_rx, event_tx);
    tokio::pin!(runner);
    let library_timeout = tokio::time::sleep(LIBRARY_TIMEOUT);
    tokio::pin!(library_timeout);
    let mut pending_library = true;

    loop {
        tokio::select! {
            biased;
            _ = &mut stop => return,
            result = &mut runner => {
                let mut current = lock(&state);
                let matched = current.generation == generation;
                if matched {
                    current.owned_app_ids.clear();
                    current.depot_credential = None;
                    current.snapshot.phase = "disconnected".into();
                    current.snapshot.qr_url = None;
                    current.snapshot.error_code = if result.is_err() {
                        Some("CM_DISCONNECTED".into())
                    } else {
                        None
                    };
                }
                drop(current);
                if matched && !crate::cdn_pilot::is_running() {
                    // No CDN work is in progress: clear stale PICS metadata.
                    crate::depot::cancel();
                }
                // If a CDN pilot is active, the worker owns a generation-
                // scoped lease and independent Steamroom login. Do NOT cancel
                // it just because the primary Steam CM dropped. Explicit
                // logout still invalidates the lease and cancels the worker.
                return;
            }
            event = event_rx.recv() => {
                match event {
                    Some(FriendsEvent::OwnedGames(games)) => {
                        let count = games.len();
                        let previews: Vec<GamePreview> = games.iter()
                            .take(MAX_GAME_PREVIEW)
                            .map(|g| GamePreview { app_id: g.appid, name: g.name.clone() })
                            .collect();
                        let mut app_ids: Vec<u32> = games.iter().map(|g| g.appid).collect();
                        app_ids.sort_unstable();
                        app_ids.dedup();
                        let mut shared = lock(&state);
                        if shared.generation == generation {
                            shared.owned_app_ids = app_ids;
                            shared.snapshot.phase = "ready".into();
                            shared.snapshot.owned_count = Some(count);
                            shared.snapshot.games = previews;
                            shared.snapshot.error_code = None;
                        }
                        drop(shared);
                        pending_library = false;
                    }
                    Some(_) => {}
                    None => {
                        fail(&state, generation, "LIBRARY_CHANNEL_CLOSED");
                        return;
                    }
                }
            }
            _ = &mut library_timeout, if pending_library => {
                change(&state, generation, |s| {
                    s.phase = "library_unavailable".into();
                    s.error_code = Some("LIBRARY_TIMEOUT".into());
                });
                pending_library = false;
            }
        }
        // Keep the sender alive; otherwise the protocol's run loop exits.
        let _ = &keep_commands_alive;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_tokens_in_serialized_snapshot() {
        let example = AuthSnapshot {
            phase: "ready".into(),
            qr_url: None,
            account_name: Some("tester".into()),
            steam_id: Some("76561197960265728".into()),
            owned_count: Some(1),
            games: vec![GamePreview {
                app_id: 42,
                name: "Example".into(),
            }],
            error_code: None,
            session_saved: true,
        };
        let json = serde_json::to_string(&example).unwrap();
        assert!(json.contains("76561197960265728"));
        assert!(json.contains("ownedCount"));
        assert!(!json.contains("refresh_token"));
        assert!(!json.contains("password"));
    }

    #[test]
    fn lease_survives_transient_cm_disconnect_but_not_logout() {
        let mut state = SessionState::default();
        state.generation = 12;
        state.snapshot.phase = "ready".into();
        assert!(lease_matches(&state, 12));

        // Losing the primary CM does not revoke the authorized independent
        // worker. The worker still needs a fresh Steam login and depot key.
        state.snapshot.phase = "disconnected".into();
        assert!(lease_matches(&state, 12));

        // Explicit logout, account change and failed auth MUST revoke it.
        state.generation = 13;
        state.snapshot.phase = "idle".into();
        assert!(!lease_matches(&state, 12));
        assert!(!lease_matches(&state, 13));
        state.snapshot.phase = "error".into();
        assert!(!lease_matches(&state, 13));
    }

    #[test]
    fn cancelled_generation_cannot_publish_late_events() {
        let state = Arc::new(Mutex::new(SessionState::default()));
        change(&state, 0, |s| s.phase = "waiting_for_scan".into());
        {
            let mut shared = lock(&state);
            shared.generation = 1;
            shared.snapshot = AuthSnapshot::default();
        }
        change(&state, 0, |s| s.phase = "ready".into());
        assert_eq!(lock(&state).snapshot.phase, "idle");
    }
}

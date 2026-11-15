//! Native Steam Lite bridge. Optional QR authentication is entirely
//! opt-in and ephemeral; no passwords or tokens are persisted.
pub mod auth;
pub mod cdn_pilot;
pub mod depot;
mod depot_manager;
mod depot_resolution;
pub mod downloads;
mod install_metadata;
mod installation;
mod installation_receipt;
pub mod memory;
mod pe_preflight;
pub mod transfer_budget;
pub mod vault;

use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

/// The method is declared as an *instance* external method in SteamLiteBridge.kt.
/// Do not rename the Kotlin package/class/method without updating this symbol.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeVersion(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    let label = format!(
        "steam-lite-core/{CORE_VERSION} ({}-{})",
        std::env::consts::ARCH,
        std::env::consts::OS
    );
    match env.new_string(label) {
        Ok(java_string) => java_string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// RSS of the AndroidPC *process*, not the Rust library alone.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeProcessRssKiB(
    _env: JNIEnv,
    _this: JObject,
) -> jlong {
    memory::android_process_rss_kib()
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeMaxChunkKiB(
    _env: JNIEnv,
    _this: JObject,
) -> jlong {
    (transfer_budget::MAX_CHUNK_BYTES / 1024) as jlong
}

/// Explicit QR sign-in. Never logs tokens, challenges, or credentials.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeAuthStart(
    _env: JNIEnv,
    _this: JObject,
) -> jboolean {
    if auth::begin_qr() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Bounded JSON snapshot. QR URLs are sensitive; Android must not persist them.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeAuthSnapshot(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(auth::snapshot_json()) {
        Ok(java_string) => java_string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Cancel the session and clear all visible auth state without blocking JNI.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeAuthCancel(
    _env: JNIEnv,
    _this: JObject,
) {
    auth::cancel();
}

/// Install the app-private Android Keystore vault. All credential
/// transfers are restricted to this JNI-only instance, never to Compose.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeVaultConfigure(
    mut env: JNIEnv,
    _this: JObject,
    vault: JObject,
) -> jboolean {
    if vault::configure(&mut env, vault) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Restore an AES/GCM sealed session through Android Keystore and reconnect
/// on a Rust background thread; no token or password is returned to the UI.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeAuthResumeSaved(
    mut env: JNIEnv,
    _this: JObject,
    vault: JObject,
) -> jboolean {
    let Some(credential) = vault::restore(&mut env, vault) else {
        return JNI_FALSE;
    };
    if auth::begin_saved(credential) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/** Download planning only: does not fetch depots or write content. */
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDownloadPreflight(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    available_bytes: jlong,
) -> jstring {
    let selected = if app_id > 0 && app_id <= u32::MAX as jlong {
        app_id as u32
    } else {
        0
    };
    let plan = downloads::preflight(
        selected,
        available_bytes.max(0) as u64,
        auth::library_contains(selected),
    );
    let json = serde_json::to_string(&plan).unwrap_or_default();
    match env.new_string(json) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Initialize Android's *real platform trust manager* for the rustls client
/// that Steamroom uses. JNI 0.22 is required by the verifier 0.7.1; the
/// other Steam Lite methods intentionally remain on JNI 0.21.
/// Call this from Kotlin with applicationContext before PICS networking.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativePICSVerifierInit<
    'caller,
>(
    mut unowned_env: jni_v22::EnvUnowned<'caller>,
    _this: jni_v22::objects::JObject<'caller>,
    context: jni_v22::objects::JObject<'caller>,
) -> jni_v22::sys::jboolean {
    use jni_v22::errors::ThrowRuntimeExAndDefault;
    unowned_env
        .with_env(|env| -> jni_v22::errors::Result<jni_v22::sys::jboolean> {
            rustls_platform_verifier::android::init_with_env(env, context)?;
            Ok(jni_v22::sys::JNI_TRUE)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Begin an on-demand, read-only PICS discovery using an authenticated
/// Steam QR session. False means the request could not start.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotDiscoveryStart(
    _env: JNIEnv,
    _this: JObject,
    app_id: jlong,
) -> jboolean {
    if app_id > 0 && app_id <= u32::MAX as jlong && depot::begin(app_id as u32) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Only app/depot metadata is returned. Refresh tokens stay entirely in Rust.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotDiscoverySnapshot(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(depot::snapshot_json()) {
        Ok(data) => data.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotDiscoveryCancel(
    _env: JNIEnv,
    _this: JObject,
) {
    depot::cancel();
}

/// Explicit bounded Steam CDN pilot, never a full game install.
/// The root path must be supplied from Android's own app-private filesDir.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeCdnPilotStart(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    depot_id: jlong,
    private_root: JString,
    available_bytes: jlong,
    size_band: jint,
    max_files: jint,
) -> jboolean {
    if app_id <= 0
        || app_id > u32::MAX as jlong
        || depot_id <= 0
        || depot_id > u32::MAX as jlong
        || available_bytes <= 0
    {
        return JNI_FALSE;
    }
    let Some(size_band) = cdn_pilot::SizeBand::from_i32(size_band) else {
        return JNI_FALSE;
    };
    if !(1..=5).contains(&max_files) {
        return JNI_FALSE;
    }
    let root: String = match env.get_string(&private_root) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if root.is_empty() || root.len() > 1024 || !std::path::Path::new(&root).is_absolute() {
        return JNI_FALSE;
    }
    if cdn_pilot::begin(
        app_id as u32,
        depot_id as u32,
        std::path::PathBuf::from(root),
        available_bytes as u64,
        size_band,
        max_files as usize,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeCdnPilotSnapshot(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(cdn_pilot::snapshot_json()) {
        Ok(data) => data.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeCdnPilotCancel(
    _env: JNIEnv,
    _this: JObject,
) {
    cdn_pilot::cancel();
}

/// Plan or explicitly start the full authorized depot in app-private storage.
/// A start requires a preceding successful plan for this exact app/depot/manifest.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotManagerBegin(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    depot_id: jlong,
    private_root: JString,
    available_bytes: jlong,
    execute: jboolean,
) -> jboolean {
    if app_id <= 0
        || app_id > u32::MAX as jlong
        || depot_id <= 0
        || depot_id > u32::MAX as jlong
        || available_bytes <= 0
    {
        return JNI_FALSE;
    }
    let root: String = match env.get_string(&private_root) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if root.is_empty() || root.len() > 1024 || !std::path::Path::new(&root).is_absolute() {
        return JNI_FALSE;
    }
    if cdn_pilot::begin_depot(
        app_id as u32,
        depot_id as u32,
        std::path::PathBuf::from(root),
        available_bytes as u64,
        execute == JNI_TRUE,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotManagerPause(
    _env: JNIEnv,
    _this: JObject,
) {
    cdn_pilot::pause_depot();
}

/// Explicit local installation planning and assembly. No Steam content is
/// downloaded here. Depot selection comes from the UI; each must have a
/// current, authenticated public PICS manifest lease and verified receipt.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeInstallationBegin(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    depots_csv: JString,
    private_root: JString,
    available_bytes: jlong,
    execute: jboolean,
) -> jboolean {
    if app_id <= 0 || app_id > u32::MAX as jlong || available_bytes <= 0 {
        return JNI_FALSE;
    }
    let csv: String = match env.get_string(&depots_csv) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if csv.is_empty() || csv.len() > 128 {
        return JNI_FALSE;
    }
    let mut depots = Vec::new();
    for part in csv.split(',') {
        if part.is_empty() || part.starts_with('0') || part.len() > 10 {
            return JNI_FALSE;
        }
        let Ok(id) = part.parse::<u32>() else {
            return JNI_FALSE;
        };
        if id == 0 {
            return JNI_FALSE;
        }
        depots.push(id);
    }
    let root: String = match env.get_string(&private_root) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if root.is_empty() || root.len() > 1024 || !std::path::Path::new(&root).is_absolute() {
        return JNI_FALSE;
    }
    if installation::begin(
        app_id as u32,
        depots,
        std::path::PathBuf::from(root),
        available_bytes as u64,
        execute == JNI_TRUE,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeInstallationSnapshot(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(installation::snapshot_json()) {
        Ok(data) => data.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeInstallationCancel(
    _env: JNIEnv,
    _this: JObject,
) {
    installation::cancel();
}

/// Propose Windows x64 depots for a requested Steam language. The
/// proposal is metadata-only and ALWAYS requires explicit user approval.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeDepotRecommendation(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    language: JString,
) -> jstring {
    if app_id <= 0 || app_id > u32::MAX as jlong {
        return std::ptr::null_mut();
    }
    let language: String = match env.get_string(&language) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let payload = match depot::authorized_depot_candidates(app_id as u32) {
        Some((candidates, truncated)) => {
            let proposal =
                depot_resolution::suggest(app_id as u32, &candidates, truncated, &language);
            serde_json::to_string(&proposal).unwrap_or_default()
        }
        None => String::from(
            r#"{"status":"pics_not_ready","appId":0,"target":"windows-x64","language":"","candidateDepotIds":[],"excludedDepotIds":[],"requiresManualReview":true,"note":"PICS_AUTH_REQUIRED"}"#,
        ),
    };
    match env.new_string(payload) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Offline installation library index. Records are historical and need a
/// fresh authorized revalidation before any installation is considered ready.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeInstallationCatalog(
    mut env: JNIEnv,
    _this: JObject,
    private_root: JString,
) -> jstring {
    let root: String = match env.get_string(&private_root) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    if root.is_empty() || root.len() > 1024 || !std::path::Path::new(&root).is_absolute() {
        return std::ptr::null_mut();
    }
    let payload = install_metadata::catalog_json(std::path::Path::new(&root));
    match env.new_string(payload) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Read-only, bounded PE import inspection. Requires an in-memory
/// verified installation for this AppID and an executable from its snapshot.
/// This never invokes Wine, Box64, a binary loader, or the network.
#[no_mangle]
pub extern "system" fn Java_com_harvey_pcruntimeparaandroid_data_steamlite_SteamLiteBridge_nativeRuntimePePreflight(
    mut env: JNIEnv,
    _this: JObject,
    app_id: jlong,
    relative_path: JString,
    private_root: JString,
) -> jstring {
    let path: String = match env.get_string(&relative_path) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let root: String = match env.get_string(&private_root) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let payload = if app_id <= 0
        || app_id > u32::MAX as jlong
        || root.is_empty()
        || root.len() > 1024
        || !std::path::Path::new(&root).is_absolute()
        || path.is_empty()
        || path.len() > 256
        || !path.to_ascii_lowercase().ends_with(".exe")
        || !installation::current_verified_executable(app_id as u32, &path)
    {
        String::from(
            r#"{"status":"revalidation_required","path":"","machine":"unknown","format":"unknown","subsystem":"unknown","importsStatus":"not_checked","importedDlls":[],"importsTruncated":false,"observationOnly":true}"#,
        )
    } else {
        match downloads::normalized_path(&path) {
            Ok(relative) => {
                let parent =
                    install_metadata::installation_dir(std::path::Path::new(&root), app_id as u32);
                pe_preflight::report_json(&parent.join(relative), &path)
            }
            Err(_) => String::from(
                r#"{"status":"invalid_path","path":"","machine":"unknown","format":"unknown","subsystem":"unknown","importsStatus":"not_checked","importedDlls":[],"importsTruncated":false,"observationOnly":true}"#,
            ),
        }
    };
    match env.new_string(payload) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn core_version_is_non_empty() {
        assert!(!super::CORE_VERSION.is_empty());
    }
}

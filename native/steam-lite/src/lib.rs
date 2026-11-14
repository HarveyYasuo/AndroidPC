//! Native phase-0 bridge. Authentication, Steam Guard, library and CDN
//! functions are intentionally absent until API and security review.
pub mod memory;
pub mod transfer_budget;

use jni::objects::JObject;
use jni::sys::{jlong, jstring};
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

#[cfg(test)]
mod tests {
    #[test]
    fn core_version_is_non_empty() {
        assert!(!super::CORE_VERSION.is_empty());
    }
}

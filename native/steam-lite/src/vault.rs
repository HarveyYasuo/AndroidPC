//! JNI-only Android Keystore persistence adapter.
//!
//! Refresh tokens cross the Rust->Java JNI boundary only into the internal
//! SteamLiteSessionVault AES/GCM implementation. They are never returned to
//! Compose, serialized in UI snapshots, sent to logcat, or held in plaintext
//! files. Java String/JNI temporary allocations cannot be zeroized reliably.
use crate::auth::DepotCredential;
use jni::objects::{GlobalRef, JObject, JObjectArray, JString, JValue};
use jni::{JNIEnv, JavaVM};
use std::sync::{Mutex, OnceLock};

static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();
static VAULT: OnceLock<Mutex<Option<GlobalRef>>> = OnceLock::new();

fn vault_ref() -> &'static Mutex<Option<GlobalRef>> {
    VAULT.get_or_init(|| Mutex::new(None))
}

pub fn configure(env: &mut JNIEnv, vault: JObject) -> bool {
    if vault.is_null() {
        return false;
    }
    let Ok(vm) = env.get_java_vm() else {
        return false;
    };
    let _ = JAVA_VM.set(vm);
    let Ok(global) = env.new_global_ref(vault) else {
        return false;
    };
    let mut guard = vault_ref()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    *guard = Some(global);
    true
}

/// Called from the background Steam authentication worker after *successful*
/// user-approved authentication. No file I/O happens on the Android UI thread.
pub fn save(credential: &DepotCredential) -> bool {
    let Some(vm) = JAVA_VM.get() else {
        return false;
    };
    let vault = {
        let guard = vault_ref()
            .lock()
            .unwrap_or_else(|poison| poison.into_inner());
        guard.as_ref().cloned()
    };
    let Some(vault) = vault else {
        return false;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return false;
    };
    let Ok(account) = env.new_string(&credential.account_name) else {
        return false;
    };
    let Ok(token) = env.new_string(&credential.refresh_token) else {
        return false;
    };
    let account_object = JObject::from(account);
    let token_object = JObject::from(token);
    let result = env.call_method(
        vault.as_obj(),
        "save",
        "(Ljava/lang/String;Ljava/lang/String;)Z",
        &[
            JValue::Object(&account_object),
            JValue::Object(&token_object),
        ],
    );
    match result {
        Ok(value) => value.z().unwrap_or(false),
        Err(_) => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            false
        }
    }
}

/// Called on a Kotlin background thread when entering the Steam Lite screen.
/// Returns the decrypted token exclusively to the native authentication
/// worker; no UI model ever receives it.
pub fn restore(env: &mut JNIEnv, vault: JObject) -> Option<DepotCredential> {
    let response = env.call_method(&vault, "restore", "()[Ljava/lang/String;", &[]);
    let array_object = match response {
        Ok(result) => result.l().ok()?,
        Err(_) => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            return None;
        }
    };
    if array_object.is_null() {
        return None;
    }
    let array = JObjectArray::from(array_object);
    if env.get_array_length(&array).ok()? != 2 {
        return None;
    }
    let account_object = env.get_object_array_element(&array, 0).ok()?;
    let token_object = env.get_object_array_element(&array, 1).ok()?;
    let account: String = env.get_string(&JString::from(account_object)).ok()?.into();
    let refresh_token: String = env.get_string(&JString::from(token_object)).ok()?.into();
    if account.is_empty()
        || account.len() > 128
        || refresh_token.is_empty()
        || refresh_token.len() > 8192
    {
        return None;
    }
    Some(DepotCredential {
        account_name: account,
        refresh_token,
    })
}

#[cfg(test)]
mod tests {
    #[test]
    fn vault_is_not_implicitly_configured_on_host() {
        // Host Rust tests deliberately never create a JNI VM/Android store.
        assert!(super::JAVA_VM.get().is_none());
    }
}

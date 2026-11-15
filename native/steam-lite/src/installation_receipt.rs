//! Authorized depot receipt cache: *never* proof of ownership by itself.
//! Written after a fresh Steamroom manifest and all local files verified.
//! All paths and digests are validated again before composing an installation.
use crate::downloads::{self, ExistingFile};
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use std::collections::HashSet;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use steamroom::depot::manifest::DepotManifest;

const MAX_RECEIPT_SIZE: u64 = 16 * 1024 * 1024;
const MAX_RECEIPT_FILES: usize = 100_000;
const RECEIPT_SCHEMA: u32 = 1;
const DIRECTORY_FLAG: u32 = 64;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ReceiptFile {
    pub path: String,
    pub size: u64,
    pub sha1: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DepotReceipt {
    pub schema: u32,
    pub app_id: u32,
    pub depot_id: u32,
    /// u64 manifest identifiers are persisted as decimal strings, not JSON doubles.
    pub manifest_id: String,
    pub files: Vec<ReceiptFile>,
}

fn digest_hex(digest: &[u8; 20]) -> String {
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

fn decode_digest(value: &str) -> Result<[u8; 20], &'static str> {
    if value.len() != 40 || !value.is_ascii() {
        return Err("RECEIPT_HASH_INVALID");
    }
    let mut out = [0u8; 20];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot =
            u8::from_str_radix(&value[i * 2..i * 2 + 2], 16).map_err(|_| "RECEIPT_HASH_INVALID")?;
    }
    Ok(out)
}

pub fn receipt_path(root: &Path, app_id: u32, depot_id: u32, manifest_id: u64) -> PathBuf {
    root.join("steam-lite-depot-receipts")
        .join(app_id.to_string())
        .join(depot_id.to_string())
        .join(format!("{manifest_id}.json"))
}

pub fn depot_source(root: &Path, app_id: u32, depot_id: u32, manifest_id: u64) -> PathBuf {
    root.join("steam-lite-cdn-pilot")
        .join(app_id.to_string())
        .join(depot_id.to_string())
        .join(manifest_id.to_string())
}

/// Caller must have reauthenticated the depot and called depot_manager::build_plan
/// with zero pending files for the exact current Steam manifest.
pub fn save_verified(
    root: &Path,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
    manifest: &DepotManifest,
) -> Result<(), &'static str> {
    let mut files = Vec::new();
    for file in &manifest.files {
        if file.flags & DIRECTORY_FLAG != 0 {
            continue;
        }
        let path = downloads::normalized_path(&file.filename)
            .map_err(|_| "RECEIPT_PATH_INVALID")?
            .to_string_lossy()
            .replace('\\', "/");
        let sha1 = file.sha_content.ok_or("RECEIPT_HASH_MISSING")?;
        files.push(ReceiptFile {
            path,
            size: file.size,
            sha1: digest_hex(&sha1),
        });
    }
    files.sort_unstable_by(|a, b| a.path.cmp(&b.path));
    let receipt = DepotReceipt {
        schema: RECEIPT_SCHEMA,
        app_id,
        depot_id,
        manifest_id: manifest_id.to_string(),
        files,
    };
    validate_shape(&receipt, app_id, depot_id, manifest_id)?;
    let bytes = serde_json::to_vec(&receipt).map_err(|_| "RECEIPT_SERIALIZE")?;
    if bytes.len() as u64 > MAX_RECEIPT_SIZE {
        return Err("RECEIPT_TOO_LARGE");
    }
    let final_path = receipt_path(root, app_id, depot_id, manifest_id);
    let parent = final_path.parent().ok_or("RECEIPT_PATH_INVALID")?;
    fs::create_dir_all(parent).map_err(|_| "RECEIPT_CREATE_DIR")?;
    // No clobber on final receipt. A repeated verification is idempotent.
    match fs::symlink_metadata(&final_path) {
        Ok(metadata) if metadata.file_type().is_file() => {
            let old = fs::read(&final_path).map_err(|_| "RECEIPT_READ")?;
            return if old == bytes {
                Ok(())
            } else {
                Err("RECEIPT_CONFLICT")
            };
        }
        Ok(_) => return Err("RECEIPT_NOT_REGULAR"),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err("RECEIPT_READ"),
    }
    let temp = final_path.with_extension("json.part");
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)
        .map_err(|_| "RECEIPT_STAGE_EXISTS")?;
    let result = (|| {
        file.write_all(&bytes).map_err(|_| "RECEIPT_WRITE")?;
        file.sync_all().map_err(|_| "RECEIPT_SYNC")?;
        // Reuse the publisher proven by CDN files on Android: prefer
        // renameat2(RENAME_NOREPLACE), falling back to hard_link only if
        // the syscall itself is unavailable. Never use fs::rename.
        drop(file);
        downloads::publish_no_clobber(&temp, &final_path).map_err(|error| match error.kind() {
            std::io::ErrorKind::AlreadyExists => "RECEIPT_PUBLISH_EXISTS",
            std::io::ErrorKind::PermissionDenied => "RECEIPT_PUBLISH_DENIED",
            _ => "RECEIPT_PUBLISH_IO",
        })?;
        Ok(())
    })();
    // renameat2 already moved the .part; hard-link fallback leaves it here.
    // Also clean up on any write, sync or publication error.
    let _ = fs::remove_file(&temp);
    result
}

fn validate_shape(
    receipt: &DepotReceipt,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
) -> Result<(), &'static str> {
    if receipt.schema != RECEIPT_SCHEMA
        || receipt.app_id != app_id
        || receipt.depot_id != depot_id
        || receipt.manifest_id != manifest_id.to_string()
        || receipt.files.is_empty()
        || receipt.files.len() > MAX_RECEIPT_FILES
    {
        return Err("RECEIPT_IDENTITY_INVALID");
    }
    let mut seen = HashSet::new();
    let mut paths = Vec::<PathBuf>::new();
    for file in &receipt.files {
        let path = downloads::normalized_path(&file.path).map_err(|_| "RECEIPT_PATH_INVALID")?;
        if path.to_string_lossy().replace('\\', "/") != file.path {
            return Err("RECEIPT_PATH_INVALID");
        }
        if !seen.insert(file.path.to_lowercase()) {
            return Err("RECEIPT_DUPLICATE_PATH");
        }
        decode_digest(&file.sha1)?;
        paths.push(path);
    }
    for path in &paths {
        let mut parent = path.parent();
        while let Some(dir) = parent {
            if !dir.as_os_str().is_empty() && seen.contains(&dir.to_string_lossy().to_lowercase()) {
                return Err("RECEIPT_PATH_COLLISION");
            }
            parent = dir.parent();
        }
    }
    Ok(())
}

/// Receipts cannot create file trust: every file is rehashed against its
/// manifest-derived digest, with 64 KiB bounded reads in inspect_existing.
pub fn load_verified(
    root: &Path,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
) -> Result<DepotReceipt, &'static str> {
    load_verified_with_abort(root, app_id, depot_id, manifest_id, &|| false)
}

/// Abortable variant for long full-depot integrity checks. Cancellation
/// never publishes or removes depot content.
pub fn load_verified_with_abort(
    root: &Path,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
    should_abort: &dyn Fn() -> bool,
) -> Result<DepotReceipt, &'static str> {
    if should_abort() {
        return Err("RECEIPT_VERIFICATION_INTERRUPTED");
    }
    let path = receipt_path(root, app_id, depot_id, manifest_id);
    let metadata = fs::symlink_metadata(&path).map_err(|_| "RECEIPT_MISSING")?;
    if !metadata.file_type().is_file() || metadata.len() > MAX_RECEIPT_SIZE {
        return Err("RECEIPT_NOT_REGULAR");
    }
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW);
    }
    let mut file = options.open(&path).map_err(|_| "RECEIPT_READ")?;
    let mut bytes = Vec::new();
    file.take(MAX_RECEIPT_SIZE + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "RECEIPT_READ")?;
    if bytes.len() as u64 > MAX_RECEIPT_SIZE {
        return Err("RECEIPT_TOO_LARGE");
    }
    let receipt: DepotReceipt = serde_json::from_slice(&bytes).map_err(|_| "RECEIPT_PARSE")?;
    validate_shape(&receipt, app_id, depot_id, manifest_id)?;
    let depot_dir = depot_source(root, app_id, depot_id, manifest_id);
    for entry in &receipt.files {
        if should_abort() {
            return Err("RECEIPT_VERIFICATION_INTERRUPTED");
        }
        let hash = decode_digest(&entry.sha1)?;
        match downloads::inspect_existing_with_abort(
            &depot_dir,
            &entry.path,
            entry.size,
            hash,
            should_abort,
        ) {
            Ok(ExistingFile::Verified) => {}
            Err(downloads::StageError::Aborted) => {
                return Err("RECEIPT_VERIFICATION_INTERRUPTED");
            }
            _ => return Err("RECEIPT_FILE_NOT_VERIFIED"),
        }
    }
    Ok(receipt)
}

#[cfg(test)]
mod tests {
    use super::*;
    use steamroom::depot::manifest::{DepotManifest, ManifestChunk, ManifestFile};
    use steamroom::depot::ChunkId;

    #[test]
    fn verified_receipt_is_persisted_and_rechecked() {
        let dir = tempfile::tempdir().unwrap();
        let source = depot_source(dir.path(), 42, 51, 99);
        let mut data = ManifestFile::new("sub/file.bin".into(), 3);
        let sha: [u8; 20] = Sha1::digest(b"abc").into();
        data.sha_content = Some(sha);
        let mut chunk = ManifestChunk::new(ChunkId(sha), 0, 3);
        chunk.offset = Some(0);
        chunk.compressed_size = Some(3);
        data.chunks = vec![chunk];
        let manifest = DepotManifest::new(vec![data]);
        let mut stage =
            downloads::VerifiedStagedFile::new(&source, "sub/file.bin", 3, sha).unwrap();
        stage.write_chunk(b"abc").unwrap();
        stage.finish().unwrap();
        save_verified(dir.path(), 42, 51, 99, &manifest).unwrap();
        save_verified(dir.path(), 42, 51, 99, &manifest).unwrap();
        let receipt = load_verified(dir.path(), 42, 51, 99).unwrap();
        assert_eq!(receipt.files.len(), 1);
        assert_eq!(receipt.files[0].sha1, digest_hex(&sha));
        fs::write(source.join("sub/file.bin"), b"bad").unwrap();
        assert!(matches!(
            load_verified(dir.path(), 42, 51, 99),
            Err("RECEIPT_FILE_NOT_VERIFIED")
        ));
    }

    #[test]
    fn aborted_depot_verification_preserves_receipt_and_content() {
        let dir = tempfile::tempdir().unwrap();
        let source = depot_source(dir.path(), 42, 51, 99);
        let content = vec![7u8; 64 * 1024 * 3];
        let sha: [u8; 20] = Sha1::digest(&content).into();
        let mut file = ManifestFile::new("game.bin".into(), content.len() as u64);
        file.sha_content = Some(sha);
        let mut chunk = ManifestChunk::new(ChunkId(sha), 0, content.len() as u32);
        chunk.offset = Some(0);
        chunk.compressed_size = Some(content.len() as u32);
        file.chunks = vec![chunk];
        let manifest = DepotManifest::new(vec![file]);
        let mut staged =
            downloads::VerifiedStagedFile::new(&source, "game.bin", content.len() as u64, sha)
                .unwrap();
        staged.write_chunk(&content[..64 * 1024]).unwrap();
        staged.write_chunk(&content[64 * 1024..128 * 1024]).unwrap();
        staged.write_chunk(&content[128 * 1024..]).unwrap();
        staged.finish().unwrap();
        save_verified(dir.path(), 42, 51, 99, &manifest).unwrap();
        let control = std::cell::Cell::new(0usize);
        let abort = || {
            control.set(control.get() + 1);
            control.get() > 3
        };
        assert!(matches!(
            load_verified_with_abort(dir.path(), 42, 51, 99, &abort),
            Err("RECEIPT_VERIFICATION_INTERRUPTED")
        ));
        assert!(receipt_path(dir.path(), 42, 51, 99).is_file());
        assert_eq!(fs::read(source.join("game.bin")).unwrap(), content);
    }

    #[test]
    fn receipt_rejects_nonadjacent_parent_file_collision() {
        let sha = digest_hex(&Sha1::digest(b"x").into());
        let receipt = DepotReceipt {
            schema: 1,
            app_id: 3,
            depot_id: 4,
            manifest_id: "5".into(),
            files: ["a", "a!", "a/b"]
                .iter()
                .map(|path| ReceiptFile {
                    path: (*path).into(),
                    size: 1,
                    sha1: sha.clone(),
                })
                .collect(),
        };
        assert!(matches!(
            validate_shape(&receipt, 3, 4, 5),
            Err("RECEIPT_PATH_COLLISION")
        ));
    }

    #[test]
    fn receipt_publish_refuses_to_replace_changed_final_file() {
        let dir = tempfile::tempdir().unwrap();
        let source = depot_source(dir.path(), 42, 51, 99);
        let mut data = ManifestFile::new("one.bin".into(), 3);
        let sha: [u8; 20] = Sha1::digest(b"abc").into();
        data.sha_content = Some(sha);
        let mut chunk = ManifestChunk::new(ChunkId(sha), 0, 3);
        chunk.offset = Some(0);
        chunk.compressed_size = Some(3);
        data.chunks = vec![chunk];
        let manifest = DepotManifest::new(vec![data]);
        let mut stage = downloads::VerifiedStagedFile::new(&source, "one.bin", 3, sha).unwrap();
        stage.write_chunk(b"abc").unwrap();
        stage.finish().unwrap();
        save_verified(dir.path(), 42, 51, 99, &manifest).unwrap();
        let path = receipt_path(dir.path(), 42, 51, 99);
        let expected = fs::read(&path).unwrap();
        // A valid receipt is idempotent, and staging is not left behind.
        save_verified(dir.path(), 42, 51, 99, &manifest).unwrap();
        assert_eq!(fs::read(&path).unwrap(), expected);
        assert!(!path.with_extension("json.part").exists());
        // A modified receipt can never be replaced without explicit recovery.
        fs::write(&path, b"modified").unwrap();
        assert!(matches!(
            save_verified(dir.path(), 42, 51, 99, &manifest),
            Err("RECEIPT_CONFLICT")
        ));
        assert_eq!(fs::read(&path).unwrap(), b"modified");
    }

    #[test]
    fn rejects_malformed_and_unsafe_receipt() {
        let r = DepotReceipt {
            schema: 1,
            app_id: 3,
            depot_id: 4,
            manifest_id: "5".into(),
            files: vec![ReceiptFile {
                path: "../oops".into(),
                size: 1,
                sha1: digest_hex(&Sha1::digest(b"a").into()),
            }],
        };
        assert!(matches!(
            validate_shape(&r, 3, 4, 5),
            Err("RECEIPT_PATH_INVALID")
        ));
        assert!(matches!(
            validate_shape(&r, 4, 4, 5),
            Err("RECEIPT_IDENTITY_INVALID")
        ));
    }
}

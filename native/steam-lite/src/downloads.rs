//! Phase 2A: safe download preflight and bounded-memory, SHA-1-checked
//! filesystem staging. No Steam CDN or depot network requests yet.
//! All writes are intended for app-private internal storage only.

use serde::Serialize;
use sha1::{Digest, Sha1};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

const MIN_FREE_BYTES: u64 = 256 * 1024 * 1024;
const STREAM_BUFFER_BYTES: usize = 64 * 1024;
pub const MAX_WRITE_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadPlan {
    pub app_id: u32,
    pub status: &'static str,
    pub error_code: Option<&'static str>,
    pub stream_buffer_kib: u32,
    pub reserve_storage_mib: u32,
}

impl DownloadPlan {
    fn blocked(app_id: u32, error_code: &'static str) -> Self {
        Self {
            app_id,
            status: "blocked",
            error_code: Some(error_code),
            stream_buffer_kib: 64,
            reserve_storage_mib: 256,
        }
    }
}

/// App presence in the authenticated library does not prove depot entitlement.
pub fn preflight(app_id: u32, available_bytes: u64, in_library: bool) -> DownloadPlan {
    if app_id == 0 {
        return DownloadPlan::blocked(app_id, "INVALID_APP_ID");
    }
    if !in_library {
        return DownloadPlan::blocked(app_id, "NOT_IN_LOADED_LIBRARY");
    }
    if available_bytes < MIN_FREE_BYTES {
        return DownloadPlan::blocked(app_id, "LOW_STORAGE");
    }
    DownloadPlan {
        app_id,
        status: "depot_discovery_pending",
        error_code: None,
        stream_buffer_kib: 64,
        reserve_storage_mib: 256,
    }
}

#[derive(Debug)]
pub enum StageError {
    InvalidPath,
    /// A caller requested to interrupt a potentially long SHA-1 verification.
    Aborted,
    InvalidSize,
    ChunkTooLarge,
    TooManyBytes,
    Incomplete,
    DigestMismatch,
    ExistingSizeMismatch,
    ExistingDigestMismatch,
    FinalizeSync(io::Error),
    FinalizePublish(io::Error),
    Io(io::Error),
}

// Publish an already-verified temporary file with a no-overwrite guarantee.
// On Android and Linux, renameat2(RENAME_NOREPLACE) moves it atomically on
// the same filesystem. If unsupported or blocked, hard-link remains an
// atomic no-clobber fallback. Ordinary fs::rename is deliberately forbidden.
pub(crate) fn publish_no_clobber(part_path: &Path, final_path: &Path) -> io::Result<bool> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::ffi::CString;
        use std::os::unix::ffi::OsStrExt;

        let source = CString::new(part_path.as_os_str().as_bytes())
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        let dest = CString::new(final_path.as_os_str().as_bytes())
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        // A direct syscall also works with Android API levels where the
        // renameat2 C library wrapper may not be available.
        let status = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                source.as_ptr(),
                libc::AT_FDCWD,
                dest.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if status == 0 {
            return Ok(true);
        }
        let error = io::Error::last_os_error();
        // Trying hard_link is safe: it cannot overwrite an existing target.
        if matches!(
            error.raw_os_error(),
            Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP | libc::EPERM)
        ) {
            fs::hard_link(part_path, final_path)?;
            return Ok(false);
        }
        Err(error)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        fs::hard_link(part_path, final_path)?;
        Ok(false)
    }
}

impl From<io::Error> for StageError {
    fn from(value: io::Error) -> Self {
        Self::Io(value)
    }
}

/// Reject traversal, empty path segments, absolute paths and Windows drives.
pub fn normalized_path(value: &str) -> Result<PathBuf, StageError> {
    if value.is_empty() || value.len() > 512 {
        return Err(StageError::InvalidPath);
    }
    let canonical = value.replace('\\', "/");
    if canonical.starts_with('/') || canonical.ends_with('/') {
        return Err(StageError::InvalidPath);
    }
    let mut out = PathBuf::new();
    for component in canonical.split('/') {
        if component.is_empty()
            || component == "."
            || component == ".."
            || component.contains(':')
            || component.chars().any(char::is_control)
        {
            return Err(StageError::InvalidPath);
        }
        out.push(component);
    }
    Ok(out)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExistingFile {
    Missing,
    Verified,
}

/// Inspect a previously published file using 64-KiB reads. A successful
/// result must match both the manifest size and SHA-1. Never modify, delete
/// or overwrite an existing file, including one with a mismatched digest.
pub fn inspect_existing(
    private_root: &Path,
    manifest_path: &str,
    expected_len: u64,
    expected_hash: [u8; 20],
) -> Result<ExistingFile, StageError> {
    inspect_existing_with_abort(
        private_root,
        manifest_path,
        expected_len,
        expected_hash,
        &|| false,
    )
}

/// Same bounded-memory verification, but polls the caller's cancellation
/// condition before every 64-KiB read (including the very first read).
pub fn inspect_existing_with_abort(
    private_root: &Path,
    manifest_path: &str,
    expected_len: u64,
    expected_hash: [u8; 20],
    should_abort: &dyn Fn() -> bool,
) -> Result<ExistingFile, StageError> {
    if should_abort() {
        return Err(StageError::Aborted);
    }
    let relative = normalized_path(manifest_path)?;
    let final_path = private_root.join(relative);
    let meta = match fs::symlink_metadata(&final_path) {
        Ok(value) => value,
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            return Ok(ExistingFile::Missing);
        }
        Err(err) => return Err(StageError::Io(err)),
    };
    // Do not follow a symlink or accept a directory/special file as
    // previously verified game content.
    if !meta.file_type().is_file() {
        return Err(StageError::InvalidPath);
    }
    let parent = final_path.parent().ok_or(StageError::InvalidPath)?;
    let safe_root = fs::canonicalize(private_root)?;
    let safe_parent = fs::canonicalize(parent)?;
    if !safe_parent.starts_with(safe_root) {
        return Err(StageError::InvalidPath);
    }
    if meta.len() != expected_len {
        return Err(StageError::ExistingSizeMismatch);
    }

    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW);
    }
    let mut file = options.open(&final_path)?;
    let mut buf = [0u8; STREAM_BUFFER_BYTES];
    let mut hash = Sha1::new();
    let mut read_bytes = 0u64;
    loop {
        if should_abort() {
            return Err(StageError::Aborted);
        }
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        read_bytes = read_bytes
            .checked_add(n as u64)
            .ok_or(StageError::ExistingSizeMismatch)?;
        if read_bytes > expected_len {
            return Err(StageError::ExistingSizeMismatch);
        }
        hash.update(&buf[..n]);
    }
    if read_bytes != expected_len {
        return Err(StageError::ExistingSizeMismatch);
    }
    let actual: [u8; 20] = hash.finalize().into();
    if actual != expected_hash {
        return Err(StageError::ExistingDigestMismatch);
    }
    Ok(ExistingFile::Verified)
}

/// Remove an orphaned temporary file for a specific authorized manifest
/// entry before re-downloading it after process termination. Never touch
/// published targets, symlinks or unrelated files. Caller must ensure only
/// one worker exists for this app/depot/manifest generation.
pub fn discard_stale_partial(private_root: &Path, manifest_path: &str) -> Result<bool, StageError> {
    let relative = normalized_path(manifest_path)?;
    let final_path = private_root.join(relative);
    match fs::symlink_metadata(&final_path) {
        Ok(_) => {
            return Err(StageError::Io(io::Error::from(
                io::ErrorKind::AlreadyExists,
            )));
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(StageError::Io(error)),
    }
    let parent = final_path.parent().ok_or(StageError::InvalidPath)?;
    let leaf = final_path
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or(StageError::InvalidPath)?;
    let partial_path = parent.join(format!(".{leaf}.steam-lite.part"));
    let metadata = match fs::symlink_metadata(&partial_path) {
        Ok(value) => value,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(StageError::Io(error)),
    };
    if !metadata.file_type().is_file() {
        return Err(StageError::InvalidPath);
    }
    let safe_root = fs::canonicalize(private_root)?;
    let safe_parent = fs::canonicalize(parent)?;
    if !safe_parent.starts_with(&safe_root) {
        return Err(StageError::InvalidPath);
    }
    fs::remove_file(&partial_path)?;
    Ok(true)
}

/// Each future CDN file will be staged within the application's private
/// filesystem. This type does not yet resolve or fetch Steam CDN chunks.
/// It rejects existing outputs rather than overwriting game installations.
pub struct VerifiedStagedFile {
    final_path: PathBuf,
    part_path: PathBuf,
    file: Option<File>,
    expected_len: u64,
    expected_hash: [u8; 20],
    written: u64,
    hasher: Sha1,
    committed: bool,
}

impl VerifiedStagedFile {
    pub fn new(
        private_root: &Path,
        manifest_path: &str,
        expected_len: u64,
        expected_hash: [u8; 20],
    ) -> Result<Self, StageError> {
        let relative = normalized_path(manifest_path)?;
        // A zero-byte regular file is valid only if its manifest SHA-1
        // matches the SHA-1 of empty content at finish().
        fs::create_dir_all(private_root)?;
        let final_path = private_root.join(relative);
        if final_path.exists() {
            return Err(StageError::Io(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "refusing to overwrite",
            )));
        }
        let parent = final_path.parent().ok_or(StageError::InvalidPath)?;
        fs::create_dir_all(parent)?;
        let safe_root = fs::canonicalize(private_root)?;
        let safe_parent = fs::canonicalize(parent)?;
        if !safe_parent.starts_with(safe_root) {
            return Err(StageError::InvalidPath);
        }
        let leaf = final_path
            .file_name()
            .and_then(|name| name.to_str())
            .ok_or(StageError::InvalidPath)?;
        let part_path = parent.join(format!(".{leaf}.steam-lite.part"));
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&part_path)?;
        Ok(Self {
            final_path,
            part_path,
            file: Some(file),
            expected_len,
            expected_hash,
            written: 0,
            hasher: Sha1::new(),
            committed: false,
        })
    }

    pub fn write_chunk(&mut self, bytes: &[u8]) -> Result<(), StageError> {
        if bytes.len() > MAX_WRITE_BYTES {
            return Err(StageError::ChunkTooLarge);
        }
        let next = self
            .written
            .checked_add(bytes.len() as u64)
            .ok_or(StageError::TooManyBytes)?;
        if next > self.expected_len {
            return Err(StageError::TooManyBytes);
        }
        self.file
            .as_mut()
            .ok_or(StageError::Incomplete)?
            .write_all(bytes)?;
        self.hasher.update(bytes);
        self.written = next;
        Ok(())
    }

    pub fn copy_from<R: Read>(&mut self, reader: &mut R) -> Result<(), StageError> {
        let mut buffer = [0u8; STREAM_BUFFER_BYTES];
        loop {
            let n = reader.read(&mut buffer)?;
            if n == 0 {
                return Ok(());
            }
            self.write_chunk(&buffer[..n])?;
        }
    }

    pub fn finish(mut self) -> Result<PathBuf, StageError> {
        if self.written != self.expected_len {
            return Err(StageError::Incomplete);
        }
        let digest: [u8; 20] = self.hasher.clone().finalize().into();
        if digest != self.expected_hash {
            return Err(StageError::DigestMismatch);
        }
        if let Some(mut file) = self.file.take() {
            file.flush().map_err(StageError::FinalizeSync)?;
            file.sync_all().map_err(StageError::FinalizeSync)?;
        }
        // Both mechanisms are atomic and never replace an existing file.
        let moved = publish_no_clobber(&self.part_path, &self.final_path)
            .map_err(StageError::FinalizePublish)?;
        self.committed = true;
        if !moved {
            // hard_link keeps the original path; renameat2 has moved it.
            let _ = fs::remove_file(&self.part_path);
        }
        Ok(self.final_path.clone())
    }
}

impl Drop for VerifiedStagedFile {
    fn drop(&mut self) {
        if !self.committed {
            self.file.take();
            let _ = fs::remove_file(&self.part_path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn digest(bytes: &[u8]) -> [u8; 20] {
        Sha1::digest(bytes).into()
    }

    #[test]
    fn plan_requires_library_entry_and_space() {
        assert_eq!(
            preflight(0, MIN_FREE_BYTES, true).error_code,
            Some("INVALID_APP_ID")
        );
        assert_eq!(
            preflight(5, MIN_FREE_BYTES, false).error_code,
            Some("NOT_IN_LOADED_LIBRARY")
        );
        assert_eq!(
            preflight(5, MIN_FREE_BYTES - 1, true).error_code,
            Some("LOW_STORAGE")
        );
        assert_eq!(
            preflight(5, MIN_FREE_BYTES, true).status,
            "depot_discovery_pending"
        );
    }

    #[test]
    fn manifest_paths_are_sanitized() {
        for bad in [
            "", "../a", "a/../b", "C:\\a", "/root", "a//b", "a/", "a/./b", "x\nx",
        ] {
            assert!(normalized_path(bad).is_err(), "{bad:?}");
        }
        assert_eq!(
            normalized_path("data\\bin\\file").unwrap(),
            PathBuf::from("data/bin/file")
        );
    }

    #[test]
    fn verified_stream_creates_file_and_rejects_bad_hash() {
        let dir = tempfile::tempdir().unwrap();
        let input = vec![42; 700_000];
        let mut ok = VerifiedStagedFile::new(
            dir.path(),
            "game/file.bin",
            input.len() as u64,
            digest(&input),
        )
        .unwrap();
        ok.copy_from(&mut Cursor::new(&input)).unwrap();
        assert_eq!(fs::read(ok.finish().unwrap()).unwrap(), input);
        assert!(VerifiedStagedFile::new(dir.path(), "game/file.bin", 1, digest(b"a")).is_err());
        let mut bad =
            VerifiedStagedFile::new(dir.path(), "bad/file.bin", 3, digest(b"xyz")).unwrap();
        bad.write_chunk(b"abc").unwrap();
        assert!(matches!(bad.finish(), Err(StageError::DigestMismatch)));
        assert!(!dir.path().join("bad/file.bin").exists());
        assert!(!dir.path().join("bad/.file.bin.steam-lite.part").exists());
    }

    #[test]
    fn publish_failure_does_not_overwrite_existing_file() {
        let dir = tempfile::tempdir().unwrap();
        let mut file =
            VerifiedStagedFile::new(dir.path(), "game/guard.bin", 3, digest(b"abc")).unwrap();
        file.write_chunk(b"abc").unwrap();
        let final_path = dir.path().join("game/guard.bin");
        fs::write(&final_path, b"do not replace").unwrap();
        assert!(matches!(file.finish(), Err(StageError::FinalizePublish(_))));
        assert_eq!(fs::read(&final_path).unwrap(), b"do not replace");
        assert!(!dir.path().join("game/.guard.bin.steam-lite.part").exists());
    }

    #[test]
    fn published_file_has_no_leftover_staging_path() {
        let dir = tempfile::tempdir().unwrap();
        let data = b"verified content";
        let mut file =
            VerifiedStagedFile::new(dir.path(), "done.bin", data.len() as u64, digest(data))
                .unwrap();
        file.write_chunk(data).unwrap();
        let published = file.finish().unwrap();
        assert_eq!(fs::read(published).unwrap(), data);
        assert!(!dir.path().join(".done.bin.steam-lite.part").exists());
    }

    #[test]
    fn inspected_existing_file_requires_size_and_sha1() {
        let dir = tempfile::tempdir().unwrap();
        let path = "game/file.bin";
        let expected = digest(b"abc");
        assert_eq!(
            inspect_existing(dir.path(), path, 3, expected).unwrap(),
            ExistingFile::Missing
        );
        fs::create_dir_all(dir.path().join("game")).unwrap();
        fs::write(dir.path().join(path), b"abc").unwrap();
        assert_eq!(
            inspect_existing(dir.path(), path, 3, expected).unwrap(),
            ExistingFile::Verified
        );
        assert!(matches!(
            inspect_existing(dir.path(), path, 4, expected),
            Err(StageError::ExistingSizeMismatch)
        ));
        fs::write(dir.path().join(path), b"xyz").unwrap();
        assert!(matches!(
            inspect_existing(dir.path(), path, 3, expected),
            Err(StageError::ExistingDigestMismatch)
        ));
        assert_eq!(fs::read(dir.path().join(path)).unwrap(), b"xyz");
    }

    #[test]
    fn large_existing_file_hash_can_be_cancelled_between_blocks() {
        let dir = tempfile::tempdir().unwrap();
        let data = vec![0x5a; STREAM_BUFFER_BYTES * 4];
        fs::write(dir.path().join("large.bin"), &data).unwrap();
        let checks = std::cell::Cell::new(0u32);
        let should_abort = || {
            checks.set(checks.get() + 1);
            checks.get() > 2
        };
        assert!(matches!(
            inspect_existing_with_abort(
                dir.path(),
                "large.bin",
                data.len() as u64,
                digest(&data),
                &should_abort,
            ),
            Err(StageError::Aborted)
        ));
        assert!(checks.get() >= 3);
        assert_eq!(fs::read(dir.path().join("large.bin")).unwrap(), data);
    }

    #[cfg(unix)]
    #[test]
    fn existing_symlink_is_not_treated_as_verified() {
        use std::os::unix::fs::symlink;
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("data.bin"), b"abc").unwrap();
        symlink(dir.path().join("data.bin"), dir.path().join("link.bin")).unwrap();
        assert!(matches!(
            inspect_existing(dir.path(), "link.bin", 3, digest(b"abc")),
            Err(StageError::InvalidPath)
        ));
    }

    #[test]
    fn empty_files_are_published_only_with_correct_sha1() {
        let dir = tempfile::tempdir().unwrap();
        let good = Sha1::digest(b"").into();
        let staged = VerifiedStagedFile::new(dir.path(), "empty.txt", 0, good).unwrap();
        assert_eq!(fs::read(staged.finish().unwrap()).unwrap(), b"");
        let bad = VerifiedStagedFile::new(dir.path(), "bad.txt", 0, digest(b"wrong")).unwrap();
        assert!(matches!(bad.finish(), Err(StageError::DigestMismatch)));
        assert!(!dir.path().join("bad.txt").exists());
    }

    #[test]
    fn orphaned_partial_is_removed_without_touching_published_content() {
        let dir = tempfile::tempdir().unwrap();
        let tmp = dir.path().join(".f.bin.steam-lite.part");
        fs::write(&tmp, b"incomplete").unwrap();
        assert_eq!(discard_stale_partial(dir.path(), "f.bin").unwrap(), true);
        assert!(!tmp.exists());
        assert_eq!(discard_stale_partial(dir.path(), "f.bin").unwrap(), false);
        let staged = VerifiedStagedFile::new(dir.path(), "f.bin", 3, digest(b"abc")).unwrap();
        let mut staged = staged;
        staged.write_chunk(b"abc").unwrap();
        staged.finish().unwrap();
        fs::write(&tmp, b"do not copy").unwrap();
        assert!(discard_stale_partial(dir.path(), "f.bin").is_err());
        assert_eq!(fs::read(dir.path().join("f.bin")).unwrap(), b"abc");
        assert_eq!(fs::read(&tmp).unwrap(), b"do not copy");
    }

    #[test]
    fn rejects_oversized_data_and_incomplete_files() {
        let dir = tempfile::tempdir().unwrap();
        let mut file = VerifiedStagedFile::new(dir.path(), "test", 4, digest(b"abcd")).unwrap();
        assert!(matches!(
            file.write_chunk(&vec![0; MAX_WRITE_BYTES + 1]),
            Err(StageError::ChunkTooLarge)
        ));
        file.write_chunk(b"ab").unwrap();
        assert!(matches!(file.finish(), Err(StageError::Incomplete)));
        assert!(!dir.path().join("test").exists());
    }
}

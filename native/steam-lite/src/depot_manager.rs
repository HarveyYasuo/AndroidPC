//! 0.6.8 full-manifest planner: no network calls, no destructive edits.
//! A verified published file is the durable checkpoint. On restart the
//! current *authorized* manifest is fetched again and SHA-1/length are checked.
//! This module does not claim chunk-level persistence or game installation.

use crate::downloads::{self, ExistingFile, StageError, MAX_WRITE_BYTES};
use sha1::{Digest, Sha1};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use steamroom::depot::manifest::{DepotManifest, ManifestFile};
use steamroom::depot::ChunkId;

pub const MIN_RESERVE_BYTES: u64 = 256 * 1024 * 1024;
pub const MAX_DEPOT_BYTES: u64 = 8 * 1024 * 1024 * 1024;
pub const MAX_FILE_BYTES: u64 = 4 * 1024 * 1024 * 1024;
pub const MAX_CHUNKS_PER_FILE: usize = 8192;
const FLAG_DIRECTORY: u32 = 64;
const FLAG_SYMLINK: u32 = 512;

pub struct DepotPlan<'a> {
    pub pending: Vec<&'a ManifestFile>,
    pub total_files: u32,
    pub existing_files: u32,
    pub total_bytes: u64,
    pub existing_bytes: u64,
    pub pending_bytes: u64,
}

fn valid_file_chunks(file: &ManifestFile) -> bool {
    if file.size == 0 {
        // The empty SHA-1 also needs to match before publication.
        return file.chunks.is_empty() && file.sha_content == Some(Sha1::digest(b"").into());
    }
    if file.size > MAX_FILE_BYTES
        || file.chunks.is_empty()
        || file.chunks.len() > MAX_CHUNKS_PER_FILE
    {
        return false;
    }
    let mut offset = 0u64;
    for chunk in &file.chunks {
        if chunk.id == ChunkId([0; 20])
            || chunk.offset != Some(offset)
            || chunk.uncompressed_size == 0
            || chunk.uncompressed_size as usize > MAX_WRITE_BYTES
            || chunk
                .compressed_size
                .is_none_or(|n| n as usize > MAX_WRITE_BYTES)
        {
            return false;
        }
        let Some(next) = offset.checked_add(u64::from(chunk.uncompressed_size)) else {
            return false;
        };
        offset = next;
    }
    offset == file.size
}

/// Fail closed on any unsupported entry: a partial listing must never
/// present a successful 'complete depot'. Directory markers are skipped
/// only with the documented Steam depot directory flag (64).
pub fn build_plan<'a>(
    manifest: &'a DepotManifest,
    root: &Path,
) -> Result<DepotPlan<'a>, &'static str> {
    if manifest.files.is_empty() {
        return Err("DEPOT_MANIFEST_EMPTY");
    }
    let mut seen = HashSet::<String>::new();
    let mut file_paths = Vec::<PathBuf>::new();
    let mut pending = Vec::new();
    let mut total_files = 0u32;
    let mut existing_files = 0u32;
    let mut total_bytes = 0u64;
    let mut existing_bytes = 0u64;
    let mut pending_bytes = 0u64;
    for file in &manifest.files {
        let relative =
            downloads::normalized_path(&file.filename).map_err(|_| "DEPOT_UNSAFE_PATH")?;
        if file.flags & FLAG_DIRECTORY != 0 {
            if file.size != 0 || !file.chunks.is_empty() || file.link_target.is_some() {
                return Err("DEPOT_UNSUPPORTED_ENTRY");
            }
            continue;
        }
        if file.link_target.is_some() || file.flags & FLAG_SYMLINK != 0 {
            return Err("DEPOT_SYMLINK_UNSUPPORTED");
        }
        let canonical_name = relative.to_string_lossy().to_lowercase();
        if !seen.insert(canonical_name) {
            return Err("DEPOT_DUPLICATE_PATH");
        }
        if file.sha_content.is_none() || !valid_file_chunks(file) {
            return Err("DEPOT_UNSUPPORTED_FILE");
        }
        file_paths.push(relative);
        total_files = total_files
            .checked_add(1)
            .ok_or("DEPOT_FILE_COUNT_OVERFLOW")?;
        total_bytes = total_bytes
            .checked_add(file.size)
            .ok_or("DEPOT_SIZE_OVERFLOW")?;
        if total_bytes > MAX_DEPOT_BYTES {
            return Err("DEPOT_EXCEEDS_LIMIT");
        }
        let expected_hash = file.sha_content.ok_or("DEPOT_HASH_MISSING")?;
        match downloads::inspect_existing(root, &file.filename, file.size, expected_hash) {
            Ok(ExistingFile::Verified) => {
                existing_files += 1;
                existing_bytes += file.size;
            }
            Ok(ExistingFile::Missing) => {
                pending.push(file);
                pending_bytes += file.size;
            }
            Err(StageError::ExistingSizeMismatch) => return Err("DEPOT_EXISTING_SIZE_MISMATCH"),
            Err(StageError::ExistingDigestMismatch) => return Err("DEPOT_EXISTING_SHA1_MISMATCH"),
            Err(_) => return Err("DEPOT_EXISTING_INSPECT_FAILED"),
        }
    }
    // Reject any regular file that is also an ancestor directory of
    // another regular file. Adjacent sorted entries alone are insufficient.
    for path in &file_paths {
        let mut parent = path.parent();
        while let Some(dir) = parent {
            if !dir.as_os_str().is_empty()
                && seen.contains(&dir.to_string_lossy().to_lowercase())
            {
                return Err("DEPOT_PATH_COLLISION");
            }
            parent = dir.parent();
        }
    }
    if total_files == 0 {
        return Err("DEPOT_NO_REGULAR_FILES");
    }
    pending.sort_unstable_by(|a, b| a.filename.cmp(&b.filename));
    Ok(DepotPlan {
        pending,
        total_files,
        existing_files,
        total_bytes,
        existing_bytes,
        pending_bytes,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use steamroom::depot::manifest::ManifestChunk;

    fn regular(name: &str, content: &[u8]) -> ManifestFile {
        let mut file = ManifestFile::new(name.into(), content.len() as u64);
        let hash: [u8; 20] = Sha1::digest(content).into();
        file.sha_content = Some(hash);
        if !content.is_empty() {
            let mut chunk = ManifestChunk::new(ChunkId(hash), 0, content.len() as u32);
            chunk.offset = Some(0);
            chunk.compressed_size = Some(content.len() as u32);
            file.chunks = vec![chunk];
        }
        file
    }

    #[test]
    fn plan_rechecks_published_files_across_new_scans() {
        let dir = tempfile::tempdir().unwrap();
        let mut directory = ManifestFile::new("data".into(), 0);
        directory.flags = FLAG_DIRECTORY;
        let manifest = DepotManifest::new(vec![
            directory,
            regular("data/b.txt", b"abc"),
            regular("data/a.txt", b"abcdef"),
        ]);
        let first = build_plan(&manifest, dir.path()).unwrap();
        assert_eq!(first.total_files, 2);
        assert_eq!(first.pending.len(), 2);
        assert_eq!(first.pending_bytes, 9);
        assert_eq!(first.total_bytes, 9);
        assert_eq!(first.pending[0].filename, "data/a.txt");
        std::fs::create_dir_all(dir.path().join("data")).unwrap();
        let mut file = downloads::VerifiedStagedFile::new(
            dir.path(),
            "data/b.txt",
            3,
            Sha1::digest(b"abc").into(),
        )
        .unwrap();
        file.write_chunk(b"abc").unwrap();
        file.finish().unwrap();
        let second = build_plan(&manifest, dir.path()).unwrap();
        assert_eq!(second.existing_files, 1);
        assert_eq!(second.existing_bytes, 3);
        assert_eq!(second.pending_bytes, 6);
        assert_eq!(second.pending.len(), 1);
        std::fs::write(dir.path().join("data/b.txt"), b"bad").unwrap();
        assert!(matches!(
            build_plan(&manifest, dir.path()),
            Err("DEPOT_EXISTING_SHA1_MISMATCH")
        ));
    }

    #[test]
    fn empty_file_can_be_planned_and_verified() {
        let dir = tempfile::tempdir().unwrap();
        let manifest = DepotManifest::new(vec![regular("empty.txt", b"")]);
        let plan = build_plan(&manifest, dir.path()).unwrap();
        assert_eq!(plan.pending.len(), 1);
        assert_eq!(plan.pending_bytes, 0);
        let file = downloads::VerifiedStagedFile::new(
            dir.path(),
            "empty.txt",
            0,
            Sha1::digest(b"").into(),
        )
        .unwrap();
        file.finish().unwrap();
        let after = build_plan(&manifest, dir.path()).unwrap();
        assert_eq!(after.existing_files, 1);
        assert_eq!(after.pending.len(), 0);
    }

    #[test]
    fn unsafe_paths_symlinks_and_overlaps_fail_closed() {
        let dir = tempfile::tempdir().unwrap();
        assert!(matches!(
            build_plan(
                &DepotManifest::new(vec![regular("../escape", b"x")]),
                dir.path()
            ),
            Err("DEPOT_UNSAFE_PATH")
        ));
        let mut link = regular("link", b"a");
        link.link_target = Some("target".into());
        assert!(matches!(
            build_plan(&DepotManifest::new(vec![link]), dir.path()),
            Err("DEPOT_SYMLINK_UNSUPPORTED")
        ));
        assert!(matches!(
            build_plan(
                &DepotManifest::new(vec![regular("same", b"x"), regular("SAME", b"x")]),
                dir.path()
            ),
            Err("DEPOT_DUPLICATE_PATH")
        ));
        assert!(matches!(
            build_plan(
                &DepotManifest::new(vec![regular("a", b"x"), regular("a/b", b"x")]),
                dir.path()
            ),
            Err("DEPOT_PATH_COLLISION")
        ));
    }

    #[test]
    fn nonadjacent_manifest_path_collision_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let manifest = DepotManifest::new(vec![
            regular("a", b"x"),
            regular("a!", b"y"),
            regular("a/b", b"z"),
        ]);
        assert!(matches!(
            build_plan(&manifest, dir.path()),
            Err("DEPOT_PATH_COLLISION")
        ));
    }

    #[test]
    fn multi_chunk_large_file_is_supported_without_allocating_it() {
        let dir = tempfile::tempdir().unwrap();
        let mut file = ManifestFile::new("large.bin".into(), 32 * 1024 * 1024);
        file.sha_content = Some([1; 20]);
        for i in 0..32u64 {
            let mut chunk = ManifestChunk::new(ChunkId([9; 20]), 0, 1024 * 1024);
            chunk.offset = Some(i * 1024 * 1024);
            chunk.compressed_size = Some(1024 * 1024);
            file.chunks.push(chunk);
        }
        let manifest = DepotManifest::new(vec![file]);
        let plan = build_plan(&manifest, dir.path()).unwrap();
        assert_eq!(plan.total_bytes, 32 * 1024 * 1024);
        assert_eq!(plan.pending.len(), 1);
    }
}

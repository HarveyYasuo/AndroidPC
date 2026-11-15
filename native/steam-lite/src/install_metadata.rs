//! 0.7.0 non-executing PE inspection and immutable installation metadata.
//! A registry entry is a historical local index, NOT live proof of integrity.
use crate::downloads;
use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

const SCHEMA: u32 = 1;
const MAX_RECORD: u64 = 128 * 1024;
const MAX_EXECUTABLES: usize = 16;
const MAX_CATALOG: usize = 100;
pub const RECORD_NAME: &str = ".steam-lite-install-record.json";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DepotVersion {
    pub depot_id: u32,
    pub manifest_id: String,
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PeReport {
    pub path: String,
    pub machine: String,
    pub format: String,
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct InstallRecord {
    pub schema: u32,
    pub app_id: u32,
    pub depots: Vec<DepotVersion>,
    pub files: u32,
    pub bytes: u64,
    pub executable_count: u32,
    pub executables_truncated: bool,
    pub executables: Vec<PeReport>,
}

pub fn installation_dir(root: &Path, app_id: u32) -> PathBuf {
    root.join("steam-lite-installations")
        .join(app_id.to_string())
        .join("public-windows")
}
fn open_regular(path: &Path) -> Result<std::fs::File, &'static str> {
    if !fs::symlink_metadata(path)
        .map_err(|_| "INSTALL_METADATA_MISSING")?
        .file_type()
        .is_file()
    {
        return Err("INSTALL_METADATA_NOT_REGULAR");
    }
    let mut opt = OpenOptions::new();
    opt.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opt.custom_flags(libc::O_NOFOLLOW);
    }
    opt.open(path).map_err(|_| "INSTALL_METADATA_READ")
}

fn inspect_pe(path: &Path, display: &str) -> PeReport {
    let mut report = PeReport {
        path: display.chars().take(160).collect(),
        machine: "unknown".into(),
        format: "not_pe".into(),
    };
    let Ok(mut file) = open_regular(path) else {
        return report;
    };
    let mut dos = [0u8; 64];
    if file.read_exact(&mut dos).is_err() || &dos[0..2] != b"MZ" {
        return report;
    }
    let offset = u32::from_le_bytes(dos[0x3c..0x40].try_into().unwrap()) as u64;
    if !(64..=4096).contains(&offset) || file.seek(SeekFrom::Start(offset)).is_err() {
        report.format = "malformed_mz".into();
        return report;
    }
    let mut pe = [0u8; 26];
    if file.read_exact(&mut pe).is_err() || &pe[0..4] != b"PE\0\0" {
        report.format = "malformed_pe".into();
        return report;
    }
    let machine = u16::from_le_bytes([pe[4], pe[5]]);
    let magic = u16::from_le_bytes([pe[24], pe[25]]);
    report.machine = match machine {
        0x8664 => "x86_64",
        0x014c => "x86",
        0xaa64 => "arm64",
        _ => "unsupported_machine",
    }
    .into();
    report.format = match magic {
        0x010b => "pe32",
        0x020b => "pe32_plus",
        _ => "unknown_optional_header",
    }
    .into();
    report
}

pub fn create_record(
    app_id: u32,
    depots: &[(u32, u64)],
    dir: &Path,
    entries: &[(String, u64)],
) -> Result<InstallRecord, &'static str> {
    if app_id == 0 || depots.is_empty() || entries.is_empty() {
        return Err("INSTALL_RECORD_EMPTY");
    }
    let mut count = 0u32;
    let mut reports = Vec::new();
    let mut bytes = 0u64;
    for (relative, len) in entries {
        downloads::normalized_path(relative).map_err(|_| "INSTALL_RECORD_PATH")?;
        bytes = bytes.checked_add(*len).ok_or("INSTALL_RECORD_OVERFLOW")?;
        if relative.to_ascii_lowercase().ends_with(".exe") {
            count = count.checked_add(1).ok_or("INSTALL_RECORD_OVERFLOW")?;
            if reports.len() < MAX_EXECUTABLES {
                reports.push(inspect_pe(&dir.join(relative), relative));
            }
        }
    }
    Ok(InstallRecord {
        schema: SCHEMA,
        app_id,
        depots: depots
            .iter()
            .map(|(id, manifest)| DepotVersion {
                depot_id: *id,
                manifest_id: manifest.to_string(),
            })
            .collect(),
        files: u32::try_from(entries.len()).map_err(|_| "INSTALL_RECORD_OVERFLOW")?,
        bytes,
        executable_count: count,
        executables_truncated: count as usize > MAX_EXECUTABLES,
        executables: reports,
    })
}

pub fn write_record(dir: &Path, record: &InstallRecord) -> Result<(), &'static str> {
    if record.schema != SCHEMA || record.app_id == 0 {
        return Err("INSTALL_RECORD_SCHEMA");
    }
    let bytes = serde_json::to_vec(record).map_err(|_| "INSTALL_RECORD_SERIALIZE")?;
    if bytes.len() as u64 > MAX_RECORD {
        return Err("INSTALL_RECORD_TOO_LARGE");
    }
    let path = dir.join(RECORD_NAME);
    match fs::symlink_metadata(&path) {
        Ok(meta) if meta.file_type().is_file() => {
            return if fs::read(&path).map_err(|_| "INSTALL_RECORD_READ")? == bytes {
                Ok(())
            } else {
                Err("INSTALL_RECORD_CONFLICT")
            };
        }
        Ok(_) => return Err("INSTALL_RECORD_NONREGULAR"),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err("INSTALL_RECORD_READ"),
    }
    let part = dir.join(".steam-lite-install-record.json.part");
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&part)
        .map_err(|_| "INSTALL_RECORD_STAGE")?;
    let output = (|| {
        file.write_all(&bytes).map_err(|_| "INSTALL_RECORD_WRITE")?;
        file.sync_all().map_err(|_| "INSTALL_RECORD_SYNC")?;
        drop(file);
        downloads::publish_no_clobber(&part, &path).map_err(|_| "INSTALL_RECORD_PUBLISH")?;
        Ok(())
    })();
    let _ = fs::remove_file(&part);
    output
}

/// An offline index only. Call authenticated installation revalidation before
/// treating any listed path as safe/complete or allowing execution.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Catalog {
    status: &'static str,
    records: Vec<InstallRecord>,
}
pub fn catalog_json(root: &Path) -> String {
    let mut records = Vec::new();
    let parent = root.join("steam-lite-installations");
    if let Ok(scan) = fs::read_dir(parent) {
        for entry in scan.flatten().take(MAX_CATALOG) {
            let Ok(name) = entry.file_name().into_string() else {
                continue;
            };
            let Ok(id) = name.parse::<u32>() else {
                continue;
            };
            if id == 0 || !entry.file_type().is_ok_and(|kind| kind.is_dir()) {
                continue;
            }
            let dir = installation_dir(root, id);
            if !fs::symlink_metadata(&dir)
                .is_ok_and(|meta| meta.file_type().is_dir())
            {
                continue;
            }
            let path = dir.join(RECORD_NAME);
            let Ok(meta) = fs::symlink_metadata(&path) else {
                continue;
            };
            if !meta.file_type().is_file() || meta.len() > MAX_RECORD {
                continue;
            }
            let Ok(mut input) = open_regular(&path) else {
                continue;
            };
            let mut bytes = Vec::new();
            if input.take(MAX_RECORD + 1).read_to_end(&mut bytes).is_err()
                || bytes.len() as u64 > MAX_RECORD
            {
                continue;
            }
            let Ok(record) = serde_json::from_slice::<InstallRecord>(&bytes) else {
                continue;
            };
            if record.schema != SCHEMA
                || record.app_id != id
                || record.depots.is_empty()
                || record.depots.len() > 12
                || record.executables.len() > MAX_EXECUTABLES
                || record.files == 0
            {
                continue;
            }
            records.push(record);
        }
    }
    records.sort_unstable_by_key(|r| r.app_id);
    serde_json::to_string(&Catalog {
        status: "recorded_unverified",
        records,
    })
    .unwrap_or_else(|_| "{\"status\":\"error\",\"records\":[]}".to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn pe_parser_identifies_x64_without_execution() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join("game.exe");
        let mut data = vec![0u8; 160];
        data[0..2].copy_from_slice(b"MZ");
        data[0x3c..0x40].copy_from_slice(&64u32.to_le_bytes());
        data[64..68].copy_from_slice(b"PE\0\0");
        data[68..70].copy_from_slice(&0x8664u16.to_le_bytes());
        data[88..90].copy_from_slice(&0x020bu16.to_le_bytes());
        fs::write(&path, data).unwrap();
        let report = inspect_pe(&path, "game.exe");
        assert_eq!(report.machine, "x86_64");
        assert_eq!(report.format, "pe32_plus");
        let record =
            create_record(42, &[(5, 600)], root.path(), &[("game.exe".into(), 160)]).unwrap();
        assert_eq!(record.executables.len(), 1);
        assert_eq!(record.executables[0].machine, "x86_64");
    }

    #[test]
    fn existing_record_is_not_overwritten_and_catalog_is_unverified() {
        let root = tempfile::tempdir().unwrap();
        let dir = installation_dir(root.path(), 42);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("sample.bin"), b"abc").unwrap();
        let record = create_record(42, &[(5, 600)], &dir, &[("sample.bin".into(), 3)]).unwrap();
        write_record(&dir, &record).unwrap();
        write_record(&dir, &record).unwrap();
        assert!(!dir.join(".steam-lite-install-record.json.part").exists());
        let result = catalog_json(root.path());
        assert!(result.contains("recorded_unverified"));
        assert!(result.contains("\"appId\":42"));
        let mut bad = record;
        bad.bytes += 1;
        assert!(matches!(
            write_record(&dir, &bad),
            Err("INSTALL_RECORD_CONFLICT")
        ));
    }
}

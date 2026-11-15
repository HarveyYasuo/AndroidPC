//! Steam Lite 0.7.1: bounded, read-only PE import/subsystem inspection.
//! Never calls a Windows loader and never infers Wine/Box64 compatibility.
use crate::downloads;
use serde::Serialize;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

const MAX_PE_OFFSET: u64 = 4096;
const MAX_SECTIONS: usize = 96;
const MAX_DLL_DESCRIPTORS: usize = 128;
const MAX_RETURNED_IMPORTS: usize = 48;
const MAX_DLL_NAME_BYTES: usize = 128;
const MAX_OPTIONAL_HEADER: usize = 4096;

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PePreflight {
    pub status: &'static str,
    pub path: String,
    pub machine: &'static str,
    pub format: &'static str,
    pub subsystem: &'static str,
    pub imports_status: &'static str,
    pub imported_dlls: Vec<String>,
    pub imports_truncated: bool,
    pub observation_only: bool,
}

impl PePreflight {
    fn fresh(path: &str) -> Self {
        Self {
            status: "unreadable",
            path: path.chars().take(160).collect(),
            machine: "unknown",
            format: "unknown",
            subsystem: "unknown",
            imports_status: "not_checked",
            imported_dlls: Vec::new(),
            imports_truncated: false,
            observation_only: true,
        }
    }
}

struct Section {
    virtual_address: u32,
    raw_size: u32,
    raw_offset: u32,
}

fn little_u16(data: &[u8], offset: usize) -> Option<u16> {
    Some(u16::from_le_bytes(
        data.get(offset..offset + 2)?.try_into().ok()?,
    ))
}
fn little_u32(data: &[u8], offset: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        data.get(offset..offset + 4)?.try_into().ok()?,
    ))
}
fn read_at(file: &mut File, len: u64, offset: u64, into: &mut [u8]) -> bool {
    offset
        .checked_add(into.len() as u64)
        .is_some_and(|end| end <= len)
        && file.seek(SeekFrom::Start(offset)).is_ok()
        && file.read_exact(into).is_ok()
}
fn rva_to_offset(rva: u32, headers_size: u32, sections: &[Section], len: u64) -> Option<u64> {
    if rva < headers_size && (rva as u64) < len {
        return Some(u64::from(rva));
    }
    for section in sections {
        let Some(within) = rva.checked_sub(section.virtual_address) else {
            continue;
        };
        if within < section.raw_size {
            let offset = u64::from(section.raw_offset).checked_add(u64::from(within))?;
            if offset < len {
                return Some(offset);
            }
        }
    }
    None
}
fn dll_name(file: &mut File, len: u64, offset: u64) -> Option<String> {
    let mut name = Vec::new();
    for position in 0..MAX_DLL_NAME_BYTES {
        let mut next = [0u8; 1];
        if !read_at(file, len, offset.checked_add(position as u64)?, &mut next) {
            return None;
        }
        if next[0] == 0 {
            if name.is_empty() {
                return None;
            }
            return String::from_utf8(name).ok();
        }
        if !next[0].is_ascii_graphic() {
            return None;
        }
        name.push(next[0]);
    }
    None
}

pub fn analyze_file(path: &Path, display: &str) -> PePreflight {
    let mut report = PePreflight::fresh(display);
    let Ok(meta) = fs::symlink_metadata(path) else {
        return report;
    };
    if !meta.file_type().is_file() {
        report.status = "unsafe_file";
        return report;
    }
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW);
    }
    let Ok(mut file) = options.open(path) else {
        return report;
    };
    let len = meta.len();
    let mut dos = [0u8; 64];
    if !read_at(&mut file, len, 0, &mut dos) || &dos[0..2] != b"MZ" {
        report.status = "not_pe";
        return report;
    }
    let Some(pe_offset) = little_u32(&dos, 60).map(u64::from) else {
        return report;
    };
    if !(64..=MAX_PE_OFFSET).contains(&pe_offset) {
        report.status = "malformed_pe";
        return report;
    }
    let mut coff = [0u8; 24];
    if !read_at(&mut file, len, pe_offset, &mut coff) || &coff[0..4] != b"PE\0\0" {
        report.status = "malformed_pe";
        return report;
    }
    report.machine = match little_u16(&coff, 4) {
        Some(0x8664) => "x86_64",
        Some(0x014c) => "x86",
        Some(0xaa64) => "arm64",
        Some(_) => "other",
        None => "unknown",
    };
    let count_sections = little_u16(&coff, 6).unwrap_or(0) as usize;
    let optional_size = little_u16(&coff, 20).unwrap_or(0) as usize;
    if count_sections == 0
        || count_sections > MAX_SECTIONS
        || optional_size > MAX_OPTIONAL_HEADER
        || optional_size < 96
    {
        report.status = "malformed_pe";
        return report;
    }
    let optional_offset = pe_offset + 24;
    let mut optional = vec![0u8; optional_size];
    if !read_at(&mut file, len, optional_offset, &mut optional) {
        report.status = "malformed_pe";
        return report;
    }
    let (dir_count_at, dir_start) = match little_u16(&optional, 0) {
        Some(0x10b) => {
            report.format = "pe32";
            (92usize, 96usize)
        }
        Some(0x20b) => {
            report.format = "pe32_plus";
            (108usize, 112usize)
        }
        _ => {
            report.status = "malformed_pe";
            return report;
        }
    };
    report.subsystem = match little_u16(&optional, 68) {
        Some(1) => "native",
        Some(2) => "windows_gui",
        Some(3) => "windows_console",
        Some(9) => "windows_ce",
        Some(10) => "efi_application",
        Some(11) => "efi_boot_service",
        Some(12) => "efi_runtime",
        Some(14) => "xbox",
        Some(_) => "other",
        None => "unknown",
    };
    let size_of_headers = little_u32(&optional, 60).unwrap_or(0);
    let section_offset = optional_offset + optional_size as u64;
    let mut sections = Vec::new();
    for index in 0..count_sections {
        let mut section = [0u8; 40];
        if !read_at(
            &mut file,
            len,
            section_offset + (index as u64) * 40,
            &mut section,
        ) {
            report.status = "malformed_pe";
            return report;
        }
        sections.push(Section {
            virtual_address: little_u32(&section, 12).unwrap_or(0),
            raw_size: little_u32(&section, 16).unwrap_or(0),
            raw_offset: little_u32(&section, 20).unwrap_or(0),
        });
    }
    report.status = "parsed";
    let data_directories = little_u32(&optional, dir_count_at).unwrap_or(0);
    if data_directories < 2 {
        report.imports_status = "none_declared";
        return report;
    }
    let Some(import_rva) = little_u32(&optional, dir_start + 8) else {
        report.imports_status = "malformed";
        return report;
    };
    let Some(import_size) = little_u32(&optional, dir_start + 12) else {
        report.imports_status = "malformed";
        return report;
    };
    if import_rva == 0 || import_size == 0 {
        report.imports_status = "none_declared";
        return report;
    }
    let mut found_terminator = false;
    let mut unique = std::collections::HashSet::new();
    for index in 0..MAX_DLL_DESCRIPTORS {
        if (index as u64 + 1) * 20 > u64::from(import_size) {
            break;
        }
        let Some(rva) = import_rva.checked_add(index as u32 * 20) else {
            report.imports_status = "malformed";
            return report;
        };
        let Some(offset) = rva_to_offset(rva, size_of_headers, &sections, len) else {
            report.imports_status = "malformed";
            return report;
        };
        let mut descriptor = [0u8; 20];
        if !read_at(&mut file, len, offset, &mut descriptor) {
            report.imports_status = "malformed";
            return report;
        }
        if descriptor == [0u8; 20] {
            found_terminator = true;
            break;
        }
        let Some(name_rva) = little_u32(&descriptor, 12) else {
            report.imports_status = "malformed";
            return report;
        };
        let Some(name_offset) = rva_to_offset(name_rva, size_of_headers, &sections, len) else {
            report.imports_status = "malformed";
            return report;
        };
        let Some(name) = dll_name(&mut file, len, name_offset) else {
            report.imports_status = "malformed";
            return report;
        };
        let normal = name.to_ascii_lowercase();
        if unique.insert(normal) {
            if report.imported_dlls.len() < MAX_RETURNED_IMPORTS {
                report.imported_dlls.push(name);
            } else {
                report.imports_truncated = true;
            }
        }
    }
    report.imports_status = if found_terminator {
        if report.imports_truncated {
            "truncated"
        } else {
            "parsed"
        }
    } else {
        "incomplete"
    };
    report
}

pub fn report_json(path: &Path, display: &str) -> String {
    serde_json::to_string(&analyze_file(path, display))
        .unwrap_or_else(|_| "{\"status\":\"serialization_error\"}".to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_pe(import_rva: u32, bad_name: bool) -> Vec<u8> {
        let mut bytes = vec![0u8; 0x600];
        bytes[0..2].copy_from_slice(b"MZ");
        bytes[0x3c..0x40].copy_from_slice(&0x80u32.to_le_bytes());
        bytes[0x80..0x84].copy_from_slice(b"PE\0\0");
        bytes[0x84..0x86].copy_from_slice(&0x8664u16.to_le_bytes());
        bytes[0x86..0x88].copy_from_slice(&1u16.to_le_bytes());
        bytes[0x94..0x96].copy_from_slice(&0xf0u16.to_le_bytes());
        bytes[0x98..0x9a].copy_from_slice(&0x20bu16.to_le_bytes());
        bytes[0x98 + 60..0x98 + 64].copy_from_slice(&0x200u32.to_le_bytes());
        bytes[0x98 + 68..0x98 + 70].copy_from_slice(&2u16.to_le_bytes());
        bytes[0x98 + 108..0x98 + 112].copy_from_slice(&16u32.to_le_bytes());
        bytes[0x98 + 120..0x98 + 124].copy_from_slice(&import_rva.to_le_bytes());
        bytes[0x98 + 124..0x98 + 128].copy_from_slice(&40u32.to_le_bytes());
        let section = 0x80 + 24 + 0xf0;
        bytes[section + 12..section + 16].copy_from_slice(&0x1000u32.to_le_bytes());
        bytes[section + 16..section + 20].copy_from_slice(&0x400u32.to_le_bytes());
        bytes[section + 20..section + 24].copy_from_slice(&0x200u32.to_le_bytes());
        if import_rva == 0x1000 {
            bytes[0x200 + 12..0x200 + 16]
                .copy_from_slice(&(if bad_name { 0xfffffff0u32 } else { 0x1060u32 }).to_le_bytes());
            bytes[0x260..0x26c].copy_from_slice(b"KERNEL32.dll");
        }
        bytes
    }

    #[test]
    fn parse_x64_gui_imports_from_sections_without_loading_code() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("example.exe");
        fs::write(&file, sample_pe(0x1000, false)).unwrap();
        let report = analyze_file(&file, "example.exe");
        assert_eq!(report.status, "parsed");
        assert_eq!(report.subsystem, "windows_gui");
        assert_eq!(report.machine, "x86_64");
        assert_eq!(report.format, "pe32_plus");
        assert_eq!(report.imports_status, "parsed");
        assert_eq!(report.imported_dlls, vec!["KERNEL32.dll"]);
    }

    #[test]
    fn malformed_rva_and_non_pe_are_reported_not_crashes() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("example.exe");
        fs::write(&file, sample_pe(0x1000, true)).unwrap();
        assert_eq!(
            analyze_file(&file, "example.exe").imports_status,
            "malformed"
        );
        fs::write(&file, b"not an EXE").unwrap();
        assert_eq!(analyze_file(&file, "example.exe").status, "not_pe");
    }

    #[test]
    fn no_import_directory_does_not_invent_dependencies() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("example.exe");
        fs::write(&file, sample_pe(0, false)).unwrap();
        let report = analyze_file(&file, "example.exe");
        assert_eq!(report.imports_status, "none_declared");
        assert!(report.imported_dlls.is_empty());
    }
}

//! Read-only process memory telemetry for phase 0.
//! VmRSS is Linux RSS for the WHOLE AndroidPC process, not the Rust library.
use std::fs;

pub fn parse_vm_rss_kib(status: &str) -> Option<i64> {
    status.lines().find_map(|line| {
        let value = line.strip_prefix("VmRSS:")?;
        let mut parts = value.split_whitespace();
        let amount = parts.next()?.parse::<i64>().ok()?;
        if amount < 0 || parts.next()? != "kB" {
            return None;
        }
        Some(amount)
    })
}

pub fn android_process_rss_kib() -> i64 {
    fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|content| parse_vm_rss_kib(&content))
        .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_vm_rss_in_kib() {
        let status = "Name:\tandroidpc\nVmSize:\t12345 kB\nVmRSS:\t2048 kB\nThreads:\t16\n";
        assert_eq!(parse_vm_rss_kib(status), Some(2048));
    }

    #[test]
    fn rejects_missing_invalid_and_negative_values() {
        assert_eq!(parse_vm_rss_kib("VmSize: 12 kB\n"), None);
        assert_eq!(parse_vm_rss_kib("VmRSS: invalid kB\n"), None);
        assert_eq!(parse_vm_rss_kib("VmRSS: -10 kB\n"), None);
        assert_eq!(parse_vm_rss_kib("VmRSS: 10 MB\n"), None);
    }
}

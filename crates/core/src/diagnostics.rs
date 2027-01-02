//! Recent diagnostic lines from the transport, collected by the host app.
//!
//! Callers record steps, addresses, sizes and error causes. Chat text, file
//! contents, file names, keys and invitation secrets never belong here.

use std::{
    collections::VecDeque,
    path::Path,
    sync::Mutex,
    time::{SystemTime, UNIX_EPOCH},
};

const CAPACITY: usize = 500;

#[derive(Debug, Clone, PartialEq)]
pub struct LogLine {
    /// Milliseconds since the Unix epoch.
    pub time: u64,
    pub warning: bool,
    pub area: &'static str,
    pub message: String,
}

static LINES: Mutex<VecDeque<LogLine>> = Mutex::new(VecDeque::new());

pub fn record(warning: bool, area: &'static str, message: String) {
    let time = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as u64);
    let mut lines = LINES.lock().unwrap_or_else(|e| e.into_inner());
    if lines.len() == CAPACITY {
        lines.pop_front();
    }
    lines.push_back(LogLine {
        time,
        warning,
        area,
        message,
    });
}

pub fn info(area: &'static str, message: impl Into<String>) {
    record(false, area, message.into());
}

pub fn warn(area: &'static str, message: impl Into<String>) {
    record(true, area, message.into());
}

/// Remove and return the lines recorded since the last call.
pub fn take() -> Vec<LogLine> {
    LINES
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .drain(..)
        .collect()
}

/// Describe a file by its type only.
pub fn kind(path: &Path) -> String {
    match path.extension().and_then(|e| e.to_str()) {
        Some(ext) if ext.len() <= 8 && ext.chars().all(|c| c.is_ascii_alphanumeric()) => {
            format!(".{} file", ext.to_ascii_lowercase())
        }
        _ => "file".into(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn describes_files_without_their_names() {
        assert_eq!(kind(Path::new("/a/secret plan.PDF")), ".pdf file");
        assert_eq!(kind(Path::new("/a/secret")), "file");
        assert_eq!(kind(Path::new("/a/x.私人")), "file");
    }

    #[test]
    fn keeps_only_recent_lines() {
        for i in 0..CAPACITY + 10 {
            info("test", i.to_string());
        }
        assert!(take().len() <= CAPACITY);
    }
}

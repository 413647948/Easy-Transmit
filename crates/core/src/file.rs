use std::{
    fs::{self, OpenOptions, TryLockError},
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

use anyhow::{Result, ensure};
use tempfile::TempPath;
use tokio::{fs::File, io::AsyncWriteExt};

use crate::wire;

/// Interrupted downloads wait here, inside the inbox, until the same peer resends them.
pub const PARTIAL_DIR: &str = ".easy-partial";
const PARTIAL_LIFETIME: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const MAX_PARTIALS: usize = 8;

#[derive(Debug, PartialEq, Clone, Copy)]
pub struct Progress {
    pub transferred: u64,
    pub total: u64,
}

#[derive(Debug, PartialEq)]
pub enum Outcome {
    Saved,
    Cancelled,
    AlreadyExists,
    /// Stopped by `Sender::suspend_handle`. The receiver keeps what it has.
    Suspended,
}

pub(crate) fn check_name(name: &str) -> Result<()> {
    ensure!(
        !matches!(name, "" | "." | "..")
            && !name.eq_ignore_ascii_case(PARTIAL_DIR)
            && name.len() <= 255
            && !name.contains(['/', '\\', ':'])
            && !name.chars().any(char::is_control),
        "invalid filename"
    );
    Ok(())
}

/// Check that `path` can be offered to a peer, without touching the network.
pub fn check_source(path: &Path) -> Result<()> {
    use anyhow::Context;
    let name = path
        .file_name()
        .and_then(|s| s.to_str())
        .context("expected UTF-8 filename")?;
    check_name(name)?;
    ensure!(fs::metadata(path)?.is_file(), "expected regular file");
    fs::File::open(path)?;
    Ok(())
}

/// Dropping an `Incoming` leaves its bytes on disk for a later resume.
/// Only `discard` and `finish` remove them.
pub(crate) struct Incoming {
    file: File,
    partial: PathBuf,
    destination: PathBuf,
    progress: Progress,
    hash: blake3::Hasher,
}

impl Incoming {
    #[cfg(test)]
    pub async fn offer(inbox: &Path, peer: &str, header: &[u8]) -> Result<Option<Self>> {
        Self::offer_with(inbox, peer, header, false).await
    }

    /// With `rename`, an existing file of the same name does not reject the
    /// offer; the new one gets a numbered name.
    pub async fn offer_with(
        inbox: &Path,
        peer: &str,
        header: &[u8],
        rename: bool,
    ) -> Result<Option<Self>> {
        ensure!(header.len() > 8, "truncated offer");
        let total = u64::from_be_bytes(header[..8].try_into()?);
        let name = std::str::from_utf8(&header[8..])?;
        check_name(name)?;
        let mut destination = inbox.join(name);
        if rename && destination.try_exists()? {
            destination = numbered(inbox, name)?;
        }
        let dir = inbox.join(PARTIAL_DIR);
        // Scope resume points to the authenticated sender. Hashed names stay
        // short even when the real file name uses all 255 bytes.
        let key = blake3::hash(format!("{peer}/{name}").as_bytes())
            .to_hex()
            .to_string();
        let inbox = inbox.to_owned();
        tokio::task::spawn_blocking(move || Self::open(&inbox, &dir, &key, destination, total))
            .await?
    }

    fn open(
        inbox: &Path,
        dir: &Path,
        key: &str,
        destination: PathBuf,
        total: u64,
    ) -> Result<Option<Self>> {
        fs::create_dir_all(inbox)?;
        let partial = dir.join(format!("{key}-{total}.part"));
        if destination.try_exists()? {
            prune(dir, key, None);
            return Ok(None);
        }
        fs::create_dir_all(dir)?;
        ensure!(
            fs::symlink_metadata(dir)?.is_dir(),
            "invalid partial directory"
        );
        prune(dir, key, Some(&partial));

        let mut options = OpenOptions::new();
        options.read(true).write(true).create(true).truncate(false);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        if fs::symlink_metadata(&partial).is_ok_and(|meta| !meta.is_file()) {
            fs::remove_file(&partial)?;
        }
        let mut file = options.open(&partial)?;
        lock(&file)?;
        let mut offset = file.metadata()?.len();
        if offset > total {
            file.set_len(0)?;
            offset = 0;
        }
        let mut hash = blake3::Hasher::new();
        let mut buffer = vec![0; wire::MAX_PAYLOAD];
        let mut left = offset;
        while left > 0 {
            let limit = left.min(buffer.len() as u64) as usize;
            file.read_exact(&mut buffer[..limit])?;
            hash.update(&buffer[..limit]);
            left -= limit as u64;
        }
        file.seek(SeekFrom::Start(offset))?;
        Ok(Some(Self {
            file: File::from_std(file),
            partial,
            destination,
            progress: Progress {
                transferred: offset,
                total,
            },
            hash,
        }))
    }

    pub fn progress(&self) -> Progress {
        self.progress
    }

    /// Resume reply: the offset followed by the digest of the bytes already held.
    pub fn resume_point(&self) -> Vec<u8> {
        [
            &self.progress.transferred.to_be_bytes()[..],
            self.hash.finalize().as_bytes(),
        ]
        .concat()
    }

    pub async fn restart(&mut self) -> Result<()> {
        use tokio::io::AsyncSeekExt;
        self.file.flush().await?;
        self.file.set_len(0).await?;
        self.file.seek(SeekFrom::Start(0)).await?;
        self.hash.reset();
        self.progress.transferred = 0;
        Ok(())
    }

    pub async fn chunk(&mut self, data: &[u8]) -> Result<Progress> {
        let remaining = self.progress.total - self.progress.transferred;
        ensure!(
            !data.is_empty() && data.len() as u64 <= remaining,
            "invalid chunk length"
        );
        // The write completes in the background while the next frame arrives.
        // A later resume measures the bytes that actually reached the file.
        self.file.write_all(data).await?;
        self.hash.update(data);
        self.progress.transferred += data.len() as u64;
        Ok(self.progress)
    }

    /// Finish pending writes so that an immediate reconnect sees every byte.
    pub async fn park(mut self) {
        let _ = self.file.flush().await;
        if self.progress.transferred == 0 {
            self.discard().await;
        }
    }

    pub async fn discard(mut self) {
        let _ = self.file.flush().await;
        drop(self.file);
        remove(&self.partial);
    }

    pub async fn finish(mut self, digest: &[u8]) -> Result<PathBuf> {
        let result = self.publish(digest).await;
        drop(self.file);
        remove(&self.partial);
        result.map(|()| self.destination)
    }

    async fn publish(&mut self, digest: &[u8]) -> Result<()> {
        ensure!(
            self.progress.transferred == self.progress.total,
            "incomplete file"
        );
        ensure!(self.hash.finalize().as_bytes() == digest, "BLAKE3 mismatch");
        self.file.flush().await?;
        self.file.sync_all().await?;
        // Uses an exclusive rename. Android forbids hard links in app storage.
        TempPath::try_from_path(&self.partial)?.persist_noclobber(&self.destination)?;
        Ok(())
    }
}

fn numbered(inbox: &Path, name: &str) -> Result<PathBuf> {
    let (stem, ext) = match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && ext.len() <= 16 => (stem, format!(".{ext}")),
        _ => (name, String::new()),
    };
    let mut end = stem.len().min(255 - ext.len() - 8);
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    for n in 1..10_000 {
        let path = inbox.join(format!("{} ({n}){ext}", &stem[..end]));
        if !path.try_exists()? {
            return Ok(path);
        }
    }
    anyhow::bail!("too many files with the same name")
}

// A stale session for the same peer may still hold this file for a moment.
fn lock(file: &fs::File) -> io::Result<()> {
    for _ in 0..60 {
        match file.try_lock() {
            Ok(()) => return Ok(()),
            Err(TryLockError::WouldBlock) => std::thread::sleep(Duration::from_millis(50)),
            Err(TryLockError::Error(error)) if error.kind() == io::ErrorKind::Unsupported => {
                return Ok(());
            }
            Err(TryLockError::Error(error)) => return Err(error),
        }
    }
    Err(io::Error::new(
        io::ErrorKind::WouldBlock,
        "partial file is still in use",
    ))
}

fn remove(partial: &Path) {
    let _ = fs::remove_file(partial);
    if let Some(dir) = partial.parent() {
        // Fails harmlessly while other resume points remain.
        let _ = fs::remove_dir(dir);
    }
}

/// Drop resume points for another size of the same file, expired ones, and
/// the oldest beyond `MAX_PARTIALS`.
fn prune(dir: &Path, key: &str, keep: Option<&Path>) {
    if !fs::symlink_metadata(dir).is_ok_and(|meta| meta.is_dir()) {
        return;
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let now = SystemTime::now();
    let mut others = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = entry.metadata() else { continue };
        let modified = meta.modified().unwrap_or(now);
        let expired = now
            .duration_since(modified)
            .is_ok_and(|age| age > PARTIAL_LIFETIME);
        let same = entry.file_name().to_string_lossy().starts_with(key);
        let current = keep == Some(path.as_path());
        if expired || (same && !current) {
            let _ = fs::remove_file(&path);
        } else if !current {
            others.push((modified, path));
        }
    }
    others.sort();
    let excess = others.len().saturating_sub(MAX_PARTIALS - 1);
    for (_, path) in &others[..excess] {
        let _ = fs::remove_file(path);
    }
    if keep.is_none() {
        let _ = fs::remove_dir(dir);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn header(total: u64, name: &str) -> Vec<u8> {
        [&total.to_be_bytes()[..], name.as_bytes()].concat()
    }

    async fn offer(dir: &Path, total: u64, name: &str) -> Incoming {
        Incoming::offer(dir, "peer", &header(total, name))
            .await
            .unwrap()
            .unwrap()
    }

    #[test]
    fn rejects_paths_and_control_characters() {
        for name in [
            "",
            ".",
            "..",
            "../bad",
            "/root",
            "a\\b",
            "C:x",
            "a\nb",
            "a\0",
            PARTIAL_DIR,
        ] {
            assert!(check_name(name).is_err());
        }
        check_name("照片 1.png").unwrap();
    }

    #[tokio::test]
    async fn renaming_keeps_the_existing_file() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("a.jpg"), b"old").unwrap();
        let mut file = Incoming::offer_with(dir.path(), "peer", &header(1, "a.jpg"), true)
            .await
            .unwrap()
            .unwrap();
        file.chunk(b"x").await.unwrap();
        let path = file.finish(blake3::hash(b"x").as_bytes()).await.unwrap();
        assert_eq!(path, dir.path().join("a (1).jpg"));
        assert_eq!(fs::read(dir.path().join("a.jpg")).unwrap(), b"old");
    }

    #[tokio::test]
    async fn bad_size_digest_or_concurrent_creation_never_publishes_data() {
        let dir = tempfile::tempdir().unwrap();
        let mut file = offer(dir.path(), 3, "test").await;
        assert!(file.chunk(b"abcd").await.is_err());
        assert!(file.finish(&[]).await.is_err());
        let mut file = offer(dir.path(), 3, "test").await;
        file.chunk(b"abc").await.unwrap();
        assert!(file.finish(&[0; 32]).await.is_err());
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);

        let mut file = offer(dir.path(), 3, "test").await;
        file.chunk(b"abc").await.unwrap();
        let path = dir.path().join("test");
        fs::write(&path, "original").unwrap();
        assert!(file.finish(blake3::hash(b"abc").as_bytes()).await.is_err());
        assert_eq!(fs::read(path).unwrap(), b"original");
    }

    #[tokio::test]
    async fn matching_partial_resumes_and_size_change_starts_over() {
        let dir = tempfile::tempdir().unwrap();
        let mut first = offer(dir.path(), 6, "resume").await;
        assert_eq!(first.progress().transferred, 0);
        first.chunk(b"abc").await.unwrap();
        first.park().await;

        // Another trusted device cannot continue this prefix.
        let other = Incoming::offer(dir.path(), "other", &header(6, "resume"))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(other.progress().transferred, 0);
        other.discard().await;

        let mut resumed = offer(dir.path(), 6, "resume").await;
        assert_eq!(resumed.progress().transferred, 3);
        assert_eq!(
            &resumed.resume_point()[8..],
            blake3::hash(b"abc").as_bytes()
        );
        resumed.chunk(b"def").await.unwrap();
        let path = resumed
            .finish(blake3::hash(b"abcdef").as_bytes())
            .await
            .unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"abcdef");

        fs::remove_file(&path).unwrap();
        let mut again = offer(dir.path(), 6, "resume").await;
        again.chunk(b"abc").await.unwrap();
        again.park().await;
        let fresh = offer(dir.path(), 3, "resume").await;
        assert_eq!(fresh.progress().transferred, 0);
        fresh.discard().await;
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);
    }

    #[tokio::test]
    async fn abandoned_partials_are_bounded_and_expire() {
        let dir = tempfile::tempdir().unwrap();
        for i in 0..MAX_PARTIALS + 3 {
            let mut file = offer(dir.path(), 10, &format!("{i}")).await;
            file.chunk(b"abc").await.unwrap();
            file.park().await;
        }
        let partials = dir.path().join(PARTIAL_DIR);
        assert_eq!(partials.read_dir().unwrap().count(), MAX_PARTIALS);
        let old = SystemTime::now() - PARTIAL_LIFETIME - Duration::from_secs(60);
        for entry in partials.read_dir().unwrap() {
            let file = OpenOptions::new()
                .write(true)
                .open(entry.unwrap().path())
                .unwrap();
            file.set_modified(old).unwrap();
        }
        offer(dir.path(), 10, "new").await.discard().await;
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);
    }
}

use std::path::{Path, PathBuf};

use anyhow::{Result, ensure};
use tokio::{
    fs::{self, File, OpenOptions},
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt},
};

use crate::wire;

const PARTIAL_DIR: &str = ".easy-partial";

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
}

pub(crate) fn check_name(name: &str) -> Result<()> {
    ensure!(
        !matches!(name, "" | "." | "..")
            && name.len() <= 255
            && !name.contains(['/', '\\', ':'])
            && !name.chars().any(char::is_control),
        "invalid filename"
    );
    Ok(())
}

pub(crate) struct Incoming {
    file: File,
    partial: PathBuf,
    meta: PathBuf,
    destination: PathBuf,
    progress: Progress,
    hash: blake3::Hasher,
}

pub(crate) struct Accepted {
    pub incoming: Incoming,
    pub offset: u64,
}

impl Incoming {
    pub async fn offer(inbox: &Path, header: &[u8]) -> Result<Option<Accepted>> {
        ensure!(header.len() > 8, "truncated offer");
        let total = u64::from_be_bytes(header[..8].try_into()?);
        let name = std::str::from_utf8(&header[8..])?;
        check_name(name)?;
        let destination = inbox.join(name);
        fs::create_dir_all(inbox).await?;
        let (partial, meta) = partial_paths(inbox, name);
        if fs::try_exists(&destination).await? {
            remove_partial(&partial, &meta).await;
            return Ok(None);
        }
        fs::create_dir_all(partial.parent().unwrap()).await?;
        if let Some(offset) = resume_offset(&partial, &meta, total).await? {
            let mut file = OpenOptions::new()
                .read(true)
                .write(true)
                .open(&partial)
                .await?;
            let mut hash = blake3::Hasher::new();
            hash_prefix(&mut file, offset, &mut hash).await?;
            return Ok(Some(Accepted {
                incoming: Self {
                    file,
                    partial,
                    meta,
                    destination,
                    progress: Progress {
                        transferred: offset,
                        total,
                    },
                    hash,
                },
                offset,
            }));
        }
        remove_partial(&partial, &meta).await;
        fs::create_dir_all(partial.parent().unwrap()).await?;
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .open(&partial)
            .await?;
        fs::write(&meta, total.to_be_bytes()).await?;
        Ok(Some(Accepted {
            incoming: Self {
                file,
                partial,
                meta,
                destination,
                progress: Progress {
                    transferred: 0,
                    total,
                },
                hash: blake3::Hasher::new(),
            },
            offset: 0,
        }))
    }

    pub fn progress(&self) -> Progress {
        self.progress
    }

    pub async fn chunk(&mut self, data: &[u8]) -> Result<Progress> {
        let remaining = self.progress.total - self.progress.transferred;
        ensure!(
            !data.is_empty() && data.len() as u64 <= remaining,
            "invalid chunk length"
        );
        self.file.write_all(data).await?;
        // Flush each chunk so an unexpected disconnect keeps a resumable prefix.
        self.file.flush().await?;
        self.hash.update(data);
        self.progress.transferred += data.len() as u64;
        Ok(self.progress)
    }

    pub async fn park(&mut self) -> Result<()> {
        self.file.flush().await?;
        self.file.sync_data().await?;
        Ok(())
    }

    pub async fn discard(mut self) {
        self.remove().await;
    }

    pub async fn finish(mut self, digest: &[u8]) -> Result<PathBuf> {
        let published = self.publish(digest).await;
        if published.is_err() {
            self.remove().await;
        }
        published
    }

    async fn publish(&mut self, digest: &[u8]) -> Result<PathBuf> {
        ensure!(
            self.progress.transferred == self.progress.total,
            "incomplete file"
        );
        ensure!(self.hash.finalize().as_bytes() == digest, "BLAKE3 mismatch");
        self.file.flush().await?;
        self.file.sync_all().await?;
        // hard_link fails if the destination appeared while this file was in flight.
        fs::hard_link(&self.partial, &self.destination).await?;
        let _ = fs::remove_file(&self.partial).await;
        let _ = fs::remove_file(&self.meta).await;
        remove_empty_partial_dir(self.partial.parent().unwrap()).await;
        Ok(self.destination.clone())
    }

    async fn remove(&mut self) {
        remove_partial(&self.partial, &self.meta).await;
    }
}

fn partial_paths(inbox: &Path, name: &str) -> (PathBuf, PathBuf) {
    let dir = inbox.join(PARTIAL_DIR);
    let partial = dir.join(name);
    // Sidecar names stay within filesystem limits even when the file name is 255 bytes.
    let meta = dir.join(format!("{}.len", blake3::hash(name.as_bytes()).to_hex()));
    (partial, meta)
}

async fn resume_offset(partial: &Path, meta: &Path, total: u64) -> Result<Option<u64>> {
    let Ok(saved) = fs::read(meta).await else {
        return Ok(None);
    };
    if saved.len() != 8 || u64::from_be_bytes(saved.try_into().unwrap()) != total {
        return Ok(None);
    }
    let Ok(info) = fs::metadata(partial).await else {
        return Ok(None);
    };
    let offset = info.len();
    if !info.is_file() || offset == 0 || offset > total {
        return Ok(None);
    }
    Ok(Some(offset))
}

async fn hash_prefix(file: &mut File, offset: u64, hash: &mut blake3::Hasher) -> Result<()> {
    file.seek(std::io::SeekFrom::Start(0)).await?;
    let mut left = offset;
    let mut buffer = vec![0; wire::MAX_PAYLOAD];
    while left > 0 {
        let limit = left.min(buffer.len() as u64) as usize;
        let n = file.read(&mut buffer[..limit]).await?;
        ensure!(n != 0, "partial file shortened");
        hash.update(&buffer[..n]);
        left -= n as u64;
    }
    Ok(())
}

async fn remove_partial(partial: &Path, meta: &Path) {
    let _ = fs::remove_file(partial).await;
    let _ = fs::remove_file(meta).await;
    if let Some(dir) = partial.parent() {
        remove_empty_partial_dir(dir).await;
    }
}

async fn remove_empty_partial_dir(dir: &Path) {
    let Ok(mut entries) = fs::read_dir(dir).await else {
        return;
    };
    if entries.next_entry().await.ok().flatten().is_none() {
        let _ = fs::remove_dir(dir).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_paths_and_control_characters() {
        for name in [
            "", ".", "..", "../bad", "/root", "a\\b", "C:x", "a\nb", "a\0",
        ] {
            assert!(check_name(name).is_err());
        }
        check_name("照片 1.png").unwrap();
    }

    #[tokio::test]
    async fn bad_size_digest_or_concurrent_creation_never_publishes_data() {
        let dir = tempfile::tempdir().unwrap();
        let header = [&3_u64.to_be_bytes()[..], b"test"].concat();
        let offer = || Incoming::offer(dir.path(), &header);
        let mut file = offer().await.unwrap().unwrap().incoming;
        assert!(file.chunk(b"abcd").await.is_err());
        assert!(file.finish(&[]).await.is_err());
        let mut file = offer().await.unwrap().unwrap().incoming;
        file.chunk(b"abc").await.unwrap();
        assert!(file.finish(&[0; 32]).await.is_err());
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);

        let mut file = offer().await.unwrap().unwrap().incoming;
        file.chunk(b"abc").await.unwrap();
        let path = dir.path().join("test");
        fs::write(&path, "original").await.unwrap();
        assert!(file.finish(blake3::hash(b"abc").as_bytes()).await.is_err());
        assert_eq!(fs::read(path).await.unwrap(), b"original");
    }

    #[tokio::test]
    async fn matching_partial_resumes_and_size_change_starts_over() {
        let dir = tempfile::tempdir().unwrap();
        let header = [&6_u64.to_be_bytes()[..], b"resume"].concat();
        let mut first = Incoming::offer(dir.path(), &header).await.unwrap().unwrap();
        assert_eq!(first.offset, 0);
        first.incoming.chunk(b"abc").await.unwrap();
        first.incoming.park().await.unwrap();
        drop(first);

        let mut resumed = Incoming::offer(dir.path(), &header).await.unwrap().unwrap();
        assert_eq!(resumed.offset, 3);
        resumed.incoming.chunk(b"def").await.unwrap();
        let path = resumed
            .incoming
            .finish(blake3::hash(b"abcdef").as_bytes())
            .await
            .unwrap();
        assert_eq!(fs::read(&path).await.unwrap(), b"abcdef");

        let shorter = [&3_u64.to_be_bytes()[..], b"resume"].concat();
        fs::remove_file(&path).await.unwrap();
        let mut again = Incoming::offer(dir.path(), &header).await.unwrap().unwrap();
        again.incoming.chunk(b"abc").await.unwrap();
        drop(again);
        let fresh = Incoming::offer(dir.path(), &shorter)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(fresh.offset, 0);
        fresh.incoming.discard().await;
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);
    }
}

use std::path::{Path, PathBuf};

use anyhow::{Result, ensure};
use tempfile::{NamedTempFile, TempPath};
use tokio::{
    fs::{self, File},
    io::AsyncWriteExt,
};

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
    temp: TempPath,
    destination: PathBuf,
    progress: Progress,
    hash: blake3::Hasher,
}

impl Incoming {
    pub async fn offer(inbox: &Path, header: &[u8]) -> Result<Option<Self>> {
        ensure!(header.len() > 8, "truncated offer");
        let total = u64::from_be_bytes(header[..8].try_into()?);
        let name = std::str::from_utf8(&header[8..])?;
        check_name(name)?;
        let destination = inbox.join(name);
        fs::create_dir_all(inbox).await?;
        if fs::try_exists(&destination).await? {
            return Ok(None);
        }
        // Keep the temporary file on the same filesystem as its final destination.
        // Dropping TempPath on any error, cancellation or disconnect removes it.
        let (file, temp) = NamedTempFile::new_in(inbox)?.into_parts();
        Ok(Some(Self {
            file: File::from_std(file),
            temp,
            destination,
            progress: Progress {
                transferred: 0,
                total,
            },
            hash: blake3::Hasher::new(),
        }))
    }

    pub async fn chunk(&mut self, data: &[u8]) -> Result<Progress> {
        let remaining = self.progress.total - self.progress.transferred;
        ensure!(
            !data.is_empty() && data.len() as u64 <= remaining,
            "invalid chunk length"
        );
        self.file.write_all(data).await?;
        self.hash.update(data);
        self.progress.transferred += data.len() as u64;
        Ok(self.progress)
    }

    pub async fn finish(mut self, digest: &[u8]) -> Result<PathBuf> {
        ensure!(
            self.progress.transferred == self.progress.total,
            "incomplete file"
        );
        ensure!(self.hash.finalize().as_bytes() == digest, "BLAKE3 mismatch");
        self.file.flush().await?;
        self.file.sync_all().await?;
        drop(self.file);
        self.temp.persist_noclobber(&self.destination)?;
        Ok(self.destination)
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
        let mut file = offer().await.unwrap().unwrap();
        assert!(file.chunk(b"abcd").await.is_err());
        assert!(file.finish(&[]).await.is_err());
        let mut file = offer().await.unwrap().unwrap();
        file.chunk(b"abc").await.unwrap();
        assert!(file.finish(&[0; 32]).await.is_err());
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);

        let mut file = offer().await.unwrap().unwrap();
        file.chunk(b"abc").await.unwrap();
        let path = dir.path().join("test");
        fs::write(&path, "original").await.unwrap();
        assert!(file.finish(blake3::hash(b"abc").as_bytes()).await.is_err());
        assert_eq!(fs::read(path).await.unwrap(), b"original");
    }
}

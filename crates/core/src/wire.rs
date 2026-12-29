use anyhow::{Result, ensure};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const TEXT: u8 = 1;
pub const CLOSE: u8 = 2;
pub const MAX_PAYLOAD: usize = 256 * 1024;

// Fixed header: one-byte opcode, then a big-endian length excluding the header.
pub async fn write(writer: &mut (impl AsyncWrite + Unpin), op: u8, body: &[u8]) -> Result<()> {
    ensure!(body.len() <= MAX_PAYLOAD, "frame too large");
    let mut header = [op; 5];
    header[1..].copy_from_slice(&(body.len() as u32).to_be_bytes());
    writer.write_all(&header).await?;
    writer.write_all(body).await?;
    writer.flush().await?;
    Ok(())
}

pub async fn read(reader: &mut (impl AsyncRead + Unpin), body: &mut Vec<u8>) -> Result<u8> {
    let op = reader.read_u8().await?;
    let len = reader.read_u32().await? as usize;
    ensure!(len <= MAX_PAYLOAD, "frame too large");
    body.resize(len, 0);
    reader.read_exact(body).await?;
    Ok(op)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn rejects_invalid_lengths_before_allocating_or_delivering() {
        let mut buf = Vec::new();
        assert!(
            read(&mut &[TEXT, 255, 255, 255, 255][..], &mut buf)
                .await
                .is_err()
        );
        assert_eq!(buf.capacity(), 0);
        assert!(
            read(&mut &[TEXT, 0, 0, 0, 2, 1][..], &mut buf)
                .await
                .is_err()
        );
    }
}

use anyhow::{Result, ensure};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const TEXT: u8 = 1;
pub const CLOSE: u8 = 2;
pub const OFFER: u8 = 3;
pub const READY: u8 = 4;
pub const REJECT: u8 = 5;
pub const CHUNK: u8 = 6;
pub const FINISH: u8 = 7;
pub const SAVED: u8 = 8;
pub const CANCEL: u8 = 9;
pub const RESUME: u8 = 10;
pub const RESTART: u8 = 11;
pub const CLIPBOARD: u8 = 12;
pub const RESUME_LEN: usize = 8 + 32;
pub const MAX_PAYLOAD: usize = 256 * 1024;

// Fixed header: one-byte opcode, then a big-endian length excluding the header.
pub async fn write(writer: &mut (impl AsyncWrite + Unpin), op: u8, body: &[u8]) -> Result<()> {
    ensure!(body.len() <= MAX_PAYLOAD, "frame too large");
    let mut header = [op; 5];
    header[1..].copy_from_slice(&(body.len() as u32).to_be_bytes());
    if body.len() <= 1024 {
        // One TLS record for small frames such as acknowledgements and text.
        let mut frame = Vec::with_capacity(header.len() + body.len());
        frame.extend_from_slice(&header);
        frame.extend_from_slice(body);
        writer.write_all(&frame).await?;
    } else {
        writer.write_all(&header).await?;
        writer.write_all(body).await?;
    }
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

use std::{
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use tokio::{
    fs::File,
    io::{self, AsyncReadExt, ReadHalf, WriteHalf},
    net::TcpStream,
    sync::{Mutex, mpsc},
    time::timeout,
};
use tokio_rustls::TlsStream;

use crate::{
    CancellationToken, Outcome, Progress, Session,
    file::{Accepted, Incoming, check_name},
    wire,
};

type Stream = TlsStream<TcpStream>;

// Acknowledgements may interleave with outbound data, but never split a frame.
#[derive(Clone)]
struct Writer(Arc<Mutex<WriteHalf<Stream>>>);

impl Writer {
    async fn frame(&self, op: u8, payload: &[u8]) -> Result<()> {
        let mut writer = self.0.lock().await;
        timeout(
            Duration::from_secs(60),
            wire::write(&mut *writer, op, payload),
        )
        .await
        .context("write timed out")?
    }
}

pub struct Sender {
    writer: Writer,
    responses: mpsc::Receiver<(u8, Vec<u8>)>,
}

pub struct Receiver {
    reader: ReadHalf<Stream>,
    writer: Writer,
    responses: mpsc::Sender<(u8, Vec<u8>)>,
    body: Vec<u8>,
}

#[derive(Debug, PartialEq)]
pub enum Event {
    Text(String),
    Receiving(Progress),
    Received(PathBuf),
    Cancelled,
}

impl Session {
    pub fn split(self) -> (Sender, Receiver) {
        let (reader, writer) = io::split(self.0);
        let writer = Writer(Arc::new(Mutex::new(writer)));
        let (tx, rx) = mpsc::channel(1);
        (
            Sender {
                writer: writer.clone(),
                responses: rx,
            },
            Receiver {
                reader,
                writer,
                responses: tx,
                body: Vec::new(),
            },
        )
    }
}

impl Sender {
    pub async fn text(&mut self, text: &str) -> Result<()> {
        self.writer.frame(wire::TEXT, text.as_bytes()).await
    }

    pub async fn close(self) -> Result<()> {
        self.writer.frame(wire::CLOSE, &[]).await
    }

    async fn response(&mut self) -> Result<(u8, Vec<u8>)> {
        timeout(Duration::from_secs(60), self.responses.recv())
            .await
            .context("peer response timed out")?
            .context("peer disconnected")
    }

    /// One file per direction at a time. Drive Receiver::run concurrently for replies.
    /// Cancel between complete frames via `cancel`, not by dropping the future.
    pub async fn file(
        &mut self,
        path: &Path,
        cancel: &CancellationToken,
        mut progress: impl FnMut(Progress),
    ) -> Result<Outcome> {
        let name = path
            .file_name()
            .and_then(|s| s.to_str())
            .context("expected UTF-8 filename")?;
        check_name(name)?;
        let mut file = File::open(path).await?;
        let meta = file.metadata().await?;
        ensure!(meta.is_file(), "expected regular file");
        let total = meta.len();
        let header = [&total.to_be_bytes()[..], name.as_bytes()].concat();
        self.writer.frame(wire::OFFER, &header).await?;
        let offset = match self.response().await? {
            (wire::READY, body) if body.is_empty() => 0,
            (wire::REJECT, body) if body.is_empty() => return Ok(Outcome::AlreadyExists),
            (wire::RESUME, body) if body.len() == 8 => {
                let offset = u64::from_be_bytes(body.try_into().unwrap());
                ensure!(offset <= total, "invalid resume offset");
                offset
            }
            _ => bail!("invalid offer response"),
        };

        let mut hash = blake3::Hasher::new();
        let mut buffer = vec![0; wire::MAX_PAYLOAD];
        let mut transferred = 0;
        while transferred < offset {
            let limit = (offset - transferred).min(buffer.len() as u64) as usize;
            let n = file.read(&mut buffer[..limit]).await?;
            ensure!(n != 0, "file shortened during transfer");
            hash.update(&buffer[..n]);
            transferred += n as u64;
        }
        if offset > 0 {
            progress(Progress { transferred, total });
        }
        loop {
            if cancel.is_cancelled() {
                self.writer.frame(wire::CANCEL, &[]).await?;
                return Ok(Outcome::Cancelled);
            }
            if transferred == total {
                break;
            }
            let limit = (total - transferred).min(buffer.len() as u64) as usize;
            let n = file.read(&mut buffer[..limit]).await?;
            ensure!(n != 0, "file shortened during transfer");
            hash.update(&buffer[..n]);
            self.writer.frame(wire::CHUNK, &buffer[..n]).await?;
            transferred += n as u64;
            progress(Progress { transferred, total });
        }
        ensure!(
            file.read(&mut buffer[..1]).await? == 0,
            "file grew during transfer"
        );
        self.writer
            .frame(wire::FINISH, hash.finalize().as_bytes())
            .await?;
        ensure!(
            matches!(self.response().await?, (wire::SAVED, body) if body.is_empty()),
            "file not acknowledged"
        );
        Ok(Outcome::Saved)
    }
}

impl Receiver {
    /// Drive this loop continuously. On error, discard both halves of the session.
    pub async fn run(mut self, inbox: &Path, mut on_event: impl FnMut(Event)) -> Result<()> {
        let mut incoming = None;
        let result = self.drive(inbox, &mut incoming, &mut on_event).await;
        if result.is_err()
            && let Some(file) = incoming.as_mut()
        {
            let _ = file.park().await;
        }
        result
    }

    async fn drive(
        &mut self,
        inbox: &Path,
        incoming: &mut Option<Incoming>,
        on_event: &mut impl FnMut(Event),
    ) -> Result<()> {
        loop {
            let op = wire::read(&mut self.reader, &mut self.body).await?;
            match op {
                wire::TEXT => on_event(Event::Text(std::str::from_utf8(&self.body)?.to_owned())),
                wire::CLOSE if self.body.is_empty() && incoming.is_none() => return Ok(()),
                wire::CLOSE if self.body.is_empty() => bail!("closed during transfer"),
                wire::READY | wire::REJECT | wire::SAVED if self.body.is_empty() => {
                    self.responses
                        .try_send((op, Vec::new()))
                        .context("unexpected file response")?;
                }
                wire::RESUME if self.body.len() == 8 => {
                    self.responses
                        .try_send((op, self.body.clone()))
                        .context("unexpected file response")?;
                }
                wire::OFFER if incoming.is_none() => {
                    match Incoming::offer(inbox, &self.body).await? {
                        Some(Accepted {
                            incoming: file,
                            offset: 0,
                        }) => {
                            *incoming = Some(file);
                            self.writer.frame(wire::READY, &[]).await?;
                        }
                        Some(Accepted {
                            incoming: file,
                            offset,
                        }) => {
                            let progress = file.progress();
                            *incoming = Some(file);
                            self.writer
                                .frame(wire::RESUME, &offset.to_be_bytes())
                                .await?;
                            on_event(Event::Receiving(progress));
                        }
                        None => self.writer.frame(wire::REJECT, &[]).await?,
                    }
                }
                wire::CHUNK => {
                    let file = incoming.as_mut().context("unexpected chunk")?;
                    match file.chunk(&self.body).await {
                        Ok(progress) => on_event(Event::Receiving(progress)),
                        Err(error) => {
                            incoming.take().unwrap().discard().await;
                            return Err(error);
                        }
                    }
                }
                wire::FINISH => {
                    let file = incoming.take().context("unexpected finish")?;
                    let path = file.finish(&self.body).await?;
                    self.writer.frame(wire::SAVED, &[]).await?;
                    on_event(Event::Received(path));
                }
                wire::CANCEL if self.body.is_empty() => {
                    incoming
                        .take()
                        .context("unexpected cancellation")?
                        .discard()
                        .await;
                    on_event(Event::Cancelled);
                }
                _ => {
                    if let Some(file) = incoming.take() {
                        file.discard().await;
                    }
                    bail!("invalid frame: {op}");
                }
            }
        }
    }
}

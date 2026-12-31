use std::{
    fmt,
    io::SeekFrom,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use tokio::{
    fs::File,
    io::{self, AsyncReadExt, AsyncSeekExt, BufReader, ReadHalf, WriteHalf},
    net::TcpStream,
    sync::{Mutex, mpsc},
    time::timeout,
};
use tokio_rustls::TlsStream;

use crate::{
    CancellationToken, Outcome, Progress, Session,
    file::{Incoming, check_name},
    wire,
};

type Stream = TlsStream<TcpStream>;

/// The connection failed. Unlike a protocol or storage error, retrying may help.
#[derive(Debug)]
struct Interrupted(&'static str);

impl fmt::Display for Interrupted {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

/// Whether a session error came from a lost or unresponsive connection.
pub fn is_interruption(error: &anyhow::Error) -> bool {
    error.downcast_ref::<Interrupted>().is_some()
}

// Acknowledgements may interleave with outbound data, but never split a frame.
#[derive(Clone)]
struct Writer(Arc<Mutex<WriteHalf<Stream>>>);

impl Writer {
    async fn frame(&self, op: u8, payload: &[u8]) -> Result<()> {
        ensure!(payload.len() <= wire::MAX_PAYLOAD, "frame too large");
        let mut writer = self.0.lock().await;
        timeout(
            Duration::from_secs(60),
            wire::write(&mut *writer, op, payload),
        )
        .await
        .context(Interrupted("write timed out"))?
        .context(Interrupted("connection lost"))
    }
}

struct Reply {
    op: u8,
    body: Vec<u8>,
}

pub struct Sender {
    writer: Writer,
    responses: mpsc::Receiver<Reply>,
    suspend: CancellationToken,
}

pub struct Receiver {
    reader: BufReader<ReadHalf<Stream>>,
    writer: Writer,
    responses: mpsc::Sender<Reply>,
    body: Vec<u8>,
    peer: String,
    rename: bool,
}

#[derive(Debug, PartialEq)]
pub enum Event {
    Text(String),
    Clipboard(String),
    Receiving(Progress),
    Received(PathBuf),
    Cancelled,
}

impl Session {
    pub fn split(self) -> (Sender, Receiver) {
        let (reader, writer) = io::split(self.stream);
        let writer = Writer(Arc::new(Mutex::new(writer)));
        let (tx, rx) = mpsc::channel(1);
        (
            Sender {
                writer: writer.clone(),
                responses: rx,
                suspend: CancellationToken::new(),
            },
            Receiver {
                reader: BufReader::with_capacity(64 * 1024, reader),
                writer,
                responses: tx,
                body: Vec::new(),
                peer: self.peer,
                rename: false,
            },
        )
    }
}

/// Fill `buffer` unless the file ends first, so every frame but the last is full.
async fn fill(file: &mut File, buffer: &mut [u8]) -> Result<usize> {
    let mut filled = 0;
    while filled < buffer.len() {
        let n = file.read(&mut buffer[filled..]).await?;
        if n == 0 {
            break;
        }
        filled += n;
    }
    Ok(filled)
}

enum Ahead {
    Chunk(Vec<u8>),
    Done(blake3::Hash),
}

// Read and hash on a blocking thread while earlier chunks go over the network.
// The bounded channel caps memory; dropping the receiver stops the thread.
fn read_ahead(
    mut file: std::fs::File,
    mut hash: blake3::Hasher,
    mut left: u64,
) -> mpsc::Receiver<Result<Ahead>> {
    use std::io::Read;
    let (tx, rx) = mpsc::channel(4);
    tokio::task::spawn_blocking(move || {
        let mut step = || -> Result<Ahead> {
            if left == 0 {
                ensure!(file.read(&mut [0])? == 0, "file grew during transfer");
                return Ok(Ahead::Done(hash.finalize()));
            }
            let mut data = vec![0; left.min(wire::MAX_PAYLOAD as u64) as usize];
            let n = file.read(&mut data)?;
            ensure!(n != 0, "file shortened during transfer");
            data.truncate(n);
            hash.update(&data);
            left -= n as u64;
            Ok(Ahead::Chunk(data))
        };
        loop {
            let item = step();
            let last = !matches!(item, Ok(Ahead::Chunk(_)));
            if tx.blocking_send(item).is_err() || last {
                break;
            }
        }
    });
    rx
}

impl Sender {
    pub async fn text(&mut self, text: &str) -> Result<()> {
        self.writer.frame(wire::TEXT, text.as_bytes()).await
    }

    pub async fn clipboard(&mut self, text: &str) -> Result<()> {
        self.writer.frame(wire::CLIPBOARD, text.as_bytes()).await
    }

    /// End the session on purpose. The peer keeps any unfinished file for later.
    pub async fn close(self) -> Result<()> {
        self.writer.frame(wire::CLOSE, &[]).await
    }

    /// Triggering this token stops the current and later transfers between
    /// frames with `Outcome::Suspended`. Call `close` afterwards.
    pub fn suspend_handle(&self) -> CancellationToken {
        self.suspend.clone()
    }

    async fn response(&mut self) -> Result<Reply> {
        self.response_within(Duration::from_secs(60)).await
    }

    async fn response_within(&mut self, limit: Duration) -> Result<Reply> {
        timeout(limit, self.responses.recv())
            .await
            .context(Interrupted("peer response timed out"))?
            .context(Interrupted("peer disconnected"))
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
        // Before answering, the receiver re-reads any prefix it already holds.
        let reply = self.response_within(Duration::from_secs(300)).await?;
        let mut hash = blake3::Hasher::new();
        let mut buffer = vec![0; wire::MAX_PAYLOAD];
        let mut transferred = 0;
        match reply.op {
            wire::READY => {}
            wire::REJECT => return Ok(Outcome::AlreadyExists),
            wire::RESUME => {
                let (offset, digest) = reply.body.split_at(8);
                let offset = u64::from_be_bytes(offset.try_into()?);
                ensure!(offset > 0 && offset <= total, "invalid resume offset");
                crate::diagnostics::info(
                    "transfer",
                    format!("peer offers resume at {offset}/{total}"),
                );
                progress(Progress {
                    transferred: offset,
                    total,
                });
                while transferred < offset {
                    if let Some(outcome) = self.stopped(cancel).await? {
                        return Ok(outcome);
                    }
                    let limit = (offset - transferred).min(buffer.len() as u64) as usize;
                    let n = fill(&mut file, &mut buffer[..limit]).await?;
                    ensure!(n != 0, "file shortened during transfer");
                    hash.update(&buffer[..n]);
                    transferred += n as u64;
                }
                if hash.finalize().as_bytes() != digest {
                    // Same name and size but different content: start over.
                    crate::diagnostics::info("transfer", "resume prefix differs, restarting");
                    self.writer.frame(wire::RESTART, &[]).await?;
                    file.seek(SeekFrom::Start(0)).await?;
                    hash.reset();
                    transferred = 0;
                    progress(Progress { transferred, total });
                }
            }
            _ => bail!("invalid offer response"),
        }

        let mut chunks = read_ahead(file.into_std().await, hash, total - transferred);
        let digest = loop {
            if let Some(outcome) = self.stopped(cancel).await? {
                return Ok(outcome);
            }
            match chunks.recv().await.context("file reader stopped")?? {
                Ahead::Chunk(data) => {
                    self.writer.frame(wire::CHUNK, &data).await?;
                    transferred += data.len() as u64;
                    progress(Progress { transferred, total });
                }
                Ahead::Done(digest) => break digest,
            }
        };
        self.writer.frame(wire::FINISH, digest.as_bytes()).await?;
        ensure!(
            self.response().await?.op == wire::SAVED,
            "file not acknowledged"
        );
        Ok(Outcome::Saved)
    }

    async fn stopped(&self, cancel: &CancellationToken) -> Result<Option<Outcome>> {
        if cancel.is_cancelled() {
            self.writer.frame(wire::CANCEL, &[]).await?;
            Ok(Some(Outcome::Cancelled))
        } else if self.suspend.is_cancelled() {
            Ok(Some(Outcome::Suspended))
        } else {
            Ok(None)
        }
    }
}

impl Receiver {
    /// Give incoming files a numbered name instead of rejecting duplicates.
    pub fn rename_duplicates(&mut self) {
        self.rename = true;
    }

    /// Drive this loop continuously. On error, discard both halves of the session.
    /// An unfinished file stays in the inbox's partial directory for resuming.
    pub async fn run(mut self, inbox: &Path, mut on_event: impl FnMut(Event)) -> Result<()> {
        let mut incoming = None;
        let result = self.drive(inbox, &mut incoming, &mut on_event).await;
        if let Some(file) = incoming {
            file.park().await;
        }
        result
    }

    async fn drive(
        &mut self,
        inbox: &Path,
        incoming: &mut Option<Incoming>,
        on_event: &mut impl FnMut(Event),
    ) -> Result<()> {
        let mut resumable = false;
        loop {
            let op = match wire::read(&mut self.reader, &mut self.body).await {
                Ok(op) => op,
                Err(error) if error.is::<io::Error>() => {
                    return Err(error.context(Interrupted("connection lost")));
                }
                Err(error) => {
                    discard(incoming).await;
                    return Err(error);
                }
            };
            let may_restart = std::mem::take(&mut resumable);
            match op {
                wire::TEXT => on_event(Event::Text(std::str::from_utf8(&self.body)?.to_owned())),
                wire::CLIPBOARD => on_event(Event::Clipboard(
                    std::str::from_utf8(&self.body)?.to_owned(),
                )),
                wire::CLOSE if self.body.is_empty() => {
                    crate::diagnostics::info("session", "peer closed the session");
                    return Ok(());
                }
                wire::READY | wire::REJECT | wire::SAVED if self.body.is_empty() => {
                    resumable = may_restart;
                    self.reply(op, Vec::new())?;
                }
                wire::RESUME if self.body.len() == wire::RESUME_LEN => {
                    // Replies for the opposite direction may arrive in between.
                    resumable = may_restart;
                    self.reply(op, self.body.clone())?;
                }
                wire::OFFER if incoming.is_none() => {
                    *incoming =
                        Incoming::offer_with(inbox, &self.peer, &self.body, self.rename).await?;
                    match incoming.as_ref() {
                        Some(file) if file.progress().transferred > 0 => {
                            resumable = true;
                            self.writer
                                .frame(wire::RESUME, &file.resume_point())
                                .await?;
                            on_event(Event::Receiving(file.progress()));
                        }
                        Some(_) => self.writer.frame(wire::READY, &[]).await?,
                        None => {
                            crate::diagnostics::warn(
                                "transfer",
                                "rejected incoming file: name exists",
                            );
                            self.writer.frame(wire::REJECT, &[]).await?;
                        }
                    }
                }
                wire::RESTART if may_restart && self.body.is_empty() => {
                    let file = incoming.as_mut().context("unexpected restart")?;
                    file.restart().await?;
                    on_event(Event::Receiving(file.progress()));
                }
                wire::CHUNK => {
                    let file = incoming.as_mut().context("unexpected chunk")?;
                    match file.chunk(&self.body).await {
                        Ok(progress) => on_event(Event::Receiving(progress)),
                        Err(error) => {
                            discard(incoming).await;
                            return Err(error);
                        }
                    }
                }
                wire::FINISH => {
                    let file = incoming.take().context("unexpected finish")?;
                    let path = file.finish(&self.body).await?;
                    // Report the saved file even if the acknowledgement is lost.
                    on_event(Event::Received(path));
                    self.writer.frame(wire::SAVED, &[]).await?;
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
                    discard(incoming).await;
                    bail!("invalid frame: {op}");
                }
            }
        }
    }

    fn reply(&self, op: u8, body: Vec<u8>) -> Result<()> {
        self.responses
            .try_send(Reply { op, body })
            .context("unexpected file response")
    }
}

async fn discard(incoming: &mut Option<Incoming>) {
    if let Some(file) = incoming.take() {
        file.discard().await;
    }
}

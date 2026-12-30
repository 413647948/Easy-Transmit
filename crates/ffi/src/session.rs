use std::{
    collections::VecDeque,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use easy_transmit_core::{
    CancellationToken, Event, Identity, Outcome, Progress, Sender, Session, check_source,
    is_interruption,
};
use tokio::{
    net::{TcpListener, TcpStream},
    runtime::Builder,
    sync::mpsc,
    time::timeout,
};

use crate::{TransferError, decode_peer};

#[derive(Debug, uniffi::Record)]
pub struct TransferEvent {
    pub kind: String,
    pub value: String,
    pub transferred: u64,
    pub total: u64,
}

impl TransferEvent {
    pub(crate) fn new(kind: &str, value: impl Into<String>) -> Self {
        Self {
            kind: kind.into(),
            value: value.into(),
            transferred: 0,
            total: 0,
        }
    }
}

enum Command {
    Text(String),
    File(String, CancellationToken),
}

// One short-lived runtime per active connection. Neither the network task nor
// the command queue owns the UniFFI handle, so dropping it cancels pending I/O.
#[derive(uniffi::Object)]
pub struct TransferSession {
    commands: mpsc::Sender<Command>,
    state: Arc<State>,
}

#[derive(Default)]
struct State {
    events: Mutex<VecDeque<TransferEvent>>,
    connected: AtomicBool,
    current_file: Mutex<Option<CancellationToken>>,
    stop: CancellationToken,
}

impl State {
    fn emit(&self, event: TransferEvent) {
        let mut events = self.events.lock().unwrap();
        // Bound memory even if the native view stops consuming events.
        if events.len() < 128 || matches!(event.kind.as_str(), "closed" | "error") {
            events.push_back(event);
        } else if !self.stop.is_cancelled() {
            events.push_back(TransferEvent::new("error", "消息积压，请重新连接"));
            self.stop.cancel();
        }
    }

    fn progress(&self, kind: &'static str, path: &str) -> impl FnMut(Progress) {
        let mut last = None;
        move |p| {
            if last.is_none_or(|t: Instant| t.elapsed() >= Duration::from_millis(150))
                || p.transferred == p.total
            {
                self.emit(TransferEvent {
                    kind: kind.into(),
                    value: path.into(),
                    transferred: p.transferred,
                    total: p.total,
                });
                last = Some(Instant::now());
            }
        }
    }
}

#[uniffi::export]
impl TransferSession {
    #[uniffi::constructor]
    pub fn new(
        identity_dir: String,
        peer_certificate: String,
        inbox: String,
        address: String,
        listen: bool,
    ) -> Result<Arc<Self>, TransferError> {
        let address: SocketAddr = address
            .trim()
            .parse()
            .map_err(|_| TransferError::new("请使用 IP:端口"))?;
        let peer = decode_peer(&peer_certificate)?;
        let state = Arc::new(State::default());
        let (commands, rx) = mpsc::channel(16);
        let handle = Arc::new(Self {
            commands,
            state: state.clone(),
        });
        std::thread::Builder::new()
            .name("easy-transmit".into())
            .spawn(move || {
                let run = async {
                    let identity = Identity::load(Path::new(&identity_dir))?;
                    let session = tokio::select! {
                        _ = state.stop.cancelled() => return Ok(""),
                        result = establish(&state, identity, peer, address, listen) => result?,
                    };
                    match exchange(&state, session, PathBuf::from(inbox), rx).await {
                        Ok(()) => Ok(""),
                        Err(_) if state.stop.is_cancelled() => Ok(""),
                        // The `closed` reason tells the app that retrying makes sense.
                        Err(error) if is_interruption(&error) => Ok("interrupted"),
                        Err(error) => Err(error),
                    }
                };
                let result = Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(anyhow::Error::from)
                    .and_then(|runtime| runtime.block_on(run));
                state.connected.store(false, Ordering::Release);
                let reason = result.unwrap_or_else(|error| {
                    state.emit(TransferEvent::new("error", format!("{error:#}")));
                    ""
                });
                state.emit(TransferEvent::new("closed", reason));
            })
            .map_err(TransferError::new)?;
        Ok(handle)
    }

    pub fn next_event(&self) -> Option<TransferEvent> {
        self.state.events.lock().unwrap().pop_front()
    }

    pub fn send_text(&self, text: String) -> Result<(), TransferError> {
        if text.len() > 256 * 1024 {
            return Err(TransferError::new("消息不能超过 256 KiB"));
        }
        self.enqueue(Command::Text(text))
    }

    pub fn send_file(&self, path: String) -> Result<(), TransferError> {
        let mut current = self.state.current_file.lock().unwrap();
        if current.is_some() {
            return Err(TransferError::new("当前文件尚未发送完成"));
        }
        let token = CancellationToken::new();
        self.enqueue(Command::File(path, token.clone()))?;
        *current = Some(token);
        Ok(())
    }

    pub fn cancel_file(&self) {
        if let Some(token) = self.state.current_file.lock().unwrap().as_ref() {
            token.cancel();
        }
    }

    pub fn disconnect(&self) {
        // An in-flight file is suspended, leaving a resume point on the peer.
        // cancel_file() remains the explicit way to abandon the current transfer.
        self.state.stop.cancel();
    }
}

impl TransferSession {
    fn enqueue(&self, command: Command) -> Result<(), TransferError> {
        if !self.state.connected.load(Ordering::Acquire) || self.state.stop.is_cancelled() {
            return Err(TransferError::new("设备未连接"));
        }
        self.commands
            .try_send(command)
            .map_err(|_| TransferError::new("发送队列不可用"))
    }
}

impl Drop for TransferSession {
    fn drop(&mut self) {
        self.disconnect();
    }
}

async fn establish(
    state: &State,
    identity: Identity,
    peer: Vec<u8>,
    address: SocketAddr,
    listen: bool,
) -> Result<Session> {
    let (session, remote) = if listen {
        let listener = TcpListener::bind(address).await.context("无法监听此地址")?;
        state.emit(TransferEvent::new(
            "listening",
            listener.local_addr()?.to_string(),
        ));
        loop {
            let (socket, remote) = listener.accept().await?;
            // Do not let an unpaired connection terminate the listener.
            if let Ok(session) = identity.accept(socket, &peer).await {
                break (session, remote);
            }
        }
    } else {
        let socket = timeout(Duration::from_secs(10), TcpStream::connect(address))
            .await
            .context("连接超时")?
            .context("无法连接对方设备")?;
        (
            identity
                .connect(socket, &peer)
                .await
                .context("认证失败，请核对双方配对码")?,
            address,
        )
    };
    state.connected.store(true, Ordering::Release);
    state.emit(TransferEvent::new("connected", remote.to_string()));
    Ok(session)
}

async fn exchange(
    state: &State,
    session: Session,
    inbox: PathBuf,
    commands: mpsc::Receiver<Command>,
) -> Result<()> {
    let (sender, receiver) = session.split();
    let mut progress = state.progress("receiving", "");
    let receive = receiver.run(&inbox, |event| match event {
        Event::Text(text) => state.emit(TransferEvent::new("text", text)),
        Event::Receiving(p) => progress(p),
        Event::Received(path) => state.emit(TransferEvent::new("received", path.to_string_lossy())),
        Event::Cancelled => state.emit(TransferEvent::new("peer_cancelled", "")),
    });
    tokio::pin!(receive);
    tokio::select! {
        biased;
        result = &mut receive => result,
        result = send(state, sender, commands) => match result {
            // A failed write hides why the peer went away; prefer the reader's reason.
            Err(error) if is_interruption(&error) => {
                match timeout(Duration::from_secs(1), &mut receive).await {
                    Ok(reason) => reason,
                    Err(_) => Err(error),
                }
            }
            result => result,
        },
        // A non-responsive peer must not keep the worker alive after disconnect.
        _ = async {
            state.stop.cancelled().await;
            tokio::time::sleep(Duration::from_secs(2)).await;
        } => Ok(()),
    }
}

async fn send(
    state: &State,
    mut sender: Sender,
    mut commands: mpsc::Receiver<Command>,
) -> Result<()> {
    loop {
        let command = tokio::select! {
            biased;
            _ = state.stop.cancelled() => break,
            command = commands.recv() => match command { Some(cmd) => cmd, None => break },
        };
        match command {
            Command::Text(text) => {
                sender.text(&text).await?;
                state.emit(TransferEvent::new("sent_text", text));
            }
            Command::File(path, cancel) => {
                let source = Path::new(&path);
                // A missing or unusable source only fails this file.
                let kind = if check_source(source).is_err() {
                    "failed"
                } else {
                    let suspend = sender.suspend_handle();
                    let transfer = sender.file(source, &cancel, state.progress("sending", &path));
                    tokio::pin!(transfer);
                    let outcome = tokio::select! {
                        outcome = &mut transfer => outcome?,
                        _ = state.stop.cancelled() => {
                            suspend.cancel();
                            transfer.await?
                        }
                    };
                    match outcome {
                        Outcome::Saved => "sent",
                        Outcome::Cancelled => "cancelled",
                        Outcome::AlreadyExists => "rejected",
                        Outcome::Suspended => break,
                    }
                };
                state.current_file.lock().unwrap().take();
                state.emit(TransferEvent::new(kind, path));
            }
        }
    }
    sender.close().await
}

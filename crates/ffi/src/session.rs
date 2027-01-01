use std::{
    collections::VecDeque,
    net::{SocketAddr, SocketAddrV4},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use easy_transmit_core::{
    CancellationToken, Event, Identity, Network, Outcome, Progress, Search, Sender, Session,
    check_source, diagnostics as log, find, is_interruption, respond,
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

static RENAME_DUPLICATES: AtomicBool = AtomicBool::new(false);

/// For apps that move received files out of the inbox: accept a file whose
/// name is still taken there and store it under a numbered name.
#[uniffi::export]
pub fn rename_duplicate_files(enabled: bool) {
    RENAME_DUPLICATES.store(enabled, Ordering::Relaxed);
}

enum Command {
    Text(String),
    Clipboard(String),
    File(String, CancellationToken),
}

// One short-lived runtime per active connection. Neither the network task nor
// the command queue owns the UniFFI handle, so dropping it cancels pending I/O.
#[derive(uniffi::Object)]
pub struct TransferSession {
    commands: mpsc::Sender<Command>,
    state: Arc<State>,
    peer: String,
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
        let route = if listen {
            Route::Listen(address)
        } else {
            Route::Dial(address)
        };
        Self::start(identity_dir, peer_certificate, inbox, route)
    }

    /// Find the paired listener on the given local networks (`IP/prefix`) and
    /// connect to it. `sweep` lists the networks that may also be scanned.
    /// When nothing answers, `closed` carries `not_found`.
    #[uniffi::constructor]
    pub fn discover(
        identity_dir: String,
        peer_certificate: String,
        inbox: String,
        known: Vec<String>,
        networks: Vec<String>,
        sweep: Vec<String>,
    ) -> Result<Arc<Self>, TransferError> {
        let parse = |list: Vec<String>| -> Vec<Network> {
            list.iter().filter_map(|n| n.parse().ok()).collect()
        };
        let search = Search {
            known: known
                .iter()
                .filter_map(|a| a.trim().parse::<SocketAddrV4>().ok())
                .filter(|a| a.port() != 0 && (a.ip().is_private() || a.ip().is_link_local()))
                .collect(),
            networks: parse(networks),
            sweep: parse(sweep),
        };
        Self::start(identity_dir, peer_certificate, inbox, Route::Find(search))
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

    pub fn send_clipboard(&self, text: String) -> Result<(), TransferError> {
        if text.len() > 256 * 1024 {
            return Err(TransferError::new("剪切板内容不能超过 256 KiB"));
        }
        self.enqueue(Command::Clipboard(text))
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
        if self.state.connected.load(Ordering::Acquire) && !self.state.stop.is_cancelled() {
            log::info("session", "disconnect requested");
        }
        // An in-flight file is suspended, leaving a resume point on the peer.
        // cancel_file() remains the explicit way to abandon the current transfer.
        self.state.stop.cancel();
    }

    /// Fingerprint of the device on this session.
    pub fn peer(&self) -> String {
        self.peer.clone()
    }
}

enum Route {
    Listen(SocketAddr),
    Dial(SocketAddr),
    Find(Search),
}

impl TransferSession {
    fn start(
        identity_dir: String,
        peer_certificate: String,
        inbox: String,
        route: Route,
    ) -> Result<Arc<Self>, TransferError> {
        let peer = decode_peer(&peer_certificate)?;
        let state = Arc::new(State::default());
        let (commands, rx) = mpsc::channel(16);
        let handle = Arc::new(Self {
            commands,
            state: state.clone(),
            peer: easy_transmit_core::certificate_fingerprint(&peer),
        });
        std::thread::Builder::new()
            .name("easy-transmit".into())
            .spawn(move || {
                let run = async {
                    let identity = Identity::load(Path::new(&identity_dir))?;
                    let established = tokio::select! {
                        _ = state.stop.cancelled() => {
                            log::info("session", "cancelled before connecting");
                            return Ok("");
                        }
                        result = establish(&state, &identity, &peer, route) => result?,
                    };
                    let Some((session, listener)) = established else {
                        return Ok("not_found");
                    };
                    let started = Instant::now();
                    // The paired peer only dials again once it has given up on
                    // this session, so a new connection means this one is stale.
                    let replaced = async {
                        match &listener {
                            Some(listener) => accept(listener, &identity, &peer).await,
                            None => std::future::pending().await,
                        }
                    };
                    let result = tokio::select! {
                        biased;
                        result = exchange(&state, session, PathBuf::from(inbox), rx) => Some(result),
                        Ok(_) = replaced => None,
                    };
                    let lasted = started.elapsed().as_secs();
                    match result {
                        None => {
                            log::warn("session", format!("peer reconnected after {lasted}s, dropping stale session"));
                            Ok("interrupted")
                        }
                        Some(Ok(())) => {
                            log::info("session", format!("closed after {lasted}s"));
                            Ok("")
                        }
                        Some(Err(error)) if state.stop.is_cancelled() => {
                            log::info("session", format!("closed locally after {lasted}s: {error:#}"));
                            Ok("")
                        }
                        // The `closed` reason tells the app that retrying makes sense.
                        Some(Err(error)) if is_interruption(&error) => {
                            log::warn("session", format!("interrupted after {lasted}s: {error:#}"));
                            Ok("interrupted")
                        }
                        Some(Err(error)) => Err(error),
                    }
                };
                let result = Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(anyhow::Error::from)
                    .and_then(|runtime| runtime.block_on(run));
                state.connected.store(false, Ordering::Release);
                let reason = result.unwrap_or_else(|error| {
                    log::warn("session", format!("failed: {error:#}"));
                    state.emit(TransferEvent::new("error", format!("{error:#}")));
                    ""
                });
                state.emit(TransferEvent::new("closed", reason));
            })
            .map_err(TransferError::new)?;
        Ok(handle)
    }

    /// Run an already authenticated session. The hub keeps the listener.
    pub(crate) fn adopt(session: Session, inbox: String, remote: SocketAddr) -> Arc<Self> {
        let state = Arc::new(State::default());
        let (commands, rx) = mpsc::channel(16);
        let handle = Arc::new(Self {
            commands,
            state: state.clone(),
            peer: session.peer_fingerprint().to_owned(),
        });
        std::thread::Builder::new()
            .name("easy-transmit".into())
            .spawn(move || {
                state.connected.store(true, Ordering::Release);
                log::info("session", format!("connected to {remote}"));
                state.emit(TransferEvent::new("connected", remote.to_string()));
                let result = Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(anyhow::Error::from)
                    .and_then(|runtime| {
                        runtime.block_on(exchange(&state, session, PathBuf::from(inbox), rx))
                    });
                state.connected.store(false, Ordering::Release);
                let reason = match result {
                    Ok(()) => {
                        log::info("session", "closed");
                        ""
                    }
                    Err(_) if state.stop.is_cancelled() => {
                        log::info("session", "closed locally");
                        ""
                    }
                    Err(error) if is_interruption(&error) => {
                        log::warn("session", format!("interrupted: {error:#}"));
                        "interrupted"
                    }
                    Err(error) => {
                        log::warn("session", format!("failed: {error:#}"));
                        state.emit(TransferEvent::new("error", format!("{error:#}")));
                        ""
                    }
                };
                state.emit(TransferEvent::new("closed", reason));
            })
            .expect("session thread");
        handle
    }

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

// A listener that was just cancelled may hold the port for a moment longer.
pub(crate) async fn bind(address: SocketAddr) -> Result<TcpListener> {
    let mut attempts = 0;
    loop {
        match TcpListener::bind(address).await {
            Err(error) if error.kind() == std::io::ErrorKind::AddrInUse && attempts < 10 => {
                attempts += 1;
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
            result => return result.context("无法监听此地址"),
        }
    }
}

async fn establish(
    state: &State,
    identity: &Identity,
    peer: &[u8],
    route: Route,
) -> Result<Option<(Session, Option<TcpListener>)>> {
    let mut kept = None;
    let (session, remote) = match route {
        Route::Listen(address) => {
            let listener = bind(address).await?;
            let bound = listener.local_addr()?;
            log::info("session", format!("listening on {bound}"));
            state.emit(TransferEvent::new("listening", bound.to_string()));
            let fingerprint = identity.fingerprint();
            let discoverable = bound.is_ipv4() && !bound.ip().is_loopback();
            let answering = async {
                if discoverable {
                    let _ = respond(&fingerprint, bound.port()).await;
                }
                std::future::pending::<()>().await
            };
            let accepted = tokio::select! {
                accepted = accept(&listener, identity, peer) => accepted?,
                _ = answering => unreachable!(),
            };
            kept = Some(listener);
            accepted
        }
        Route::Dial(address) => {
            log::info("session", format!("dialing {address}"));
            let socket = timeout(Duration::from_secs(10), TcpStream::connect(address))
                .await
                .context("连接超时")?
                .context("无法连接对方设备")?;
            (
                identity
                    .connect(socket, peer)
                    .await
                    .context("认证失败，请确认两端已互相配对")?,
                address,
            )
        }
        Route::Find(search) => match find(identity, peer, &search).await {
            Some((session, remote)) => (session, remote.into()),
            None => return Ok(None),
        },
    };
    state.connected.store(true, Ordering::Release);
    log::info("session", format!("connected to {remote}"));
    state.emit(TransferEvent::new("connected", remote.to_string()));
    Ok(Some((session, kept)))
}

async fn accept(
    listener: &TcpListener,
    identity: &Identity,
    peer: &[u8],
) -> Result<(Session, SocketAddr)> {
    loop {
        let (socket, remote) = listener.accept().await?;
        // Do not let an unpaired connection terminate the listener.
        match identity.accept(socket, peer).await {
            Ok(session) => return Ok((session, remote)),
            Err(error) => log::warn("session", format!("rejected {remote}: {error:#}")),
        }
    }
}

async fn exchange(
    state: &State,
    session: Session,
    inbox: PathBuf,
    commands: mpsc::Receiver<Command>,
) -> Result<()> {
    let (sender, mut receiver) = session.split();
    if RENAME_DUPLICATES.load(Ordering::Relaxed) {
        receiver.rename_duplicates();
    }
    let mut progress = state.progress("receiving", "");
    let mut receiving: Option<(Instant, u64)> = None;
    let receive = receiver.run(&inbox, |event| match event {
        Event::Text(text) => {
            log::info("transfer", format!("received text ({} bytes)", text.len()));
            state.emit(TransferEvent::new("text", text));
        }
        Event::Clipboard(text) => {
            log::info(
                "transfer",
                format!("received clipboard ({} bytes)", text.len()),
            );
            state.emit(TransferEvent::new("clipboard", text));
        }
        Event::Receiving(p) => {
            if receiving.is_none() {
                receiving = Some((Instant::now(), p.total));
                log::info("transfer", format!("receiving {} bytes", p.total));
            }
            progress(p);
        }
        Event::Received(path) => {
            let (started, total) = receiving.take().unwrap_or((Instant::now(), 0));
            log::info(
                "transfer",
                format!(
                    "received {} ({total} bytes) in {} ms",
                    log::kind(&path),
                    started.elapsed().as_millis()
                ),
            );
            state.emit(TransferEvent::new("received", path.to_string_lossy()));
        }
        Event::Cancelled => {
            receiving = None;
            log::info("transfer", "peer cancelled incoming file");
            state.emit(TransferEvent::new("peer_cancelled", ""));
        }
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
                log::info("transfer", format!("sent text ({} bytes)", text.len()));
                state.emit(TransferEvent::new("sent_text", text));
            }
            Command::Clipboard(text) => {
                sender.clipboard(&text).await?;
                log::info("transfer", format!("sent clipboard ({} bytes)", text.len()));
            }
            Command::File(path, cancel) => {
                let source = Path::new(&path);
                // A missing or unusable source only fails this file.
                let what = log::kind(source);
                let started = Instant::now();
                let kind = if let Err(error) = check_source(source) {
                    log::warn("transfer", format!("cannot send {what}: {error:#}"));
                    "failed"
                } else {
                    let size = std::fs::metadata(source).map_or(0, |m| m.len());
                    log::info("transfer", format!("sending {what} ({size} bytes)"));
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
                    log::info(
                        "transfer",
                        format!(
                            "{what}: {outcome:?} after {} ms",
                            started.elapsed().as_millis()
                        ),
                    );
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

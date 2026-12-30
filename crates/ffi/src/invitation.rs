use std::{
    net::{Ipv4Addr, SocketAddrV4},
    path::Path,
    sync::{Arc, Mutex, mpsc},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use base64::prelude::*;
use easy_transmit_core::{CancellationToken, Identity, diagnostics as log};
use tokio::{
    net::{TcpListener, TcpStream},
    runtime::Builder,
    sync::oneshot,
    time::timeout,
};

use crate::{TransferError, TransferEvent, decode_peer};

const LIFETIME: Duration = Duration::from_secs(120);
const PREFIX: &str = "ET1";

#[derive(uniffi::Record)]
pub struct PairingInfo {
    pub address: String,
    pub certificate: String,
}

// Keep the invitation secret out of the UI's device record and diagnostic events.
struct Invitation {
    info: PairingInfo,
    endpoint: SocketAddrV4,
    token: [u8; 32],
}

fn local_ip(host: &str) -> Result<Ipv4Addr> {
    let ip: Ipv4Addr = host.parse()?;
    ensure!(
        ip.is_private() || ip.is_link_local() || ip.is_loopback(),
        "需要局域网 IPv4 地址"
    );
    Ok(ip)
}

impl Invitation {
    fn parse(text: &str) -> Result<Self> {
        ensure!(text.len() <= 4096, "二维码内容过长");
        let mut fields = text.split('|');
        ensure!(fields.next() == Some(PREFIX), "非 Easy-Transmit 邀请");
        let ip = local_ip(fields.next().context("缺少地址")?)?;
        let pair_port: u16 = fields.next().context("缺少配对端口")?.parse()?;
        let port: u16 = fields.next().context("缺少传输端口")?.parse()?;
        ensure!(pair_port != 0 && port != 0, "端口无效");
        let token = BASE64_URL_SAFE_NO_PAD
            .decode(fields.next().context("缺少邀请码")?)?
            .try_into()
            .map_err(|_| anyhow::anyhow!("邀请码长度错误"))?;
        let certificate = fields.next().context("缺少证书")?;
        decode_peer(certificate)?;
        ensure!(fields.next().is_none(), "额外字段");
        Ok(Self {
            info: PairingInfo {
                address: SocketAddrV4::new(ip, port).to_string(),
                certificate: certificate.into(),
            },
            endpoint: SocketAddrV4::new(ip, pair_port),
            token,
        })
    }
}

#[uniffi::export]
pub fn parse_invitation(invitation: String) -> Result<PairingInfo, TransferError> {
    Invitation::parse(&invitation)
        .map(|v| v.info)
        .map_err(|_| TransferError::new("请扫描 Easy-Transmit 的局域网配对二维码"))
}

// Each pairing emits at most one listening, request, result and closed event.
struct Attempt {
    events: Mutex<mpsc::Receiver<TransferEvent>>,
    stop: CancellationToken,
}

impl Attempt {
    fn start<F: Future<Output = Result<()>> + Send + 'static>(
        work: impl FnOnce(mpsc::Sender<TransferEvent>) -> F,
    ) -> Result<Self, TransferError> {
        Self::with_deadline(LIFETIME, work)
    }

    fn with_deadline<F: Future<Output = Result<()>> + Send + 'static>(
        lifetime: Duration,
        work: impl FnOnce(mpsc::Sender<TransferEvent>) -> F,
    ) -> Result<Self, TransferError> {
        let (tx, rx) = mpsc::channel();
        let stop = CancellationToken::new();
        let cancel = stop.clone();
        let task = work(tx.clone());
        std::thread::Builder::new()
            .name("easy-pair".into())
            .spawn(move || {
                let run = async {
                    tokio::select! {
                        biased;
                        _ = cancel.cancelled() => Ok(()),
                        result = timeout(lifetime, task) => result.context("配对已超时，请生成新二维码")?,
                    }
                };
                let result = Builder::new_current_thread().enable_all().build()
                    .map_err(anyhow::Error::from).and_then(|rt| rt.block_on(run));
                cancel.cancel();
                if let Err(err) = result {
                    log::warn("pairing", format!("failed: {err:#}"));
                    let _ = tx.send(TransferEvent::new("error", format!("{err:#}")));
                }
                let _ = tx.send(TransferEvent::new("closed", ""));
            }).map_err(TransferError::new)?;
        Ok(Self {
            events: Mutex::new(rx),
            stop,
        })
    }

    fn next(&self) -> Option<TransferEvent> {
        self.events.lock().unwrap().try_recv().ok()
    }
}

impl Drop for Attempt {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}

#[test]
fn expired_attempt_ends_without_approval() {
    let attempt =
        Attempt::with_deadline(Duration::from_millis(10), |_| std::future::pending()).unwrap();
    let events = attempt.events.lock().unwrap();
    let result = events.recv_timeout(Duration::from_secs(3)).unwrap();
    assert_eq!(result.kind, "error");
    assert!(result.value.contains("超时"));
    assert_eq!(
        events.recv_timeout(Duration::from_secs(3)).unwrap().kind,
        "closed"
    );
    assert!(attempt.stop.is_cancelled());
}

struct Code {
    port: u16,
    certificate: String,
    token: [u8; 32],
}

#[derive(uniffi::Object)]
pub struct PairingHost {
    attempt: Attempt,
    code: Arc<Mutex<Option<Code>>>,
    decision: Arc<Mutex<Option<oneshot::Sender<bool>>>>,
    name: Arc<Mutex<String>>,
}

#[uniffi::export]
impl PairingHost {
    #[uniffi::constructor]
    pub fn new(identity_dir: String, address: String) -> Result<Arc<Self>, TransferError> {
        let addr: SocketAddrV4 = address
            .parse()
            .map_err(|_| TransferError::new("监听地址无效"))?;
        let mut token = [0u8; 32];
        getrandom::fill(&mut token).map_err(TransferError::new)?;
        let code = Arc::new(Mutex::new(None));
        let decision = Arc::new(Mutex::new(None));
        let active = code.clone();
        let answer = decision.clone();
        let name = Arc::new(Mutex::new(String::new()));
        let reported = name.clone();
        let attempt = Attempt::start(|tx| async move {
            let identity = Identity::load(Path::new(&identity_dir))?;
            let listener = TcpListener::bind(addr).await.context("无法启动扫码配对")?;
            let bound = listener.local_addr()?;
            *active.lock().unwrap() = Some(Code {
                port: bound.port(),
                certificate: BASE64_STANDARD.encode(identity.public_certificate()),
                token,
            });
            log::info("pairing", format!("hosting on {bound}"));
            tx.send(TransferEvent::new("listening", bound.to_string()))?;
            let pending = loop {
                let (socket, remote) = listener.accept().await?;
                match timeout(
                    Duration::from_secs(5),
                    identity.receive_proposal(socket, &token),
                )
                .await
                {
                    Ok(Ok(pending)) => {
                        log::info("pairing", format!("request from {remote}"));
                        break pending;
                    }
                    Ok(Err(error)) => log::warn("pairing", format!("rejected {remote}: {error:#}")),
                    Err(_) => log::warn("pairing", format!("request from {remote} timed out")),
                }
            };
            *reported.lock().unwrap() = pending.name.clone();
            // Consume the invitation before displaying a decision. No second
            // connection may replace the candidate that the user is reviewing.
            drop(listener);
            active.lock().unwrap().take();
            let certificate = BASE64_STANDARD.encode(&pending.certificate);
            let (allow, wait) = oneshot::channel();
            *answer.lock().unwrap() = Some(allow);
            tx.send(TransferEvent::new("request", &certificate))?;
            let approved = wait.await?;
            log::info("pairing", format!("approved={approved}"));
            pending.respond(approved).await?;
            if approved {
                tx.send(TransferEvent::new("paired", certificate))?;
            }
            Ok(())
        })?;
        Ok(Arc::new(Self {
            attempt,
            code,
            decision,
            name,
        }))
    }

    /// The name the requesting device gave itself. Available after `request`.
    pub fn peer_name(&self) -> String {
        self.name.lock().unwrap().clone()
    }

    pub fn invitation(&self, host: String, transfer_port: u16) -> Result<String, TransferError> {
        let ip = local_ip(&host).map_err(TransferError::new)?;
        if transfer_port == 0 || self.attempt.stop.is_cancelled() {
            return Err(TransferError::new("端口无效或邀请已过期"));
        }
        let active = self.code.lock().unwrap();
        let code = active
            .as_ref()
            .ok_or_else(|| TransferError::new("邀请不可用"))?;
        Ok(format!(
            "{PREFIX}|{ip}|{}|{transfer_port}|{}|{}",
            code.port,
            BASE64_URL_SAFE_NO_PAD.encode(code.token),
            code.certificate
        ))
    }

    pub fn respond(&self, allow: bool) {
        if let Some(decision) = self.decision.lock().unwrap().take() {
            let _ = decision.send(allow);
        }
    }

    pub fn next_event(&self) -> Option<TransferEvent> {
        self.attempt.next()
    }

    pub fn cancel(&self) {
        self.attempt.stop.cancel();
    }
}

#[derive(uniffi::Object)]
pub struct PairingClient {
    attempt: Attempt,
}

#[uniffi::export]
impl PairingClient {
    #[uniffi::constructor]
    pub fn new(identity_dir: String, invitation: String) -> Result<Arc<Self>, TransferError> {
        Self::with_name(identity_dir, invitation, String::new())
    }

    /// `name` is shown to the person approving the request.
    #[uniffi::constructor]
    pub fn with_name(
        identity_dir: String,
        invitation: String,
        name: String,
    ) -> Result<Arc<Self>, TransferError> {
        let invite =
            Invitation::parse(&invitation).map_err(|_| TransferError::new("配对邀请无效"))?;
        let mac = decode_peer(&invite.info.certificate)?;
        let attempt = Attempt::start(|tx| async move {
            let identity = Identity::load(Path::new(&identity_dir))?;
            ensure!(identity.public_certificate() != mac, "不能与自身配对");
            log::info("pairing", format!("requesting {}", invite.endpoint));
            let socket = timeout(Duration::from_secs(10), TcpStream::connect(invite.endpoint))
                .await
                .context("连接超时")?
                .context("无法连接配对端口，请刷新二维码")?;
            identity
                .propose_pair(socket, &mac, &invite.token, &name)
                .await?;
            log::info("pairing", "paired");
            tx.send(TransferEvent::new("paired", invite.info.certificate))?;
            Ok(())
        })?;
        Ok(Arc::new(Self { attempt }))
    }

    pub fn next_event(&self) -> Option<TransferEvent> {
        self.attempt.next()
    }

    pub fn cancel(&self) {
        self.attempt.stop.cancel();
    }
}

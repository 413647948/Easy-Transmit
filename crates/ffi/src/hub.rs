use std::{
    collections::VecDeque,
    net::SocketAddr,
    sync::{Arc, Mutex},
};

use anyhow::Result;
use easy_transmit_core::{CancellationToken, Identity, diagnostics as log, respond};
use tokio::runtime::Builder;

use crate::{TransferError, TransferEvent, TransferSession, session::bind};

/// Listens once and accepts every trusted device at the same time.
#[derive(uniffi::Object)]
pub struct TransferHub {
    peers: Arc<Mutex<Vec<Vec<u8>>>>,
    incoming: Mutex<VecDeque<Arc<TransferSession>>>,
    events: Mutex<VecDeque<TransferEvent>>,
    stop: CancellationToken,
}

#[uniffi::export]
impl TransferHub {
    #[uniffi::constructor]
    pub fn new(
        identity_dir: String,
        inbox: String,
        address: String,
    ) -> Result<Arc<Self>, TransferError> {
        let address: SocketAddr = address
            .trim()
            .parse()
            .map_err(|_| TransferError::new("请使用 IP:端口"))?;
        let hub = Arc::new(Self {
            peers: Arc::new(Mutex::new(Vec::new())),
            incoming: Mutex::new(VecDeque::new()),
            events: Mutex::new(VecDeque::new()),
            stop: CancellationToken::new(),
        });
        let worker = hub.clone();
        std::thread::Builder::new()
            .name("easy-transmit-hub".into())
            .spawn(move || {
                let result = Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(anyhow::Error::from)
                    .and_then(|runtime| runtime.block_on(worker.run(identity_dir, inbox, address)));
                if let Err(error) = result {
                    log::warn("session", format!("listener stopped: {error:#}"));
                    worker.emit(TransferEvent::new("error", format!("{error:#}")));
                }
                worker.emit(TransferEvent::new("closed", ""));
            })
            .map_err(TransferError::new)?;
        Ok(hub)
    }

    pub fn set_peers(&self, certificates: Vec<String>) -> Result<(), TransferError> {
        let mut peers = Vec::new();
        for certificate in certificates {
            peers.push(crate::decode_peer(&certificate)?);
        }
        *self.peers.lock().unwrap() = peers;
        Ok(())
    }

    pub fn poll_session(&self) -> Option<Arc<TransferSession>> {
        self.incoming.lock().unwrap().pop_front()
    }

    pub fn next_event(&self) -> Option<TransferEvent> {
        self.events.lock().unwrap().pop_front()
    }

    pub fn disconnect(&self) {
        self.stop.cancel();
    }
}

impl TransferHub {
    fn emit(&self, event: TransferEvent) {
        self.events.lock().unwrap().push_back(event);
    }

    async fn run(&self, identity_dir: String, inbox: String, address: SocketAddr) -> Result<()> {
        let identity = Identity::load(std::path::Path::new(&identity_dir))?;
        let listener = bind(address).await?;
        let bound = listener.local_addr()?;
        log::info("session", format!("listening on {bound}"));
        self.emit(TransferEvent::new("listening", bound.to_string()));
        let fingerprint = identity.fingerprint();
        let discoverable = bound.is_ipv4() && !bound.ip().is_loopback();
        let answering = async {
            if discoverable {
                let _ = respond(&fingerprint, bound.port()).await;
            }
            std::future::pending::<()>().await
        };
        tokio::pin!(answering);
        loop {
            tokio::select! {
                biased;
                _ = self.stop.cancelled() => return Ok(()),
                _ = &mut answering => unreachable!(),
                accepted = listener.accept() => {
                    let (socket, remote) = accepted?;
                    let peers = self.peers.lock().unwrap().clone();
                    match identity.accept_any(socket, &peers).await {
                        Ok(session) => {
                            log::info("session", format!("accepted {remote}"));
                            self.incoming
                                .lock()
                                .unwrap()
                                .push_back(TransferSession::adopt(session, inbox.clone(), remote));
                        }
                        Err(error) => log::warn("session", format!("rejected {remote}: {error:#}")),
                    }
                }
            }
        }
    }
}

impl Drop for TransferHub {
    fn drop(&mut self) {
        self.disconnect();
    }
}

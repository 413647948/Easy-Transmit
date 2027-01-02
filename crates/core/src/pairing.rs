use std::{fs, io::Write, path::Path, sync::Arc, time::Duration};

use anyhow::{Context, Result, ensure};
use subtle::ConstantTimeEq;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    time::timeout,
};
use tokio_rustls::{
    TlsAcceptor, TlsConnector, TlsStream,
    rustls::{
        ClientConfig, RootCertStore, ServerConfig,
        crypto::aws_lc_rs,
        pki_types::{CertificateDer, PrivatePkcs8KeyDer},
        server::WebPkiClientVerifier,
        version::TLS13,
    },
};

use crate::{PROTOCOL_VERSION, certificate_fingerprint};

const DNS_NAME: &str = "easy-transmit.invalid";
const ALPN: &[u8] = b"easy-transmit";
const PAIR_ALPN: &[u8] = b"easy-transmit-pair/1";
/// Adds the proposing device's display name after its certificate.
const NAMED_PAIR_ALPN: &[u8] = b"easy-transmit-pair/2";
const MAX_NAME: usize = 64;
const MAX_CERT: usize = 3072;

pub struct Identity {
    certificate: CertificateDer<'static>,
    key: PrivatePkcs8KeyDer<'static>,
}

pub struct Session {
    pub(crate) stream: TlsStream<TcpStream>,
    pub(crate) peer: String,
}

impl Session {
    pub fn peer_fingerprint(&self) -> &str {
        &self.peer
    }
}

/// A certificate proposal is not a transfer session. Only the normal, mutually
/// authenticated transport can read or write user data.
pub struct PendingPair {
    stream: tokio_rustls::server::TlsStream<TcpStream>,
    pub certificate: Vec<u8>,
    /// Self-reported and unverified. Empty for older peers.
    pub name: String,
}

impl PendingPair {
    pub async fn respond(mut self, allow: bool) -> Result<()> {
        self.stream.write_u8(u8::from(allow)).await?;
        self.stream.flush().await?;
        if allow {
            ensure!(self.stream.read_u8().await? == 1, "配对未确认");
        }
        Ok(())
    }
}

impl Identity {
    /// Create a fresh directory. Never replace an existing pairing.
    pub fn create(dir: &Path) -> Result<Self> {
        let generated = rcgen::generate_simple_self_signed(vec![DNS_NAME.to_owned()])?;
        fs::create_dir(dir).context("create a new identity directory")?;
        let mut key = fs::OpenOptions::new();
        key.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            key.mode(0o600);
        }
        key.open(dir.join("identity.key"))?
            .write_all(&generated.signing_key.serialize_der())?;
        fs::File::create_new(dir.join("public.der"))?.write_all(generated.cert.der())?;
        Self::load(dir)
    }

    pub fn load(dir: &Path) -> Result<Self> {
        Ok(Self {
            certificate: fs::read(dir.join("public.der"))?.into(),
            key: fs::read(dir.join("identity.key"))?.into(),
        })
    }

    pub fn fingerprint(&self) -> String {
        certificate_fingerprint(&self.certificate)
    }

    pub fn public_certificate(&self) -> &[u8] {
        &self.certificate
    }

    pub fn validate_peer_certificate(der: &[u8]) -> Result<()> {
        trust(der)?;
        Ok(())
    }

    /// The phone pins the Mac certificate from the QR before sending the
    /// single-use invitation secret or its public certificate.
    /// `name` is a display hint for the person approving the request.
    pub async fn propose_pair(
        &self,
        socket: TcpStream,
        mac: &[u8],
        token: &[u8; 32],
        name: &str,
    ) -> Result<()> {
        let mut config =
            ClientConfig::builder_with_provider(Arc::new(aws_lc_rs::default_provider()))
                .with_protocol_versions(&[&TLS13])?
                .with_root_certificates(trust(mac)?)
                .with_no_client_auth();
        config.alpn_protocols = vec![NAMED_PAIR_ALPN.to_vec(), PAIR_ALPN.to_vec()];
        let connector = TlsConnector::from(Arc::new(config));
        let mut stream = connector.connect(DNS_NAME.try_into()?, socket).await?;
        let (_, tls) = stream.get_ref();
        let named = tls.alpn_protocol() == Some(NAMED_PAIR_ALPN);
        check_peer(tls, mac, if named { NAMED_PAIR_ALPN } else { PAIR_ALPN })?;
        ensure!(self.certificate.len() <= MAX_CERT, "本机证书过长");
        stream.write_all(token).await?;
        stream.write_u16(self.certificate.len() as u16).await?;
        stream.write_all(&self.certificate).await?;
        if named {
            let name = clean_name(name);
            stream.write_u8(name.len() as u8).await?;
            stream.write_all(name.as_bytes()).await?;
        }
        stream.flush().await?;
        ensure!(stream.read_u8().await? == 1, "Mac 已拒绝配对");
        stream.write_u8(1).await?;
        stream.flush().await?;
        Ok(())
    }

    pub async fn receive_proposal(
        &self,
        socket: TcpStream,
        token: &[u8; 32],
    ) -> Result<PendingPair> {
        let mut config =
            ServerConfig::builder_with_provider(Arc::new(aws_lc_rs::default_provider()))
                .with_protocol_versions(&[&TLS13])?
                .with_no_client_auth()
                .with_single_cert(vec![self.certificate.clone()], self.key.clone_key().into())?;
        config.alpn_protocols = vec![NAMED_PAIR_ALPN.to_vec(), PAIR_ALPN.to_vec()];
        let mut stream = TlsAcceptor::from(Arc::new(config)).accept(socket).await?;
        let named = stream.get_ref().1.alpn_protocol() == Some(NAMED_PAIR_ALPN);
        ensure!(
            named || stream.get_ref().1.alpn_protocol() == Some(PAIR_ALPN),
            "无效协议"
        );
        let mut received = [0; 32];
        stream.read_exact(&mut received).await?;
        ensure!(bool::from(token.ct_eq(&received)), "配对邀请无效");
        let len = stream.read_u16().await? as usize;
        ensure!(len <= MAX_CERT, "对方证书过长");
        let mut certificate = vec![0; len];
        stream.read_exact(&mut certificate).await?;
        ensure!(certificate != self.public_certificate(), "不能与自身配对");
        Self::validate_peer_certificate(&certificate)?;
        let mut name = String::new();
        if named {
            let len = stream.read_u8().await? as usize;
            ensure!(len <= MAX_NAME, "设备名称过长");
            let mut bytes = vec![0; len];
            stream.read_exact(&mut bytes).await?;
            name = clean_name(std::str::from_utf8(&bytes)?);
        }
        Ok(PendingPair {
            stream,
            certificate,
            name,
        })
    }

    pub async fn accept(&self, socket: TcpStream, peer: &[u8]) -> Result<Session> {
        self.accept_any(socket, &[peer.to_vec()]).await
    }

    /// Accept a client whose certificate is exactly one of the trusted peers.
    pub async fn accept_any(&self, socket: TcpStream, peers: &[Vec<u8>]) -> Result<Session> {
        tune(&socket)?;
        ensure!(!peers.is_empty(), "没有已配对设备");
        let provider = Arc::new(aws_lc_rs::default_provider());
        let mut roots = RootCertStore::empty();
        for peer in peers {
            roots.add(CertificateDer::from(peer.as_slice()))?;
        }
        let verifier =
            WebPkiClientVerifier::builder_with_provider(Arc::new(roots), provider.clone())
                .build()?;
        let mut config = ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&TLS13])?
            .with_client_cert_verifier(verifier)
            .with_single_cert(vec![self.certificate.clone()], self.key.clone_key().into())?;
        config.alpn_protocols = vec![ALPN.to_vec()];
        let acceptor = TlsAcceptor::from(Arc::new(config));
        let trusted = peers.to_vec();
        timeout(Duration::from_secs(10), async {
            let mut stream: TlsStream<TcpStream> = acceptor.accept(socket).await?.into();
            let (_, state) = stream.get_ref();
            let leaf = state
                .peer_certificates()
                .and_then(|chain| chain.first())
                .map(|cert| cert.as_ref());
            let peer = trusted
                .iter()
                .find(|peer| leaf == Some(peer.as_slice()))
                .context("unexpected peer certificate")?;
            check_peer(state, peer, ALPN)?;
            stream.write_u32(PROTOCOL_VERSION).await?;
            stream.flush().await?;
            ensure!(
                stream.read_u32().await? == PROTOCOL_VERSION,
                "incompatible protocol version"
            );
            Ok(Session {
                stream,
                peer: certificate_fingerprint(peer),
            })
        })
        .await
        .context("pairing timed out")?
    }

    pub async fn connect(&self, socket: TcpStream, peer: &[u8]) -> Result<Session> {
        tune(&socket)?;
        let mut config =
            ClientConfig::builder_with_provider(Arc::new(aws_lc_rs::default_provider()))
                .with_protocol_versions(&[&TLS13])?
                .with_root_certificates(trust(peer)?)
                .with_client_auth_cert(
                    vec![self.certificate.clone()],
                    self.key.clone_key().into(),
                )?;
        config.alpn_protocols = vec![ALPN.to_vec()];
        let connector = TlsConnector::from(Arc::new(config));
        handshake(
            async {
                Ok(connector
                    .connect(DNS_NAME.try_into()?, socket)
                    .await?
                    .into())
            },
            peer,
        )
        .await
    }
}

fn clean_name(name: &str) -> String {
    let mut clean = String::new();
    for c in name.trim().chars() {
        let hidden = matches!(c, '\u{200b}'..='\u{200f}' | '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}');
        if c.is_control() || hidden {
            continue;
        }
        if clean.len() + c.len_utf8() > MAX_NAME {
            break;
        }
        clean.push(c);
    }
    clean
}

fn trust(peer: &[u8]) -> Result<RootCertStore> {
    let mut roots = RootCertStore::empty();
    roots.add(CertificateDer::from(peer))?;
    Ok(roots)
}

fn check_peer(state: &tokio_rustls::rustls::CommonState, peer: &[u8], alpn: &[u8]) -> Result<()> {
    let leaf = state.peer_certificates().and_then(|chain| chain.first());
    ensure!(
        leaf.map(AsRef::as_ref) == Some(peer),
        "unexpected peer certificate"
    );
    ensure!(state.alpn_protocol() == Some(alpn), "unexpected protocol");
    Ok(())
}

fn tune(socket: &TcpStream) -> Result<()> {
    // Acknowledgements are tiny; do not hold them back behind Nagle's algorithm.
    socket.set_nodelay(true)?;
    // Notice a vanished network on an idle session within about half a minute.
    let keepalive = socket2::TcpKeepalive::new().with_time(Duration::from_secs(15));
    #[cfg(any(target_os = "linux", target_os = "android", target_os = "macos"))]
    let keepalive = keepalive
        .with_interval(Duration::from_secs(5))
        .with_retries(3);
    let _ = socket2::SockRef::from(socket).set_tcp_keepalive(&keepalive);
    Ok(())
}

async fn handshake(
    tls: impl Future<Output = Result<TlsStream<TcpStream>>>,
    peer: &[u8],
) -> Result<Session> {
    timeout(Duration::from_secs(10), async {
        let mut stream = tls.await?;
        let (_, state) = stream.get_ref();
        check_peer(state, peer, ALPN)?;
        // Wait for both endpoints to finish authentication before accepting user data.
        stream.write_u32(PROTOCOL_VERSION).await?;
        stream.flush().await?;
        ensure!(
            stream.read_u32().await? == PROTOCOL_VERSION,
            "incompatible protocol version"
        );
        Ok(Session {
            stream,
            peer: certificate_fingerprint(peer),
        })
    })
    .await
    .context("pairing timed out")?
}

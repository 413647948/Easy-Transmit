use std::{fs, io::Write, path::Path, sync::Arc, time::Duration};

use anyhow::{Context, Result, ensure};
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

pub struct Identity {
    certificate: CertificateDer<'static>,
    key: PrivatePkcs8KeyDer<'static>,
}

pub struct Session(pub(crate) TlsStream<TcpStream>);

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

    pub async fn accept(&self, socket: TcpStream, peer: &[u8]) -> Result<Session> {
        let provider = Arc::new(aws_lc_rs::default_provider());
        let verifier =
            WebPkiClientVerifier::builder_with_provider(Arc::new(trust(peer)?), provider.clone())
                .build()?;
        let mut config = ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&TLS13])?
            .with_client_cert_verifier(verifier)
            .with_single_cert(vec![self.certificate.clone()], self.key.clone_key().into())?;
        config.alpn_protocols = vec![ALPN.to_vec()];
        let acceptor = TlsAcceptor::from(Arc::new(config));
        handshake(async { Ok(acceptor.accept(socket).await?.into()) }, peer).await
    }

    pub async fn connect(&self, socket: TcpStream, peer: &[u8]) -> Result<Session> {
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

fn trust(peer: &[u8]) -> Result<RootCertStore> {
    let mut roots = RootCertStore::empty();
    roots.add(CertificateDer::from(peer))?;
    Ok(roots)
}

async fn handshake(
    tls: impl Future<Output = Result<TlsStream<TcpStream>>>,
    peer: &[u8],
) -> Result<Session> {
    timeout(Duration::from_secs(10), async {
        let mut stream = tls.await?;
        let (_, state) = stream.get_ref();
        let leaf = state.peer_certificates().and_then(|chain| chain.first());
        ensure!(
            leaf.map(AsRef::as_ref) == Some(peer),
            "unexpected peer certificate"
        );
        ensure!(state.alpn_protocol() == Some(ALPN), "unexpected protocol");
        // Wait for both endpoints to finish authentication before accepting user data.
        stream.write_u32(PROTOCOL_VERSION).await?;
        stream.flush().await?;
        ensure!(
            stream.read_u32().await? == PROTOCOL_VERSION,
            "incompatible protocol version"
        );
        Ok(Session(stream))
    })
    .await
    .context("pairing timed out")?
}

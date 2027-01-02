//! Finding a paired listener on the local IPv4 networks.
//!
//! System service discovery often ignores the interface of a phone's own
//! hotspot. This module asks those networks directly: remembered addresses
//! first, then a UDP broadcast probe, then a bounded sweep of the subnet.
//! Every answer is only a hint; the pinned TLS handshake decides.

use std::{
    collections::HashSet,
    net::{Ipv4Addr, SocketAddr, SocketAddrV4},
    str::FromStr,
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use tokio::{
    net::{TcpStream, UdpSocket},
    task::JoinSet,
    time::{Instant, sleep, timeout, timeout_at},
};

use crate::{Identity, Session, certificate_fingerprint, diagnostics as log};

pub const TRANSFER_PORT: u16 = 7357;
pub const DISCOVERY_PORT: u16 = 7357;

const AREA: &str = "discovery";
const TIMED_OUT: &str = "timed out";
const PROBE: &[u8; 4] = b"ETD?";
const REPLY: &[u8; 4] = b"ETD!";
const TAG: usize = 8;
const PROBE_LEN: usize = 4 + TAG + 2;
const MAX_NETWORKS: usize = 4;
const MAX_KNOWN: usize = 8;
const MAX_CANDIDATES: usize = 16;
const SWEEP_BATCH: usize = 128;
const KNOWN_WAIT: Duration = Duration::from_millis(1200);
const PROBE_WAIT: Duration = Duration::from_millis(700);
const SWEEP_WAIT: Duration = Duration::from_millis(900);
const HANDSHAKE_WAIT: Duration = Duration::from_secs(4);

/// The local address of one network interface and its prefix length.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Network {
    pub host: Ipv4Addr,
    pub prefix: u8,
}

fn is_local(ip: Ipv4Addr) -> bool {
    ip.is_private() || ip.is_link_local()
}

impl FromStr for Network {
    type Err = anyhow::Error;

    fn from_str(text: &str) -> Result<Self> {
        let (host, prefix) = text.trim().split_once('/').context("缺少子网前缀")?;
        let host: Ipv4Addr = host.parse()?;
        let prefix: u8 = prefix.parse()?;
        ensure!(is_local(host), "需要局域网 IPv4 地址");
        ensure!((8..=30).contains(&prefix), "子网前缀无效");
        Ok(Self { host, prefix })
    }
}

impl Network {
    fn mask(prefix: u8) -> u32 {
        u32::MAX << (32 - u32::from(prefix))
    }

    pub fn contains(&self, ip: Ipv4Addr) -> bool {
        let mask = Self::mask(self.prefix);
        u32::from(ip) & mask == u32::from(self.host) & mask
    }

    fn broadcast(&self) -> Ipv4Addr {
        (u32::from(self.host) | !Self::mask(self.prefix)).into()
    }

    /// Other hosts in the subnet, limited to the surrounding /24.
    fn neighbours(&self) -> Vec<Ipv4Addr> {
        let mask = Self::mask(self.prefix.max(24));
        let own = u32::from(self.host);
        let base = own & mask;
        (base + 1..base | !mask)
            .filter(|&ip| ip != own)
            .map(Ipv4Addr::from)
            .collect()
    }
}

/// What one search may look at.
#[derive(Debug, Clone, Default)]
pub struct Search {
    /// Remembered or externally discovered addresses.
    pub known: Vec<SocketAddrV4>,
    pub networks: Vec<Network>,
    /// Networks whose hosts may be tried one by one.
    pub sweep: Vec<Network>,
}

fn tag(fingerprint: &str) -> [u8; TAG] {
    let mut tag = [0; TAG];
    tag.copy_from_slice(&fingerprint.as_bytes()[..TAG]);
    tag
}

fn packet(magic: &[u8; 4], tag: [u8; TAG], port: u16) -> [u8; PROBE_LEN] {
    let mut bytes = [0; PROBE_LEN];
    bytes[..4].copy_from_slice(magic);
    bytes[4..4 + TAG].copy_from_slice(&tag);
    bytes[4 + TAG..].copy_from_slice(&port.to_be_bytes());
    bytes
}

fn parse(bytes: &[u8], magic: &[u8; 4], tag: [u8; TAG]) -> Option<u16> {
    (bytes.len() == PROBE_LEN && &bytes[..4] == magic && bytes[4..4 + TAG] == tag)
        .then(|| u16::from_be_bytes([bytes[4 + TAG], bytes[5 + TAG]]))
}

/// Answer probes for this device until the future is dropped. The tag is the
/// same fingerprint prefix that Bonjour advertises.
pub async fn respond(fingerprint: &str, port: u16) -> Result<()> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, DISCOVERY_PORT))
        .await
        .inspect_err(|e| log::warn(AREA, format!("cannot bind UDP {DISCOVERY_PORT}: {e}")))?;
    log::info(AREA, format!("answering probes on UDP {DISCOVERY_PORT}"));
    respond_on(socket, tag(fingerprint), port, is_local).await
}

async fn respond_on(
    socket: UdpSocket,
    tag: [u8; TAG],
    port: u16,
    allowed: fn(Ipv4Addr) -> bool,
) -> Result<()> {
    let reply = packet(REPLY, tag, port);
    let mut buffer = [0; 64];
    let mut last = None;
    loop {
        let (len, from) = match socket.recv_from(&mut buffer).await {
            Ok((len, SocketAddr::V4(from))) => (len, from),
            Ok(_) => continue,
            Err(error) => {
                log::warn(AREA, format!("UDP receive failed: {error}"));
                sleep(Duration::from_millis(100)).await;
                continue;
            }
        };
        if allowed(*from.ip()) && parse(&buffer[..len], PROBE, tag).is_some() {
            match socket.send_to(&reply, from).await {
                Ok(_) if last != Some(*from.ip()) => {
                    last = Some(*from.ip());
                    log::info(AREA, format!("answered probe from {from}"));
                }
                Ok(_) => {}
                Err(error) => log::warn(AREA, format!("reply to {from} failed: {error}")),
            }
            sleep(Duration::from_millis(50)).await;
        }
    }
}

async fn probe(targets: &[SocketAddrV4], tag: [u8; TAG], wait: Duration) -> Vec<SocketAddrV4> {
    if targets.is_empty() {
        return Vec::new();
    }
    let socket = match UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await {
        Ok(socket) => socket,
        Err(error) => {
            log::warn(AREA, format!("cannot open UDP socket: {error}"));
            return Vec::new();
        }
    };
    if let Err(error) = socket.set_broadcast(true) {
        log::warn(AREA, format!("cannot enable broadcast: {error}"));
    }
    let request = packet(PROBE, tag, 0);
    let mut buffer = [0; 64];
    let deadline = Instant::now() + wait;
    let mut resend = Instant::now();
    let mut first = true;
    while Instant::now() < deadline {
        if Instant::now() >= resend {
            for target in targets {
                if let Err(error) = socket.send_to(&request, target).await
                    && first
                {
                    log::warn(AREA, format!("probe to {target} failed: {error}"));
                }
            }
            first = false;
            resend = Instant::now() + wait / 2;
        }
        match timeout_at(resend.min(deadline), socket.recv_from(&mut buffer)).await {
            Ok(Ok((len, SocketAddr::V4(from)))) => {
                if let Some(port) = parse(&buffer[..len], REPLY, tag).filter(|&p| p != 0) {
                    return vec![SocketAddrV4::new(*from.ip(), port)];
                }
            }
            Ok(result) => {
                if let Err(error) = result {
                    log::warn(AREA, format!("UDP receive failed: {error}"));
                }
                sleep(Duration::from_millis(20)).await;
            }
            Err(_) => {}
        }
    }
    log::info(AREA, format!("no answer to probe {targets:?}"));
    Vec::new()
}

async fn reach(address: SocketAddrV4, wait: Duration) -> Result<TcpStream, String> {
    match timeout(wait, TcpStream::connect(address)).await {
        Ok(Ok(socket)) => Ok(socket),
        Ok(Err(error)) => Err(error.to_string()),
        Err(_) => Err(TIMED_OUT.into()),
    }
}

async fn attempt(
    identity: &Identity,
    peer: &[u8],
    address: SocketAddrV4,
    socket: Result<TcpStream, String>,
    via: &str,
) -> Option<(Session, SocketAddrV4)> {
    let socket = match socket {
        Ok(socket) => socket,
        Err(error) => {
            log::info(AREA, format!("{via} {address} unreachable: {error}"));
            return None;
        }
    };
    match timeout(HANDSHAKE_WAIT, identity.connect(socket, peer)).await {
        Ok(Ok(session)) => {
            log::info(AREA, format!("found peer at {address} via {via}"));
            Some((session, address))
        }
        Ok(Err(error)) => {
            log::warn(AREA, format!("{via} {address} handshake failed: {error:#}"));
            None
        }
        Err(_) => {
            log::warn(AREA, format!("{via} {address} handshake timed out"));
            None
        }
    }
}

/// Connect to the paired listener if it can be found in one pass.
pub async fn find(
    identity: &Identity,
    peer: &[u8],
    search: &Search,
) -> Option<(Session, SocketAddrV4)> {
    let networks: Vec<Network> = search.networks.iter().copied().take(MAX_NETWORKS).collect();
    let targets: Vec<_> = networks
        .iter()
        .map(|n| SocketAddrV4::new(n.broadcast(), DISCOVERY_PORT))
        .collect();
    let mut ports = vec![TRANSFER_PORT];
    for address in search.known.iter().take(MAX_KNOWN) {
        if !ports.contains(&address.port()) && ports.len() < 2 {
            ports.push(address.port());
        }
    }
    let hosts: Vec<_> = search
        .sweep
        .iter()
        .take(MAX_NETWORKS)
        .flat_map(Network::neighbours)
        .flat_map(|ip| ports.iter().map(move |&port| SocketAddrV4::new(ip, port)))
        .collect();
    log::info(
        AREA,
        format!(
            "search known={:?} networks={networks:?} sweep={:?}",
            search.known, search.sweep
        ),
    );
    let found = search_in(identity, peer, &search.known, &targets, &hosts, |ip| {
        networks.iter().any(|n| n.contains(ip))
    })
    .await;
    if found.is_none() {
        log::info(AREA, "peer not found");
    }
    found
}

async fn search_in(
    identity: &Identity,
    peer: &[u8],
    known: &[SocketAddrV4],
    targets: &[SocketAddrV4],
    hosts: &[SocketAddrV4],
    nearby: impl Fn(Ipv4Addr) -> bool,
) -> Option<(Session, SocketAddrV4)> {
    let mut tried = HashSet::new();
    let known: Vec<_> = known
        .iter()
        .copied()
        .filter(|a| tried.insert(*a))
        .take(MAX_KNOWN)
        .collect();

    // Probe while remembered addresses are being reached.
    let tag = tag(&certificate_fingerprint(peer));
    let targets = targets.to_vec();
    let mut probing = JoinSet::new();
    probing.spawn(async move { probe(&targets, tag, PROBE_WAIT).await });

    let mut pending = JoinSet::new();
    for &address in &known {
        pending.spawn(async move { (address, reach(address, KNOWN_WAIT).await) });
    }
    while let Some(result) = pending.join_next().await {
        if let Ok((address, socket)) = result
            && let Some(found) = attempt(identity, peer, address, socket, "known").await
        {
            return Some(found);
        }
    }

    let answers = probing.join_next().await.and_then(Result::ok);
    for address in answers.unwrap_or_default() {
        if !nearby(*address.ip()) {
            log::warn(
                AREA,
                format!("ignored answer from {address} outside local networks"),
            );
        } else if tried.insert(address) {
            let socket = reach(address, KNOWN_WAIT).await;
            if let Some(found) = attempt(identity, peer, address, socket, "probe").await {
                return Some(found);
            }
        }
    }

    let mut queue = hosts.iter().copied().filter(|a| tried.insert(*a));
    let mut sweeping = JoinSet::new();
    let (mut candidates, mut scanned, mut timeouts) = (0, 0, 0);
    let mut sample = None;
    loop {
        while sweeping.len() < SWEEP_BATCH {
            let Some(address) = queue.next() else { break };
            scanned += 1;
            sweeping.spawn(async move { (address, reach(address, SWEEP_WAIT).await) });
        }
        let Some(result) = sweeping.join_next().await else {
            if scanned > 0 {
                log::info(
                    AREA,
                    format!(
                        "swept {scanned} hosts: {candidates} open, {timeouts} timed out, error={}",
                        sample.as_deref().unwrap_or("none")
                    ),
                );
            }
            return None;
        };
        match result {
            Ok((address, Ok(socket))) => {
                if let Some(found) = attempt(identity, peer, address, Ok(socket), "sweep").await {
                    return Some(found);
                }
                candidates += 1;
                if candidates == MAX_CANDIDATES {
                    log::warn(AREA, "sweep stopped after too many candidates");
                    return None;
                }
            }
            Ok((_, Err(error))) if error == TIMED_OUT => timeouts += 1,
            Ok((address, Err(error))) => {
                sample.get_or_insert_with(|| format!("{address}: {error}"));
            }
            Err(_) => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    fn identities() -> (tempfile::TempDir, Identity, Identity, Identity) {
        let dir = tempfile::tempdir().unwrap();
        let make = |name| Identity::create(&dir.path().join(name)).unwrap();
        let (mac, phone, other) = (make("mac"), make("phone"), make("other"));
        (dir, mac, phone, other)
    }

    fn v4(address: SocketAddr) -> SocketAddrV4 {
        match address {
            SocketAddr::V4(v4) => v4,
            SocketAddr::V6(_) => unreachable!(),
        }
    }

    async fn serve(identity: Identity, peer: Vec<u8>) -> SocketAddrV4 {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = v4(listener.local_addr().unwrap());
        tokio::spawn(async move {
            loop {
                let (socket, _) = listener.accept().await.unwrap();
                if let Ok(session) = identity.accept(socket, &peer).await {
                    let _keep = session;
                    std::future::pending::<()>().await;
                }
            }
        });
        address
    }

    async fn closed() -> SocketAddrV4 {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        v4(listener.local_addr().unwrap())
    }

    #[test]
    fn networks_are_local_and_bounded() {
        let hotspot: Network = "192.168.43.17/24".parse().unwrap();
        assert_eq!(hotspot.broadcast(), Ipv4Addr::new(192, 168, 43, 255));
        assert!(hotspot.contains(Ipv4Addr::new(192, 168, 43, 200)));
        assert!(!hotspot.contains(Ipv4Addr::new(192, 168, 44, 1)));
        let hosts = hotspot.neighbours();
        assert_eq!(hosts.len(), 253);
        assert!(!hosts.contains(&hotspot.host));

        let wide: Network = "10.20.30.40/16".parse().unwrap();
        assert_eq!(wide.broadcast(), Ipv4Addr::new(10, 20, 255, 255));
        assert_eq!(wide.neighbours().len(), 253);
        assert_eq!(wide.neighbours()[0], Ipv4Addr::new(10, 20, 30, 1));
        let narrow: Network = "172.16.0.1/30".parse().unwrap();
        assert_eq!(narrow.neighbours(), [Ipv4Addr::new(172, 16, 0, 2)]);

        for bad in [
            "8.8.8.8/24",
            "127.0.0.1/24",
            "10.0.0.1",
            "10.0.0.1/32",
            "10.0.0.1/0",
        ] {
            assert!(bad.parse::<Network>().is_err(), "{bad}");
        }
    }

    #[tokio::test]
    async fn a_stale_address_falls_through_to_the_sweep() {
        let (_dir, mac, phone, other) = identities();
        let mac_cert = mac.public_certificate().to_vec();
        let stranger = serve(other, phone.public_certificate().to_vec()).await;
        let moved = serve(mac, phone.public_certificate().to_vec()).await;
        let stale = closed().await;
        let (_, found) = search_in(
            &phone,
            &mac_cert,
            &[stale],
            &[],
            &[stale, stranger, moved],
            |_| true,
        )
        .await
        .unwrap();
        assert_eq!(found, moved);
    }

    #[tokio::test]
    async fn only_the_paired_device_answers_probes() {
        let (_dir, mac, phone, other) = identities();
        let mac_cert = mac.public_certificate().to_vec();
        let mac_tag = tag(&mac.fingerprint());
        let address = serve(mac, phone.public_certificate().to_vec()).await;
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let target = v4(socket.local_addr().unwrap());
        tokio::spawn(respond_on(socket, mac_tag, address.port(), |ip| {
            ip.is_loopback()
        }));

        let wrong = tag(&other.fingerprint());
        assert!(
            probe(&[target], wrong, Duration::from_millis(150))
                .await
                .is_empty()
        );
        assert!(
            search_in(&phone, &mac_cert, &[], &[target], &[], |_| false)
                .await
                .is_none()
        );
        let (_, found) = search_in(&phone, &mac_cert, &[], &[target], &[], |_| true)
            .await
            .unwrap();
        assert_eq!(found, address);
    }

    #[tokio::test]
    async fn nothing_found_returns_none() {
        let (_dir, mac, phone, _) = identities();
        let search = Search {
            known: vec![closed().await],
            ..Search::default()
        };
        assert!(
            find(&phone, mac.public_certificate(), &search)
                .await
                .is_none()
        );
    }
}

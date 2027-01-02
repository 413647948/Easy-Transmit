use std::{sync::Arc, time::Duration};

use easy_transmit_ffi::{
    PairingClient, PairingHost, TransferEvent, local_certificate, parse_invitation,
};
use tokio::time::{sleep, timeout};

async fn expect(next: impl Fn() -> Option<TransferEvent>, kind: &str) -> String {
    timeout(Duration::from_secs(5), async {
        loop {
            if let Some(event) = next() {
                assert_eq!(event.kind, kind);
                return event.value;
            }
            sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("missing {kind}"))
}

struct Devices {
    _dir: tempfile::TempDir,
    host: Arc<PairingHost>,
    phone: String,
    phone_code: String,
    qr: String,
}

impl Devices {
    async fn setup() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let mac = dir.path().join("mac").to_str().unwrap().to_owned();
        let phone = dir.path().join("phone").to_str().unwrap().to_owned();
        let mac_code = local_certificate(mac.clone()).unwrap();
        let phone_code = local_certificate(phone.clone()).unwrap();
        let host = PairingHost::new(mac, "127.0.0.1:0".into()).unwrap();
        expect(|| host.next_event(), "listening").await;
        let qr = host.invitation("127.0.0.1".into(), 7357).unwrap();
        let info = parse_invitation(qr.clone()).unwrap();
        assert_eq!(info.address, "127.0.0.1:7357");
        assert_eq!(info.certificate, mac_code);
        Self {
            _dir: dir,
            host,
            phone,
            phone_code,
            qr,
        }
    }

    async fn request(&self) -> Arc<PairingClient> {
        let client = PairingClient::new(self.phone.clone(), self.qr.clone()).unwrap();
        let candidate = expect(|| self.host.next_event(), "request").await;
        assert_eq!(candidate, self.phone_code);
        assert!(self.host.invitation("127.0.0.1".into(), 7357).is_err());
        assert!(client.next_event().is_none());
        client
    }
}

#[tokio::test]
async fn reject_and_replay_never_trust_a_device() {
    let devices = Devices::setup().await;
    devices.host.respond(true); // no pending request: must not pre-authorize
    let client = devices.request().await;
    devices.host.respond(false);
    expect(|| devices.host.next_event(), "closed").await;
    expect(|| client.next_event(), "error").await;
    expect(|| client.next_event(), "closed").await;
    let replay = PairingClient::new(devices.phone, devices.qr).unwrap();
    expect(|| replay.next_event(), "error").await;
    expect(|| replay.next_event(), "closed").await;
}

#[tokio::test]
async fn invalid_invites_do_not_consume_the_valid_request() {
    let devices = Devices::setup().await;
    let qr = &devices.qr;
    for bad in [
        qr.replace("127.0.0.1", "example.com"),
        qr.replace("127.0.0.1", "8.8.8.8"),
        qr.replace("|7357|", "|0|"),
        qr.replace("ET1|", "ET2|"),
        format!("{qr}|extra"),
        "https://example.com".into(),
        "x".repeat(4097),
    ] {
        assert!(parse_invitation(bad).is_err());
    }
    let fields: Vec<_> = qr.split('|').collect();
    let invalid_token = qr.replace(fields[4], &"A".repeat(43));
    let other =
        local_certificate(devices._dir.path().join("other").to_str().unwrap().into()).unwrap();
    for invalid in [invalid_token, qr.replace(fields[5], &other)] {
        let client = PairingClient::new(devices.phone.clone(), invalid).unwrap();
        expect(|| client.next_event(), "error").await;
    }
    let client = devices.request().await;
    devices.host.respond(true);
    assert_eq!(expect(|| client.next_event(), "paired").await, fields[5]);
    assert_eq!(
        expect(|| devices.host.next_event(), "paired").await,
        devices.phone_code
    );
    expect(|| devices.host.next_event(), "closed").await;
    expect(|| client.next_event(), "closed").await;
}

#[tokio::test]
async fn cancelled_host_cannot_approve_an_outstanding_request() {
    let devices = Devices::setup().await;
    let client = devices.request().await;
    devices.host.cancel();
    expect(|| devices.host.next_event(), "closed").await;
    devices.host.respond(true);
    expect(|| client.next_event(), "error").await;
    expect(|| client.next_event(), "closed").await;
}

#[tokio::test]
async fn the_host_learns_the_reported_name() {
    let devices = Devices::setup().await;
    let client = PairingClient::with_name(
        devices.phone.clone(),
        devices.qr.clone(),
        " OPPO\n Find X ".into(),
    )
    .unwrap();
    expect(|| devices.host.next_event(), "request").await;
    assert_eq!(devices.host.peer_name(), "OPPO Find X");
    devices.host.respond(true);
    expect(|| client.next_event(), "paired").await;
}

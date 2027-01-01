use std::{fs, path::Path, time::Duration};

use easy_transmit_ffi::{
    TransferEvent, TransferHub, TransferSession, local_certificate, peer_fingerprint,
};
use tokio::time::{sleep, timeout};

async fn next(session: &TransferSession, kind: &str) -> TransferEvent {
    timeout(Duration::from_secs(10), async {
        loop {
            if let Some(event) = session.next_event() {
                if event.kind == kind {
                    return event;
                }
                assert!(
                    !matches!(event.kind.as_str(), "closed" | "error"),
                    "{event:?}"
                );
            } else {
                sleep(Duration::from_millis(5)).await;
            }
        }
    })
    .await
    .unwrap_or_else(|_| panic!("missing {kind}"))
}

fn path(dir: &Path, name: &str) -> String {
    dir.join(name).to_str().unwrap().to_owned()
}

async fn next_hub_session(hub: &TransferHub) -> std::sync::Arc<TransferSession> {
    timeout(Duration::from_secs(10), async {
        loop {
            if let Some(session) = hub.poll_session() {
                return session;
            }
            if let Some(event) = hub.next_event() {
                assert!(
                    !matches!(event.kind.as_str(), "closed" | "error"),
                    "{event:?}"
                );
            }
            sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("accepted session")
}

#[tokio::test]
async fn a_hub_keeps_two_trusted_devices_connected() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let mac = path(root, "mac");
    let phone = path(root, "phone");
    let tablet = path(root, "tablet");
    let mac_code = local_certificate(mac.clone()).unwrap();
    let phone_code = local_certificate(phone.clone()).unwrap();
    let tablet_code = local_certificate(tablet.clone()).unwrap();
    let hub = TransferHub::new(mac, path(root, "in"), "127.0.0.1:0".into()).unwrap();
    hub.set_peers(vec![phone_code.clone(), tablet_code.clone()])
        .unwrap();
    let addr = timeout(Duration::from_secs(10), async {
        loop {
            if let Some(event) = hub.next_event() {
                if event.kind == "listening" {
                    return event.value;
                }
                assert!(
                    !matches!(event.kind.as_str(), "closed" | "error"),
                    "{event:?}"
                );
            } else {
                sleep(Duration::from_millis(5)).await;
            }
        }
    })
    .await
    .expect("listening");

    let phone_client = TransferSession::new(
        phone,
        mac_code.clone(),
        path(root, "phone-out"),
        addr.clone(),
        false,
    )
    .unwrap();
    let phone_server = next_hub_session(&hub).await;
    next(&phone_server, "connected").await;
    next(&phone_client, "connected").await;

    let tablet_client =
        TransferSession::new(tablet, mac_code, path(root, "tablet-out"), addr, false).unwrap();
    let tablet_server = next_hub_session(&hub).await;
    next(&tablet_server, "connected").await;
    next(&tablet_client, "connected").await;
    assert_eq!(phone_server.peer(), peer_fingerprint(phone_code).unwrap());
    assert_eq!(tablet_server.peer(), peer_fingerprint(tablet_code).unwrap());

    phone_client.send_text("手机".into()).unwrap();
    tablet_client.send_text("平板".into()).unwrap();
    assert_eq!(next(&phone_server, "text").await.value, "手机");
    assert_eq!(next(&tablet_server, "text").await.value, "平板");
    phone_server.send_text("给手机".into()).unwrap();
    tablet_server.send_text("给平板".into()).unwrap();
    assert_eq!(next(&phone_client, "text").await.value, "给手机");
    assert_eq!(next(&tablet_client, "text").await.value, "给平板");

    hub.disconnect();
    phone_server.disconnect();
    tablet_server.disconnect();
}

#[test]
fn pairing_code_only_contains_the_public_certificate() {
    let dir = tempfile::tempdir().unwrap();
    let id = path(dir.path(), "private/identity");
    let code = local_certificate(id.clone()).unwrap();
    let public = fs::read(Path::new(&id).join("public.der")).unwrap();
    assert_eq!(local_certificate(id).unwrap(), code);
    assert_eq!(
        peer_fingerprint(format!(" {code}\n")).unwrap(),
        easy_transmit_core::certificate_fingerprint(&public)
    );
    for invalid in ["", "not-base64", "YWJj"] {
        assert!(peer_fingerprint(invalid.into()).is_err());
    }
}

#[tokio::test]
async fn a_rejected_connection_does_not_consume_the_listener() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let mac = path(root, "mac");
    let phone = path(root, "phone");
    let other = path(root, "other");
    let mac_code = local_certificate(mac.clone()).unwrap();
    let phone_code = local_certificate(phone.clone()).unwrap();
    local_certificate(other.clone()).unwrap();
    let server = TransferSession::new(
        mac,
        phone_code,
        path(root, "in"),
        "127.0.0.1:0".into(),
        true,
    )
    .unwrap();
    let addr = next(&server, "listening").await.value;
    assert!(server.send_text("offline".into()).is_err());
    let outsider = TransferSession::new(
        other,
        mac_code.clone(),
        path(root, "unused"),
        addr.clone(),
        false,
    )
    .unwrap();
    next(&outsider, "error").await;
    next(&outsider, "closed").await;
    let client = TransferSession::new(phone, mac_code, path(root, "out"), addr, false).unwrap();
    next(&server, "connected").await;
    next(&client, "connected").await;

    let large = path(root, "large");
    fs::File::create(&large)
        .unwrap()
        .set_len(128 << 20)
        .unwrap();
    client.send_file(large.clone()).unwrap();
    assert!(client.send_file(large).is_err());
    next(&client, "sending").await;
    client.cancel_file();
    next(&client, "cancelled").await;
    next(&server, "peer_cancelled").await;
    assert_eq!(root.join("in").read_dir().unwrap().count(), 0);
    server.send_text("继续".into()).unwrap();
    assert_eq!(next(&client, "text").await.value, "继续");
    client.disconnect();
    next(&server, "closed").await;
    next(&client, "closed").await;
    assert!(client.send_text("offline".into()).is_err());
}

#[tokio::test]
async fn sessions_report_interruptions_and_resume_after_reconnecting() {
    use tokio::net::{TcpListener, TcpStream};
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let mac = path(root, "mac");
    let phone = path(root, "phone");
    let mac_code = local_certificate(mac.clone()).unwrap();
    let phone_code = local_certificate(phone.clone()).unwrap();
    let serve = || {
        TransferSession::new(
            mac.clone(),
            phone_code.clone(),
            path(root, "in"),
            "127.0.0.1:0".into(),
            true,
        )
        .unwrap()
    };
    let dial = |addr: String| {
        TransferSession::new(
            phone.clone(),
            mac_code.clone(),
            path(root, "out"),
            addr,
            false,
        )
        .unwrap()
    };
    let large = path(root, "large");
    fs::File::create(&large)
        .unwrap()
        .set_len(256 << 20)
        .unwrap();

    // A relay lets the test cut the link in the middle of a transfer.
    let server = serve();
    let addr = next(&server, "listening").await.value;
    let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let client = dial(relay.local_addr().unwrap().to_string());
    let (mut down, _) = relay.accept().await.unwrap();
    let mut up = TcpStream::connect(&addr).await.unwrap();
    let link = tokio::spawn(async move { tokio::io::copy_bidirectional(&mut down, &mut up).await });
    next(&client, "connected").await;
    client.send_file(path(root, "missing")).unwrap();
    next(&client, "failed").await;
    client.send_file(large.clone()).unwrap();
    next(&server, "receiving").await;
    link.abort();
    assert_eq!(next(&client, "closed").await.value, "interrupted");
    assert_eq!(next(&server, "closed").await.value, "interrupted");

    // Hanging up on purpose mid-transfer is a clean close on both sides.
    let server = serve();
    let client = dial(next(&server, "listening").await.value);
    next(&client, "connected").await;
    client.send_file(large.clone()).unwrap();
    let resumed = next(&server, "receiving").await.transferred;
    assert!(resumed > 0);
    client.disconnect();
    assert_eq!(next(&client, "closed").await.value, "");
    assert_eq!(next(&server, "closed").await.value, "");
    assert!(
        root.join("in")
            .join(easy_transmit_core::PARTIAL_DIR)
            .exists()
    );

    let server = serve();
    let client = dial(next(&server, "listening").await.value);
    next(&client, "connected").await;
    client.send_file(large).unwrap();
    assert!(next(&client, "sending").await.transferred >= resumed);
    client.cancel_file();
    next(&client, "cancelled").await;
    next(&server, "peer_cancelled").await;
    assert_eq!(root.join("in").read_dir().unwrap().count(), 0);
}

#[tokio::test]
async fn an_empty_search_closes_without_an_error() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let phone = path(root, "phone");
    let mac_code = local_certificate(path(root, "mac")).unwrap();
    local_certificate(phone.clone()).unwrap();
    let search = TransferSession::discover(
        phone,
        mac_code,
        path(root, "in"),
        vec!["127.0.0.1:7357".into(), "nonsense".into()],
        vec!["8.8.8.8/24".into()],
        vec![],
    )
    .unwrap();
    assert_eq!(next(&search, "closed").await.value, "not_found");
}

#[tokio::test]
async fn a_new_connection_replaces_a_stale_session() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let mac = path(root, "mac");
    let phone = path(root, "phone");
    let mac_code = local_certificate(mac.clone()).unwrap();
    let phone_code = local_certificate(phone.clone()).unwrap();
    let server = TransferSession::new(
        mac,
        phone_code,
        path(root, "in"),
        "127.0.0.1:0".into(),
        true,
    )
    .unwrap();
    let addr = next(&server, "listening").await.value;
    let dial = || {
        TransferSession::new(
            phone.clone(),
            mac_code.clone(),
            path(root, "out"),
            addr.clone(),
            false,
        )
        .unwrap()
    };
    let first = dial();
    next(&server, "connected").await;
    next(&first, "connected").await;
    first.send_text("private words".into()).unwrap();
    next(&server, "text").await;
    let _second = dial();
    assert_eq!(next(&server, "closed").await.value, "interrupted");
    let lines = easy_transmit_ffi::take_diagnostics();
    assert!(lines.iter().any(|l| l.message.contains("stale session")));
    assert!(lines.iter().all(|l| !l.message.contains("private words")));
}

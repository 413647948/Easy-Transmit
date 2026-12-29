use std::{fs, path::Path, time::Duration};

use easy_transmit_ffi::{TransferEvent, TransferSession, local_certificate, peer_fingerprint};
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

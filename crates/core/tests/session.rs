use std::{fs, path::Path};

use easy_transmit_core::{Event, Identity, Session};
use tempfile::tempdir;
use tokio::net::{TcpListener, TcpStream};

async fn sessions(
    dir: &Path,
    wrong_client: bool,
    wrong_server: bool,
) -> (anyhow::Result<Session>, anyhow::Result<Session>) {
    let alice = Identity::create(&dir.join("alice")).unwrap();
    let bob = Identity::create(&dir.join("bob")).unwrap();
    let a = fs::read(dir.join("alice/public.der")).unwrap();
    let b = fs::read(dir.join("bob/public.der")).unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let client = TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (server, _) = listener.accept().await.unwrap();
    tokio::join!(
        alice.accept(server, if wrong_client { &a } else { &b }),
        bob.connect(client, if wrong_server { &b } else { &a }),
    )
}

#[tokio::test]
async fn neither_side_accepts_an_unpaired_device() {
    for (client, server) in [(true, false), (false, true)] {
        let dir = tempdir().unwrap();
        let (a, b) = sessions(dir.path(), client, server).await;
        assert!(a.is_err() && b.is_err());
    }
}

#[tokio::test]
async fn paired_peers_exchange_text() {
    let dir = tempdir().unwrap();
    let (a, b) = sessions(dir.path(), false, false).await;
    let (mut a_tx, a_rx) = a.unwrap().split();
    let (mut b_tx, b_rx) = b.unwrap().split();
    a_tx.text("你好，Android").await.unwrap();
    b_tx.text("你好，Mac").await.unwrap();
    a_tx.close().await.unwrap();
    b_tx.close().await.unwrap();
    let mut events = Vec::new();
    a_rx.run(|event| events.push(event)).await.unwrap();
    b_rx.run(|event| events.push(event)).await.unwrap();
    assert_eq!(
        events,
        [
            Event::Text("你好，Mac".into()),
            Event::Text("你好，Android".into())
        ]
    );
}

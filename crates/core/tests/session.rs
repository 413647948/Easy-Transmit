use std::{fs, path::Path};

use easy_transmit_core::{CancellationToken, Event, Identity, Outcome, Session};
use tempfile::tempdir;
use tokio::net::{TcpListener, TcpStream};

fn identity(dir: &Path) -> Identity {
    if dir.exists() {
        Identity::load(dir).unwrap()
    } else {
        Identity::create(dir).unwrap()
    }
}

async fn sessions(
    dir: &Path,
    wrong_client: bool,
    wrong_server: bool,
) -> (anyhow::Result<Session>, anyhow::Result<Session>) {
    let alice = identity(&dir.join("alice"));
    let bob = identity(&dir.join("bob"));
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
    a_rx.run(dir.path(), |event| events.push(event))
        .await
        .unwrap();
    b_rx.run(dir.path(), |event| events.push(event))
        .await
        .unwrap();
    assert_eq!(
        events,
        [
            Event::Text("你好，Mac".into()),
            Event::Text("你好，Android".into())
        ]
    );
}

#[tokio::test]
async fn concurrent_bidirectional_transfers_and_cancellation() {
    let dir = tempdir().unwrap();
    let (a, b) = sessions(dir.path(), false, false).await;
    let (mut a_tx, a_rx) = a.unwrap().split();
    let (mut b_tx, b_rx) = b.unwrap().split();
    let a_in = dir.path().join("a-in");
    let b_in = dir.path().join("b-in");
    let photo = dir.path().join("照片 1.png");
    let binary = dir.path().join("binary");
    let empty = dir.path().join("empty");
    let data: Vec<u8> = (0..1_234_567).map(|i| i as u8).collect();
    fs::write(&photo, &data).unwrap();
    fs::write(&binary, &data[..900_001]).unwrap();
    fs::write(&empty, []).unwrap();
    let cancel = CancellationToken::new();
    let active = CancellationToken::new();
    let mut events = vec![];
    let exchange = async {
        let result = a_tx.file(&photo, &cancel, |_| cancel.cancel()).await?;
        assert_eq!(result, Outcome::Cancelled);
        a_tx.text("still connected").await?;
        let (first, second) = tokio::try_join!(
            a_tx.file(&photo, &active, |_| {}),
            b_tx.file(&binary, &active, |_| {}),
        )?;
        assert_eq!((first, second), (Outcome::Saved, Outcome::Saved));
        assert_eq!(b_tx.file(&empty, &active, |_| {}).await?, Outcome::Saved);
        fs::write(&photo, b"new contents")?;
        assert_eq!(
            a_tx.file(&photo, &active, |_| {}).await?,
            Outcome::AlreadyExists
        );
        a_tx.close().await?;
        b_tx.close().await
    };
    tokio::try_join!(
        exchange,
        a_rx.run(&a_in, |_| {}),
        b_rx.run(&b_in, |e| events.push(e))
    )
    .unwrap();
    assert!(events.contains(&Event::Cancelled));
    assert!(events.contains(&Event::Text("still connected".into())));
    assert_eq!(fs::read(b_in.join("照片 1.png")).unwrap(), data);
    assert_eq!(fs::read(a_in.join("binary")).unwrap(), data[..900_001]);
    assert_eq!(fs::metadata(a_in.join("empty")).unwrap().len(), 0);
    assert_eq!(b_in.read_dir().unwrap().count(), 1);
}

#[tokio::test]
async fn disconnect_keeps_partial_file_and_resume_finishes_it() {
    let dir = tempdir().unwrap();
    let source = dir.path().join("interrupted");
    let inbox = dir.path().join("inbox");
    let data = vec![42; 2_000_000];
    fs::write(&source, &data).unwrap();

    let (a, b) = sessions(dir.path(), false, false).await;
    let (mut a_tx, a_rx) = a.unwrap().split();
    let (_b_tx, b_rx) = b.unwrap().split();
    let received_chunk = CancellationToken::new();
    let disconnect = async {
        let active = CancellationToken::new();
        tokio::select! {
            _ = received_chunk.cancelled() => {}
            result = a_tx.file(&source, &active, |_| {}) => panic!("unexpected send result: {result:?}"),
            result = a_rx.run(dir.path(), |_| {}) => panic!("unexpected receive result: {result:?}"),
        }
        drop(a_tx);
    };
    let (_, result) = tokio::join!(
        disconnect,
        b_rx.run(&inbox, |event| {
            if let Event::Receiving(_) = event {
                received_chunk.cancel();
            }
        })
    );
    assert!(result.is_err());
    assert!(!inbox.join("interrupted").exists());
    let partial = inbox.join(".easy-partial/interrupted");
    let kept = fs::metadata(&partial).unwrap().len();
    assert!(kept > 0 && kept < data.len() as u64);

    let (a, b) = sessions(dir.path(), false, false).await;
    let (mut a_tx, a_rx) = a.unwrap().split();
    let (b_tx, b_rx) = b.unwrap().split();
    let resumed = CancellationToken::new();
    let mut saw_resume = false;
    let send = async {
        let outcome = a_tx
            .file(&source, &CancellationToken::new(), |progress| {
                if progress.transferred < progress.total && progress.transferred == kept {
                    resumed.cancel();
                }
            })
            .await?;
        assert_eq!(outcome, Outcome::Saved);
        a_tx.close().await?;
        b_tx.close().await
    };
    tokio::try_join!(
        send,
        a_rx.run(dir.path(), |_| {}),
        b_rx.run(&inbox, |event| {
            if let Event::Receiving(progress) = event
                && progress.transferred == kept
            {
                saw_resume = true;
            }
        })
    )
    .unwrap();
    assert!(saw_resume);
    assert_eq!(fs::read(inbox.join("interrupted")).unwrap(), data);
    assert!(!partial.exists());
}

#[tokio::test]
#[ignore = "requires at least 10 GiB free disk space; run with --release --ignored"]
async fn ten_gib_over_tls() {
    use std::io::{Seek, SeekFrom, Write};
    const SIZE: u64 = 10 * 1024 * 1024 * 1024;
    let dir = tempdir().unwrap();
    let (a, b) = sessions(dir.path(), false, false).await;
    let (mut tx, a_rx) = a.unwrap().split();
    let (b_tx, b_rx) = b.unwrap().split();
    let source = dir.path().join("large.bin");
    let inbox = dir.path().join("inbox");
    let mut file = fs::File::create(&source).unwrap();
    for offset in [0, (1 << 32) - 2, SIZE - 4] {
        file.seek(SeekFrom::Start(offset)).unwrap();
        file.write_all(&offset.to_be_bytes()[4..]).unwrap();
    }
    drop(file);
    let transfer = async {
        let mut sent = 0;
        let result = tx
            .file(&source, &CancellationToken::new(), |p| sent = p.transferred)
            .await?;
        assert_eq!(sent, SIZE);
        assert_eq!(result, Outcome::Saved);
        tx.close().await?;
        b_tx.close().await
    };
    tokio::try_join!(
        transfer,
        a_rx.run(dir.path(), |_| {}),
        b_rx.run(&inbox, |_| {})
    )
    .unwrap();
    let digest = |path| {
        blake3::Hasher::new()
            .update_reader(fs::File::open(path).unwrap())
            .unwrap()
            .finalize()
    };
    let received = inbox.join("large.bin");
    assert_eq!(fs::metadata(&received).unwrap().len(), SIZE);
    assert_eq!(digest(source), digest(received));
}

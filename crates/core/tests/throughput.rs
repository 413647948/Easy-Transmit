use std::{fs, io::Write, time::Instant};

use easy_transmit_core::{CancellationToken, Identity, Outcome};
use tokio::net::{TcpListener, TcpStream};

// Measures the transport itself over loopback TCP + TLS, including disk I/O.
// Real Wi-Fi and USB links are usually slower than this figure.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "benchmark; run with --release --ignored --nocapture"]
async fn loopback_throughput() {
    let mib: usize = std::env::var("EASY_TRANSMIT_BENCH_MIB")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(512);
    let dir = tempfile::tempdir().unwrap();
    let alice = Identity::create(&dir.path().join("alice")).unwrap();
    let bob = Identity::create(&dir.path().join("bob")).unwrap();
    let source = dir.path().join("bench.bin");
    let inbox = dir.path().join("inbox");
    let block: Vec<u8> = (0..1 << 20)
        .map(|i: u32| (i.wrapping_mul(2654435761) >> 24) as u8)
        .collect();
    let mut file = fs::File::create(&source).unwrap();
    for _ in 0..mib {
        file.write_all(&block).unwrap();
    }
    drop(file);

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let started = Instant::now();
    let client = TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (server, _) = listener.accept().await.unwrap();
    let (a, b) = tokio::try_join!(
        alice.accept(server, bob.public_certificate()),
        bob.connect(client, alice.public_certificate()),
    )
    .unwrap();
    let handshake = started.elapsed();
    let (a_tx, a_rx) = a.split();
    let (mut b_tx, b_rx) = b.split();
    let receiver = tokio::spawn(async move { a_rx.run(&inbox, |_| {}).await });
    let replies =
        tokio::spawn(async move { b_rx.run(std::path::Path::new("unused"), |_| {}).await });

    let started = Instant::now();
    let outcome = b_tx
        .file(&source, &CancellationToken::new(), |_| {})
        .await
        .unwrap();
    let elapsed = started.elapsed();
    assert_eq!(outcome, Outcome::Saved);
    b_tx.close().await.unwrap();
    a_tx.close().await.unwrap();
    receiver.await.unwrap().unwrap();
    replies.await.unwrap().unwrap();
    println!(
        "handshake {:.1} ms, {mib} MiB in {:.2} s = {:.0} MiB/s",
        handshake.as_secs_f64() * 1000.0,
        elapsed.as_secs_f64(),
        mib as f64 / elapsed.as_secs_f64()
    );
}

use std::{fs, process::Stdio, time::Duration};

use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    process::Command,
    time::timeout,
};

#[tokio::test]
async fn two_terminals_transfer_and_exit_on_eof() {
    timeout(Duration::from_secs(15), async {
        let dir = tempfile::tempdir().unwrap();
        let cli = || {
            let mut command = Command::new(env!("CARGO_BIN_EXE_easy-transmit"));
            command
                .current_dir(dir.path())
                .stdin(Stdio::piped())
                .stdout(Stdio::piped());
            command
        };
        for name in ["a", "b"] {
            let output = cli().args(["init", name]).output().await.unwrap();
            assert!(output.status.success());
            let cert = format!("{name}/public.der");
            let check = cli().args(["fingerprint", &cert]).output().await.unwrap();
            assert!(check.status.success());
            assert!(output.stdout.ends_with(&check.stdout));
        }
        let mut server = cli()
            .args([
                "listen",
                "--bind",
                "127.0.0.1:0",
                "--identity",
                "a",
                "--peer",
                "b/public.der",
                "--inbox",
                "received",
            ])
            .spawn()
            .unwrap();
        let mut lines = BufReader::new(server.stdout.take().unwrap()).lines();
        let banner = lines.next_line().await.unwrap().unwrap();
        let address = banner.strip_prefix("等待连接：").unwrap();
        let mut client = cli()
            .args([
                "connect",
                address,
                "--identity",
                "b",
                "--peer",
                "a/public.der",
            ])
            .spawn()
            .unwrap();
        fs::write(dir.path().join("测试 file"), b"hello\0world").unwrap();
        client
            .stdin
            .take()
            .unwrap()
            .write_all("你好\n/send 测试 file\n".as_bytes())
            .await
            .unwrap();
        let output = client.wait_with_output().await.unwrap();
        assert!(output.status.success());
        assert!(
            String::from_utf8(output.stdout)
                .unwrap()
                .contains("对方已校验并保存")
        );
        let mut log = Vec::new();
        while let Some(line) = lines.next_line().await.unwrap() {
            log.push(line);
        }
        assert!(log.iter().any(|line| line.contains("你好")));
        assert!(server.wait().await.unwrap().success());
        assert_eq!(
            fs::read(dir.path().join("received/测试 file")).unwrap(),
            b"hello\0world"
        );
    })
    .await
    .expect("CLI round trip timed out");
}

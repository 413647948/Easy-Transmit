use std::{
    fs,
    io::{self, BufRead},
    net::SocketAddr,
    path::PathBuf,
    time::Duration,
};

use anyhow::{Context, Result};
use clap::{Args, Parser, Subcommand};
use easy_transmit_core::{Event, Identity, Sender, certificate_fingerprint};
use tokio::{
    net::{TcpListener, TcpStream},
    sync::mpsc,
    time::timeout,
};

#[derive(Parser)]
#[command(version, about = "Easy-Transmit · 与已配对设备加密互传")]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// 新建本机身份目录，只分享 public.der
    Init { directory: PathBuf },
    /// 显示公钥证书指纹，配对前请与对方核对
    Fingerprint { certificate: PathBuf },
    /// 等待一台已配对的设备
    Listen {
        #[arg(long, default_value = "127.0.0.1:7357")]
        bind: SocketAddr,
        #[command(flatten)]
        options: Options,
    },
    /// 连接已配对的设备
    Connect {
        address: SocketAddr,
        #[command(flatten)]
        options: Options,
    },
}

#[derive(Args)]
struct Options {
    /// 本机身份目录
    #[arg(long)]
    identity: PathBuf,
    /// 已核对过的对方 public.der 文件
    #[arg(long)]
    peer: PathBuf,
}

impl Options {
    fn credentials(&self) -> Result<(Identity, Vec<u8>)> {
        let local = Identity::load(&self.identity).context("无法读取本机身份")?;
        let peer = fs::read(&self.peer).context("无法读取对方证书")?;
        Ok((local, peer))
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let session = match Cli::parse().command {
        Command::Init { directory } => {
            let local = Identity::create(&directory)?;
            println!("本机指纹：{}", local.fingerprint());
            return Ok(());
        }
        Command::Fingerprint { certificate } => {
            println!("{}", certificate_fingerprint(&fs::read(certificate)?));
            return Ok(());
        }
        Command::Listen { bind, options } => {
            let (identity, peer) = options.credentials()?;
            let listener = TcpListener::bind(bind).await?;
            println!("等待连接：{}", listener.local_addr()?);
            loop {
                let (socket, _) = listener.accept().await?;
                match identity.accept(socket, &peer).await {
                    Ok(session) => break session,
                    Err(error) => eprintln!("已拒绝连接：{error}"),
                }
            }
        }
        Command::Connect { address, options } => {
            let (identity, peer) = options.credentials()?;
            let socket = timeout(Duration::from_secs(10), TcpStream::connect(address)).await??;
            identity.connect(socket, &peer).await?
        }
    };
    println!("已连接。输入文字发送，/quit 退出。");
    let (sender, receiver) = session.split();
    tokio::select! {
        result = receiver.run(|event| match event {
            Event::Text(text) => println!("对方：{text:?}"),
        }) => result,
        result = send_loop(sender) => result,
        result = tokio::signal::ctrl_c() => Ok(result?),
    }
}

async fn send_loop(mut sender: Sender) -> Result<()> {
    // A blocked terminal read must not keep the async runtime alive after a disconnect.
    let (tx, mut rx) = mpsc::channel(8);
    std::thread::spawn(move || {
        for line in io::stdin().lock().lines() {
            if tx.blocking_send(line).is_err() {
                break;
            }
        }
    });
    while let Some(line) = rx.recv().await {
        let line = line?;
        match line.as_str() {
            "/quit" => break,
            text => sender.text(text).await?,
        }
    }
    sender.close().await
}

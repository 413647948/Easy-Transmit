use std::{
    fs,
    io::{self, BufRead},
    net::SocketAddr,
    path::PathBuf,
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use clap::{Args, Parser, Subcommand};
use easy_transmit_core::{
    CancellationToken, Event, Identity, Outcome, Progress, Sender, Session, UsbTunnel,
    certificate_fingerprint,
};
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
    /// 通过 USB 数据线和 adb 等待一台已配对的 Android 设备
    Usb {
        #[arg(long, default_value_t = 7357, value_parser = clap::value_parser!(u16).range(1..))]
        port: u16,
        /// 连接了多台设备时指定 adb 序列号
        #[arg(long)]
        serial: Option<String>,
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
    /// 自动接收已配对设备文件的目录，不覆盖同名文件
    #[arg(long, default_value = "inbox")]
    inbox: PathBuf,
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
    // Held until the session ends; dropping it removes the adb mapping.
    let mut _tunnel = None;
    let (session, inbox) = match Cli::parse().command {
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
            (accept(&listener, &identity, &peer).await?, options.inbox)
        }
        Command::Usb {
            port,
            serial,
            options,
        } => {
            let (identity, peer) = options.credentials()?;
            let listener = TcpListener::bind(("127.0.0.1", port)).await?;
            let tunnel = UsbTunnel::open(serial.as_deref(), &[port])?;
            println!(
                "USB 通道已就绪（{}）。请在手机上通过 USB 连接 127.0.0.1:{port}",
                tunnel.device().model
            );
            _tunnel = Some(tunnel);
            let session = tokio::select! {
                session = accept(&listener, &identity, &peer) => session?,
                result = tokio::signal::ctrl_c() => return Ok(result?),
            };
            (session, options.inbox)
        }
        Command::Connect { address, options } => {
            let (identity, peer) = options.credentials()?;
            let socket = timeout(Duration::from_secs(10), TcpStream::connect(address)).await??;
            (identity.connect(socket, &peer).await?, options.inbox)
        }
    };
    println!("已连接。文件将自动保存至 {inbox:?}。");
    println!("输入文字发送，/send 文件路径 发送文件，发送中按 Ctrl+C 取消，/quit 退出。");
    let (sender, receiver) = session.split();
    let mut report = reporter("接收");
    tokio::select! {
        result = receiver.run(&inbox, |event| match event {
            Event::Text(text) => println!("对方：{text:?}"),
            Event::Clipboard(text) => println!("收到剪切板（{} 字节）", text.len()),
            Event::Receiving(p) => report(p),
            Event::Received(path) => println!("已校验并保存：{path:?}"),
            Event::Cancelled => println!("对方已取消发送"),
        }) => result,
        result = send_loop(sender) => result,
    }
}

async fn accept(listener: &TcpListener, identity: &Identity, peer: &[u8]) -> Result<Session> {
    loop {
        let (socket, _) = listener.accept().await?;
        match identity.accept(socket, peer).await {
            Ok(session) => return Ok(session),
            Err(error) => eprintln!("已拒绝连接：{error}"),
        }
    }
}

fn reporter(label: &'static str) -> impl FnMut(Progress) {
    let mut last = Instant::now();
    move |p| {
        if last.elapsed() >= Duration::from_millis(500) || p.transferred == p.total {
            eprintln!("{label}：{} / {} 字节", p.transferred, p.total);
            last = Instant::now();
        }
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
    loop {
        let line = tokio::select! {
            line = rx.recv() => match line { Some(line) => line?, None => break },
            result = tokio::signal::ctrl_c() => { result?; break; }
        };
        match line.as_str() {
            "/quit" => break,
            text if text.starts_with("/send ") => {
                let path = PathBuf::from(&text[6..]);
                if !path.is_file() {
                    eprintln!("找不到普通文件：{path:?}");
                    continue;
                }
                let cancel = CancellationToken::new();
                let transfer = sender.file(&path, &cancel, reporter("发送"));
                tokio::pin!(transfer);
                let outcome = tokio::select! {
                    result = &mut transfer => result?,
                    result = tokio::signal::ctrl_c() => {
                        result?;
                        cancel.cancel();
                        transfer.await?
                    }
                };
                match outcome {
                    Outcome::Saved => println!("对方已校验并保存：{path:?}"),
                    Outcome::Cancelled => println!("已取消发送"),
                    Outcome::AlreadyExists => eprintln!("对方已有同名文件，未覆盖：{path:?}"),
                    Outcome::Suspended => break,
                }
            }
            text => sender.text(text).await?,
        }
    }
    sender.close().await
}

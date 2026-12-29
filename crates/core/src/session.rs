use anyhow::{Result, bail};
use tokio::{
    io::{self, ReadHalf, WriteHalf},
    net::TcpStream,
};
use tokio_rustls::TlsStream;

use crate::{Session, wire};

type Stream = TlsStream<TcpStream>;

pub struct Sender {
    writer: WriteHalf<Stream>,
}

pub struct Receiver {
    reader: ReadHalf<Stream>,
    body: Vec<u8>,
}

#[derive(Debug, PartialEq)]
pub enum Event {
    Text(String),
}

impl Session {
    pub fn split(self) -> (Sender, Receiver) {
        let (reader, writer) = io::split(self.0);
        (
            Sender { writer },
            Receiver {
                reader,
                body: Vec::new(),
            },
        )
    }
}

impl Sender {
    pub async fn text(&mut self, text: &str) -> Result<()> {
        wire::write(&mut self.writer, wire::TEXT, text.as_bytes()).await
    }

    pub async fn close(mut self) -> Result<()> {
        wire::write(&mut self.writer, wire::CLOSE, &[]).await
    }
}

impl Receiver {
    /// Drive this loop continuously. On error, discard both halves of the session.
    pub async fn run(mut self, mut on_event: impl FnMut(Event)) -> Result<()> {
        loop {
            let op = wire::read(&mut self.reader, &mut self.body).await?;
            match op {
                wire::TEXT => on_event(Event::Text(std::str::from_utf8(&self.body)?.to_owned())),
                wire::CLOSE if self.body.is_empty() => return Ok(()),
                _ => bail!("invalid frame: {op}"),
            }
        }
    }
}

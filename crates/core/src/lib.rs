//! Easy-Transmit's paired, point-to-point transport.

pub mod diagnostics;
mod discovery;
mod file;
mod pairing;
mod session;
mod usb;
mod wire;

pub use discovery::{Network, Search, TRANSFER_PORT, find, respond};
pub use file::{Outcome, PARTIAL_DIR, Progress, check_source};
pub use pairing::{Identity, Session};
pub use session::{Event, Receiver, Sender, is_interruption};
pub use tokio_util::sync::CancellationToken;
pub use usb::{UsbDevice, UsbTunnel};

pub const PROTOCOL_VERSION: u32 = 3;

/// Compare this value on the two devices before trusting a public certificate.
pub fn certificate_fingerprint(der: &[u8]) -> String {
    blake3::hash(der).to_hex().to_string()
}

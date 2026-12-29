//! Easy-Transmit's paired, point-to-point transport.

mod file;
mod pairing;
mod session;
mod wire;

pub use file::{Outcome, Progress};
pub use pairing::{Identity, Session};
pub use session::{Event, Receiver, Sender};
pub use tokio_util::sync::CancellationToken;

pub const PROTOCOL_VERSION: u32 = 1;

/// Compare this value on the two devices before trusting a public certificate.
pub fn certificate_fingerprint(der: &[u8]) -> String {
    blake3::hash(der).to_hex().to_string()
}

use std::{fs, path::Path};

use base64::prelude::*;
use easy_transmit_core::Identity;

mod hub;
mod invitation;
mod session;
mod usb;
pub use hub::TransferHub;
pub use invitation::{PairingClient, PairingHost, PairingInfo, parse_invitation};
pub use session::{TransferEvent, TransferSession, rename_duplicate_files};
pub use usb::UsbLink;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum TransferError {
    #[error("{detail}")]
    Failed { detail: String },
}

impl TransferError {
    fn new(message: impl ToString) -> Self {
        Self::Failed {
            detail: message.to_string(),
        }
    }
}

#[uniffi::export]
pub fn local_certificate(identity_dir: String) -> Result<String, TransferError> {
    let dir = Path::new(&identity_dir);
    let identity = if dir.try_exists().map_err(TransferError::new)? {
        Identity::load(dir)
    } else {
        if let Some(parent) = dir.parent() {
            fs::create_dir_all(parent).map_err(TransferError::new)?;
        }
        Identity::create(dir)
    }
    .map_err(TransferError::new)?;
    Ok(BASE64_STANDARD.encode(identity.public_certificate()))
}

pub(crate) fn decode_peer(certificate: &str) -> Result<Vec<u8>, TransferError> {
    if certificate.len() > 4096 {
        return Err(TransferError::new("配对码过长"));
    }
    let compact: String = certificate.split_whitespace().collect();
    let der = BASE64_STANDARD
        .decode(compact)
        .map_err(|_| TransferError::new("配对码格式错误"))?;
    Identity::validate_peer_certificate(&der).map_err(|_| TransferError::new("无效的配对证书"))?;
    Ok(der)
}

#[uniffi::export]
pub fn peer_fingerprint(certificate: String) -> Result<String, TransferError> {
    Ok(easy_transmit_core::certificate_fingerprint(&decode_peer(
        &certificate,
    )?))
}

#[uniffi::export]
pub fn protocol_version() -> u32 {
    easy_transmit_core::PROTOCOL_VERSION
}

#[uniffi::export]
pub fn certificate_fingerprint(der: Vec<u8>) -> String {
    easy_transmit_core::certificate_fingerprint(&der)
}

#[derive(uniffi::Record)]
pub struct DiagnosticLine {
    pub time_ms: u64,
    pub warning: bool,
    pub area: String,
    pub message: String,
}

/// Drain the transport's recent diagnostic lines. They never contain chat
/// text, file contents or names, keys, or invitation secrets.
#[uniffi::export]
pub fn take_diagnostics() -> Vec<DiagnosticLine> {
    easy_transmit_core::diagnostics::take()
        .into_iter()
        .map(|line| DiagnosticLine {
            time_ms: line.time,
            warning: line.warning,
            area: line.area.into(),
            message: line.message,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exposes_core_protocol_version() {
        assert_eq!(protocol_version(), easy_transmit_core::PROTOCOL_VERSION);
    }

    #[test]
    fn forwards_binary_certificate_bytes_unchanged() {
        let der = [0x30, 0x00, 0x80, 0xff];
        assert_eq!(
            certificate_fingerprint(der.to_vec()),
            easy_transmit_core::certificate_fingerprint(&der)
        );
    }
}

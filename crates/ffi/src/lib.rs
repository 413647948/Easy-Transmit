uniffi::setup_scaffolding!();

#[uniffi::export]
pub fn protocol_version() -> u32 {
    easy_transmit_core::PROTOCOL_VERSION
}

#[uniffi::export]
pub fn certificate_fingerprint(der: Vec<u8>) -> String {
    easy_transmit_core::certificate_fingerprint(&der)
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

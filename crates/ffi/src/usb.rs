use std::sync::{Arc, Mutex};

use easy_transmit_core::UsbTunnel;

use crate::TransferError;

/// USB tunnel for the listening side. Both calls block on adb, so keep them
/// off the UI thread.
#[derive(uniffi::Object)]
pub struct UsbLink {
    model: String,
    tunnel: Mutex<Option<UsbTunnel>>,
}

#[uniffi::export]
impl UsbLink {
    #[uniffi::constructor]
    pub fn new(ports: Vec<u16>) -> Result<Arc<Self>, TransferError> {
        let tunnel =
            UsbTunnel::open(None, &ports).map_err(|e| TransferError::new(format!("{e:#}")))?;
        Ok(Arc::new(Self {
            model: tunnel.device().model.clone(),
            tunnel: Mutex::new(Some(tunnel)),
        }))
    }

    pub fn model(&self) -> String {
        self.model.clone()
    }

    pub fn shutdown(&self) {
        let tunnel = self.tunnel.lock().unwrap().take();
        drop(tunnel);
    }
}

//! USB transport through `adb reverse`. The phone dials its own loopback port
//! and adb carries the bytes to this computer. The usual mutually
//! authenticated TLS session runs inside, so the cable grants no trust.

use std::{
    env,
    io::Read,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};

const ADB_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone, PartialEq)]
pub struct UsbDevice {
    pub serial: String,
    pub model: String,
}

pub struct UsbTunnel {
    adb: PathBuf,
    device: UsbDevice,
    ports: Vec<u16>,
}

impl UsbTunnel {
    /// Map each port on the phone's loopback interface to the same port here.
    /// Without a serial, exactly one authorized USB device must be attached.
    pub fn open(serial: Option<&str>, ports: &[u16]) -> Result<Self> {
        Self::open_with(find_adb()?, serial, ports)
    }

    pub fn open_with(adb: PathBuf, serial: Option<&str>, ports: &[u16]) -> Result<Self> {
        ensure!(!ports.contains(&0), "USB 通道需要固定端口");
        let listing = run(&adb, &["devices", "-l"])?;
        let device = choose(&listing, serial)?;
        let mut tunnel = Self {
            adb,
            device,
            ports: Vec::new(),
        };
        for &port in ports {
            let spec = format!("tcp:{port}");
            run(
                &tunnel.adb,
                &["-s", &tunnel.device.serial, "reverse", &spec, &spec],
            )
            .context("无法建立 USB 通道")?;
            tunnel.ports.push(port);
        }
        Ok(tunnel)
    }

    pub fn device(&self) -> &UsbDevice {
        &self.device
    }
}

impl Drop for UsbTunnel {
    fn drop(&mut self) {
        for port in &self.ports {
            // The cable may already be unplugged, which removes the mapping too.
            let _ = run(
                &self.adb,
                &[
                    "-s",
                    &self.device.serial,
                    "reverse",
                    "--remove",
                    &format!("tcp:{port}"),
                ],
            );
        }
    }
}

fn find_adb() -> Result<PathBuf> {
    if let Some(path) = env::var_os("EASY_TRANSMIT_ADB") {
        return Ok(path.into());
    }
    let mut candidates: Vec<PathBuf> = ["ANDROID_HOME", "ANDROID_SDK_ROOT"]
        .iter()
        .filter_map(env::var_os)
        .map(|sdk| PathBuf::from(sdk).join("platform-tools/adb"))
        .collect();
    if let Some(path) = env::var_os("PATH") {
        candidates.extend(
            env::split_paths(&path)
                .filter(|dir| dir.is_absolute())
                .map(|dir| dir.join("adb")),
        );
    }
    // Apps launched from Finder do not inherit the shell's PATH.
    if let Some(home) = env::var_os("HOME").map(PathBuf::from) {
        candidates.push(home.join("Library/Android/sdk/platform-tools/adb"));
        candidates.push(home.join("Android/Sdk/platform-tools/adb"));
    }
    candidates.push("/opt/homebrew/bin/adb".into());
    candidates.push("/usr/local/bin/adb".into());
    candidates
        .into_iter()
        .find(|path| path.is_file())
        .context("找不到 adb，请先安装 Android platform-tools")
}

fn choose(listing: &str, serial: Option<&str>) -> Result<UsbDevice> {
    let mut ready = Vec::new();
    let mut unauthorized = false;
    for line in listing.lines() {
        let mut fields = line.split_whitespace();
        let (Some(id), Some(state)) = (fields.next(), fields.next()) else {
            continue;
        };
        let details: Vec<&str> = fields.collect();
        // Skip emulators and wireless debugging so the data really uses the cable.
        let wireless = id.starts_with("emulator-") || id.contains(':') || id.contains("._adb");
        if line.starts_with("List of") || line.starts_with('*') || wireless {
            continue;
        }
        if serial.is_some_and(|wanted| wanted != id) {
            continue;
        }
        match state {
            "device" => ready.push(UsbDevice {
                serial: id.into(),
                model: details
                    .iter()
                    .find_map(|d| d.strip_prefix("model:"))
                    .unwrap_or(id)
                    .replace('_', " "),
            }),
            "unauthorized" => unauthorized = true,
            _ => {}
        }
    }
    match ready.len() {
        1 => Ok(ready.remove(0)),
        0 if unauthorized => bail!("请在手机上允许这台电脑进行 USB 调试"),
        0 => bail!("未找到 USB 设备，请连接数据线并开启 USB 调试"),
        _ => bail!("检测到多台 USB 设备，请只连接一台手机"),
    }
}

fn run(adb: &Path, args: &[&str]) -> Result<String> {
    let mut child = Command::new(adb)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .context("无法启动 adb")?;
    // Drain both pipes so a chatty adb cannot block on a full buffer.
    let drain = |mut pipe: Box<dyn Read + Send>| {
        let (tx, rx) = std::sync::mpsc::channel();
        thread::spawn(move || {
            let mut bytes = Vec::new();
            let _ = pipe.read_to_end(&mut bytes);
            let _ = tx.send(String::from_utf8_lossy(&bytes).into_owned());
        });
        rx
    };
    let stdout = drain(Box::new(child.stdout.take().context("no stdout")?));
    let stderr = drain(Box::new(child.stderr.take().context("no stderr")?));
    let deadline = Instant::now() + ADB_TIMEOUT;
    let status = loop {
        if let Some(status) = child.try_wait()? {
            break status;
        }
        if Instant::now() > deadline {
            let _ = child.kill();
            let _ = child.wait();
            bail!("adb 响应超时");
        }
        thread::sleep(Duration::from_millis(20));
    };
    let collect = |rx: std::sync::mpsc::Receiver<String>| {
        rx.recv_timeout(Duration::from_secs(1)).unwrap_or_default()
    };
    if !status.success() {
        bail!("adb 执行失败：{}", collect(stderr).trim());
    }
    Ok(collect(stdout))
}

#[cfg(test)]
mod tests {
    use super::*;

    const PHONE: &str =
        "R58M123 device usb:1-1 product:o1s model:SM_G9910 device:o1s transport_id:1\n";

    #[test]
    fn picks_the_only_authorized_cable_device() {
        let listing = format!(
            "List of devices attached\nemulator-5554 device product:sdk model:sdk\n\
             192.168.1.5:5555 device model:Wifi\nadb-XYZ._adb-tls-connect._tcp device model:W\n{PHONE}\n"
        );
        let device = choose(&listing, None).unwrap();
        assert_eq!(device.serial, "R58M123");
        assert_eq!(device.model, "SM G9910");
    }

    #[test]
    fn explains_missing_unauthorized_and_ambiguous_devices() {
        let error = |listing: &str| choose(listing, None).unwrap_err().to_string();
        assert!(error("List of devices attached\n\n").contains("未找到"));
        assert!(error("ABC unauthorized usb:1-1 transport_id:2\n").contains("允许"));
        let two = format!("{PHONE}DEF456 device usb:1-2 model:Pixel\n");
        assert!(error(&two).contains("多台"));
        assert_eq!(choose(&two, Some("DEF456")).unwrap().model, "Pixel");
    }
}

# Easy-Transmit

安卓手机与 Mac 电脑之间的文件高速互传，使用 Rust 开发。

当前是 **M0 / M1 命令行原型**。两个终端可以直连、互发文本和文件，不需要账号、互联网或中转服务器。已提供 Swift / Kotlin 绑定示例，尚无可安装的 macOS 或 Android 应用。

## 在一台电脑上试用

需要 [rustup](https://rustup.rs/)、C/C++ 编译工具和 CMake。首次构建需要下载依赖。在仓库根目录执行：

```sh
cargo build --locked --release -p easy-transmit
./target/release/easy-transmit init .easy-transmit
./target/release/easy-transmit init target/peer
```

`init` 只执行一次，不会覆盖已有身份。保持两个终端都在仓库根目录。

终端 A：

```sh
./target/release/easy-transmit listen \
  --identity .easy-transmit --peer target/peer/public.der --inbox inbox/a
```

终端 B：

```sh
./target/release/easy-transmit connect 127.0.0.1:7357 \
  --identity target/peer --peer .easy-transmit/public.der --inbox inbox/b
```

连接后，在任一端输入文字并回车。输入 `/send README.md` 发送本仓库的说明文件，接收端校验成功后会显示保存路径。路径可以包含空格，不要加引号。发送中按 `Ctrl+C` 取消当前文件，输入 `/quit` 结束会话。两端可以同时发送，每个方向一次传一个文件。

## 在两台电脑之间连接

1. 在两端分别运行 `init`，把身份保存在各自的私有目录。**只交换 `public.der`，不要发送 `identity.key` 或整个目录。** 原型用本地文件存储私钥，尚未接入系统密钥库。
2. 对收到的证书运行 `easy-transmit fingerprint 对方证书.der`，通过可信渠道与对方 `init` 输出的完整指纹核对。将核对过的文件传给 `--peer`，将本机身份目录传给 `--identity`。重新生成身份后需要重新核对。
3. 监听方默认只接受本机连接。局域网试用时加上 `--bind 192.168.1.10:7357`，将示例 IP 换成监听方实际的局域网地址。另一端用相同地址运行 `connect`。确保两端网络可互访，并允许局域网和防火墙访问。

连接使用 TLS 1.3 双向认证，双方都校验指定证书。只与信任的设备配对：会话期间自动接收文件，**请指定独立的 `--inbox` 目录**，当前没有接收配额或逐文件确认。示例中的 `target/peer` 仅用于本机体验，`cargo clean` 会删除它。

## 传输行为

- 单条 TCP 连接，协议 v1 使用 1 字节类型和 4 字节大端长度，单帧载荷最大 256 KiB。文件大小使用 64 位字节数，按块读写，不将整个文件载入内存。
- 只接受 UTF-8 单文件名，不接受路径。接收端先写同目录临时文件，检查长度与完整文件的 BLAKE3 摘要，刷盘后以不覆盖方式保存，再回复成功。已有同名文件时拒绝传输。
- 取消或检测到断线时丢弃未完成的临时文件。强制终止进程可能遗留临时文件。暂不支持断点续传、自动发现、扫码配对或文件夹传输。

## 开发与验证

- [`crates/core`](crates/core)：设备身份、TLS 会话、分帧和文件传输。
- [`tools/cli`](tools/cli)：命令行交互和双进程集成测试。
- [`crates/ffi`](crates/ffi/README.md)：UniFFI 生成 Swift / Kotlin 绑定的步骤，目前只导出协议版本与证书指纹。

```sh
cargo fmt --all -- --check
cargo clippy --locked --workspace --all-targets --all-features -- -D warnings
cargo test --locked --workspace

# 额外的大文件测试：临时目录建议至少有 21 GiB 可用空间。
# 通过本机 TCP + TLS 传输 10 GiB，再独立回读两份文件并比对 BLAKE3。
cargo test --locked --release -p easy-transmit-core --test session ten_gib_over_tls -- --ignored
```

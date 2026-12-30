# Easy-Transmit

安卓手机与 Mac 电脑之间的文件高速互传，使用 Rust 开发。

当前是 **M5 原生客户端原型**。macOS 使用 SwiftUI，Android 使用 Kotlin 和 Jetpack Compose，命令行和两端应用共用同一套 Rust 传输核心。传输只需要两台设备在局域网内能直接互访，不需要账号、互联网或中转服务器。

## Android 与 Mac 互传

这是供本地构建、联调的源码版本，尚未发布签名安装包。先按各自说明准备工具链，以下命令均从仓库根目录运行：

- [macOS 13+](apps/macos/README.md)：`./apps/macos/build.sh`，然后打开 `target/release/Easy-Transmit.app`。
- [Android 8.0+，ARM64](apps/android/README.md)：`./scripts/build-android.sh`，调试 APK 输出至 `apps/android/app/build/outputs/apk/debug/`。

1. **连接同一网络。** 可以使用同一个 Wi-Fi。没有路由器时，在 Android 点「热点」→「开启热点」，再从 Mac 的 Wi-Fi 菜单手动加入手机显示的网络。该热点不提供互联网，部分设备或系统策略可能不支持。按提示允许局域网访问和防火墙传入连接。
2. **首次配对。** Mac 点「扫码配对」，选择手机可访问的局域网 IPv4 地址。手机点「扫描 Mac 配对二维码」，核对 Mac 完整指纹再发送请求。Mac 上核对手机完整指纹，一致才允许配对。双方确认后自动尝试连接。二维码仅供一次请求，含核对时间在内有效期为 2 分钟，请勿分享截图。换网或超时后刷新二维码。
3. **互传。** 连接后可互发文字和文件。Mac 可把文件拖进窗口，或一次选择多个文件；Android 可从其他应用分享文字或文件到 Easy-Transmit。可信设备发来的文件会自动保存。Mac 可在访达中定位；Android 可从收件箱导出。发送方可取消当前文件，尚未发出的排队文件也会取消。使用本地热点时，请在传输结束后手动停止热点。

对话记录保存在本机，按已信任设备分开存放，重新打开后仍可查看最近 100 条文字和文件记录。忘记设备会删除与该设备的本地记录，不会删除已收到的文件。

再次连接时，在 Mac 选中手机并「开始监听」。手机会搜索已信任的 Mac，选择发现的地址再连接。发现服务只提供地址，不能代替证书认证。搜索不到时可刷新或手填 Mac 侧栏的局域网地址，例如 `192.168.1.23:7357`，不要填 `0.0.0.0` 或 `127.0.0.1`。

无法扫码时也可手动配对：双方复制本机配对码，通过已有渠道交换，粘贴到另一台设备。手动配对码是公开证书，不是密码或一次性验证码。对照两台屏幕上的完整指纹，一致后才确认信任，再按上述方式监听、连接。

请保持两端应用在前台运行。手机发送前会把所选文件复制到应用私有目录，需要预留额外空间。未连接时也可以先加入待发送文件；两端会按设备保存这份队列，重新打开后再连接即可继续发送。意外断开后会短暂重试；已经写下的部分会在重连后从断点继续，完成时仍校验整个文件。主动断开或取消当前文件不会续传这一次。断开后可以忘记设备；忘记会丢掉该设备尚未发出的队列，不会删除已收到的文件。暂不支持后台保活。协议已升到 v2，两端需要使用同一版本。

## 在一台电脑上试用命令行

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

## 在两台电脑之间使用命令行

1. 在两端分别运行 `init`，把身份保存在各自的私有目录。**只交换 `public.der`，不要发送 `identity.key` 或整个目录。** 原型用本地文件存储私钥，尚未接入系统密钥库。
2. 对收到的证书运行 `easy-transmit fingerprint 对方证书.der`，通过可信渠道与对方 `init` 输出的完整指纹核对。将核对过的文件传给 `--peer`，将本机身份目录传给 `--identity`。重新生成身份后需要重新核对。
3. 监听方默认只接受本机连接。局域网试用时加上 `--bind 192.168.1.10:7357`，将示例 IP 换成监听方实际的局域网地址。另一端用相同地址运行 `connect`。确保两端网络可互访，并允许局域网和防火墙访问。

连接使用 TLS 1.3 双向认证，双方都校验指定证书。只与信任的设备配对：会话期间自动接收文件，**请指定独立的 `--inbox` 目录**，当前没有接收配额或逐文件确认。示例中的 `target/peer` 仅用于本机体验，`cargo clean` 会删除它。

## 传输行为

- 单条 TCP 连接，协议 v2 使用 1 字节类型和 4 字节大端长度，单帧载荷最大 256 KiB。文件大小使用 64 位字节数，按块读写，不将整个文件载入内存。握手仍交换协议版本，版本不同则拒绝连接。
- 只接受 UTF-8 单文件名，不接受路径。接收端把未完成内容写在收件箱的 `.easy-partial` 目录，检查长度与完整文件的 BLAKE3 摘要，刷盘后以不覆盖方式保存，再回复成功。已有同名文件时拒绝传输。
- 意外断开时保留未完成文件。再次发送同名且大小相同的文件时，接收端回复已收字节数，发送端从该位置继续。取消当前文件会删除断点。大小不一致时丢弃旧断点并重新接收。暂不支持文件夹传输。

## 开发与验证

- [`crates/core`](crates/core)：设备身份、TLS 会话、分帧和文件传输。
- [`tools/cli`](tools/cli)：命令行交互和双进程集成测试。
- [`crates/ffi`](crates/ffi/README.md)：原生会话接口、UniFFI 绑定生成与 Swift ↔ Kotlin 双进程互传测试。

```sh
cargo fmt --all -- --check
cargo clippy --locked --workspace --all-targets --all-features -- -D warnings
cargo test --locked --workspace

# 额外的大文件测试：临时目录建议至少有 21 GiB 可用空间。
# 通过本机 TCP + TLS 传输 10 GiB，再独立回读两份文件并比对 BLAKE3。
cargo test --locked --release -p easy-transmit-core --test session ten_gib_over_tls -- --ignored
```

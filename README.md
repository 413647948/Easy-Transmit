# Easy-Transmit

安卓手机与 Mac 电脑之间的文件高速互传，使用 Rust 开发。

当前是 **M6 版本**。macOS 使用 SwiftUI，Android 使用 Kotlin 和 Jetpack Compose，命令行和两端应用共用同一套 Rust 传输核心。传输只需要两台设备在局域网内能直接互访，或用 USB 数据线相连，不需要账号、互联网或中转服务器。

## Android 与 Mac 互传

仓库提供签名发布流程，但还没有发布过安装包，也尚未在真实的 Mac 和手机上验证。先按各自说明准备工具链，以下命令均从仓库根目录运行：

- [macOS 13+](apps/macos/README.md)：`./apps/macos/build.sh`，然后打开 `target/release/Easy-Transmit.app`。
- [Android 8.0+，ARM64](apps/android/README.md)：`./scripts/build-android.sh`，调试 APK 输出至 `apps/android/app/build/outputs/apk/debug/`。
- 签名和打包正式安装包见[发布说明](docs/release.md)。

1. **连接同一网络。** 像平时一样打开手机系统自带的个人热点，让 Mac 连上它；也可以让两台设备连同一个 Wi-Fi。不需要在应用里另开热点，传输走两台设备之间的直连，不消耗移动数据。按提示允许局域网访问和防火墙传入连接。
2. **首次配对。** Mac 点「扫码配对」，选择手机可访问的局域网 IPv4 地址。手机点「扫描 Mac 配对二维码」，核对 Mac 完整指纹再发送请求。Mac 上核对手机完整指纹，一致才允许配对。双方确认后自动尝试连接。二维码仅供一次请求，含核对时间在内有效期为 2 分钟，请勿分享截图。换网或超时后刷新二维码。
3. **互传。** 连接后可互发文字和文件。Mac 可把文件拖进窗口，或一次选择多个文件；Android 可一次选择多个文件，也可从其他应用分享文字或文件到 Easy-Transmit。可信设备发来的文件会自动保存。Mac 可在访达中定位；Android 可从收件箱导出。发送方可取消当前文件，尚未发出的排队文件也会取消。

对话记录保存在本机，按已信任设备分开存放，重新打开后仍可查看最近 100 条文字和文件记录。忘记设备会删除与该设备的本地记录，不会删除已收到的文件。

配对一次之后，打开两端应用就会自动连接。Mac 启动后自动等待已配对的手机；手机在前台时自动查找这台 Mac，先试上次的地址，再通过局域网广播和 Bonjour 查找，必要时逐个探测所在网段的 7357 端口，因此手机热点分配的地址变了也能找到。查找结果只提供地址，连接仍要校验双方证书。找不到时，可在手机右上角菜单选「手动输入地址」，填写 Mac 侧栏显示的地址，例如 `192.168.43.20:7357`，不要填 `0.0.0.0`。

无法扫码时也可手动配对：双方复制本机配对码，通过已有渠道交换，粘贴到另一台设备。手动配对码是公开证书，不是密码或一次性验证码。对照两台屏幕上的完整指纹，一致后才确认信任，随后自动连接。

未连接时也可以先把文件加入待发送队列。两端按设备保存这份队列，重新打开应用并连上同一台设备后会自动按顺序发送，也可以随时清空。连接意外中断后，Mac 会继续等待，手机重新查找并连接，中断的文件从断点继续。USB 连接按 1 秒到 15 秒的间隔最多重试 6 次。在手机上点「断开」后暂停自动连接，点「连接」或再选文件即可恢复；在 Mac 上点「断开连接」或「停止」后不再等待，点「开始监听」或再加入文件即可恢复。未发完的文件留在队列里。取消当前文件会丢弃它的断点和其余排队文件。

请保持两端应用运行，暂不支持后台保活。手机只在应用处于前台时自动查找，传输期间屏幕保持常亮。手机发送前会把所选文件复制到应用私有目录，需要预留额外空间。断开后可以忘记设备；忘记会删除该设备尚未发出的队列，不会删除已收到的文件。两端需要使用同一版本的应用。

## USB 连接

完全没有无线网络时，可以用数据线连接。这是进阶用法，需要在手机上开启开发者选项和 USB 调试，并在 Mac 上安装 `adb`（Android platform-tools，例如 `brew install --cask android-platform-tools`）。

1. 用数据线连接手机和 Mac，在手机上允许这台电脑进行 USB 调试。
2. 首次配对时，在 Mac 的扫码配对窗口把连接方式选为「USB 数据线」，再用手机扫码。
3. 之后在 Mac 侧栏选「USB」并开始监听，在手机右上角菜单点「通过 USB 连接」。

Mac 通过 `adb reverse` 把手机上的 `127.0.0.1:7357` 转到 Mac 的同一端口，并且只在本机回环地址监听。通道里仍然是双向证书认证的 TLS 连接，插上数据线本身不会获得信任。无线调试和模拟器会被忽略。用完后建议关闭手机的 USB 调试。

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

连接后，在任一端输入文字并回车。输入 `/send README.md` 发送本仓库的说明文件，接收端校验成功后会显示保存路径。路径可以包含空格，不要加引号。发送中按 `Ctrl+C` 取消当前文件，输入 `/quit` 结束会话。两端可以同时发送，每个方向一次传一个文件。传输中断后，重新连接并再次 `/send` 同一文件即可续传。

用 `easy-transmit usb --identity 身份目录 --peer 手机证书.der --inbox inbox` 可以让命令行通过 USB 等待手机连接。连接了多台设备时加 `--serial 序列号`。`adb` 不在常见位置时，用环境变量 `EASY_TRANSMIT_ADB` 指定路径。

## 在两台电脑之间使用命令行

1. 在两端分别运行 `init`，把身份保存在各自的私有目录。**只交换 `public.der`，不要发送 `identity.key` 或整个目录。** 原型用本地文件存储私钥，尚未接入系统密钥库。
2. 对收到的证书运行 `easy-transmit fingerprint 对方证书.der`，通过可信渠道与对方 `init` 输出的完整指纹核对。将核对过的文件传给 `--peer`，将本机身份目录传给 `--identity`。重新生成身份后需要重新核对。
3. 监听方默认只接受本机连接。局域网试用时加上 `--bind 192.168.1.10:7357`，将示例 IP 换成监听方实际的局域网地址。另一端用相同地址运行 `connect`。确保两端网络可互访，并允许局域网和防火墙访问。

连接使用 TLS 1.3 双向认证，双方都校验指定证书。只与信任的设备配对：会话期间自动接收文件，**请指定独立的 `--inbox` 目录**，当前没有接收配额或逐文件确认。示例中的 `target/peer` 仅用于本机体验，`cargo clean` 会删除它。

## 传输行为

- 局域网查找：监听方在 UDP 7357 端口应答带有本机指纹前 8 位的探测包，只回复传输端口。连接方依次尝试已知地址、子网广播探测和所在 /24 网段的 TCP 探测，每个候选地址都要通过双向证书认证。
- 单条 TCP 连接，协议 v2 使用 1 字节类型和 4 字节大端长度，单帧载荷最大 256 KiB。文件大小使用 64 位字节数，按块读写，不将整个文件载入内存。发送端在后台线程预读并计算摘要，与网络发送并行。握手时交换协议版本，版本不同则拒绝连接。空闲连接通过 TCP keepalive 在约半分钟内发现断网。
- 只接受 UTF-8 单文件名，不接受路径。接收端把未完成内容写在收件箱的 `.easy-partial` 目录，检查长度与完整文件的 BLAKE3 摘要，刷盘后以不覆盖方式保存，再回复成功。已有同名文件时拒绝传输。
- 连接中断或主动断开时保留未完成文件。同一台设备再次发送同名且大小相同的文件时，接收端回复已收字节数和这部分内容的摘要。发送端核对一致后从该位置继续，内容有变化就从头发送。取消当前文件、文件大小变化或校验失败都会删除断点。
- 断点按发送设备区分，最多保留 8 个，7 天未更新的断点会在下次接收文件时清理。
- 如果接收端已保存文件、但确认消息在断线时丢失，重发会提示对方已有同名文件。暂不支持文件夹传输。

## 开发与验证

- [`crates/core`](crates/core)：设备身份、TLS 会话、分帧、文件传输、局域网查找和 USB 通道。
- [`tools/cli`](tools/cli)：命令行交互和双进程集成测试。
- [`crates/ffi`](crates/ffi/README.md)：原生会话接口、UniFFI 绑定生成与 Swift ↔ Kotlin 双进程互传测试。

```sh
cargo fmt --all -- --check
cargo clippy --locked --workspace --all-targets --all-features -- -D warnings
cargo test --locked --workspace

# 本机回环吞吐量测试，默认 512 MiB，可用 EASY_TRANSMIT_BENCH_MIB 调整。
cargo test --locked --release -p easy-transmit-core --test throughput -- --ignored --nocapture

# 额外的大文件测试：临时目录建议至少有 21 GiB 可用空间。
# 通过本机 TCP + TLS 传输 10 GiB，再独立回读两份文件并比对 BLAKE3。
cargo test --locked --release -p easy-transmit-core --test session ten_gib_over_tls -- --ignored
```

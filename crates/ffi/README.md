# Easy-Transmit 原生会话接口

Rust 负责 TCP、TLS 1.3 双向认证和文件传输；Swift 与 Kotlin 只传命令、文件路径和事件。文件内容不经过 UI 线程或 UniFFI。

1. 在后台调用 `localCertificate(identityDir)`。首次使用传入尚未创建的身份目录，后续调用复用已有身份。返回 Base64 公开证书，不含私钥。
2. 用 `peerFingerprint(certificate)` 检查证书、计算指纹。只保存经过扫码配对确认的证书。`certificateFingerprint(der)` 只对原始字节求摘要，不验证证书。
3. 扫码配对使用独立接口，不会建立传输会话。Mac 构造 `PairingHost(identityDir, address)`，通常监听 `0.0.0.0:0`。收到 `listening` 后调用 `invitation(host, transferPort)` 生成一次性二维码字符串。手机先用 `parseInvitation` 检查局域网地址和证书，再构造 `PairingClient.withName(identityDir, invitation, name)`（或 `PairingClient(identityDir, invitation)`）发送请求。Host 收到 `request`（手机证书）后可用 `peerName()` 读取手机自报的名称（最多 64 字节，仅供显示），由用户决定，再调用 `respond(allow)`。双方只有在 `paired` 之后才保存对方证书。邀请 120 秒后失效，拒绝、取消或超时都不会授权传输。
4. 构造 `TransferSession(identityDir, peerCertificate, inbox, address, listen)`。连接和文件 I/O 在独立运行时执行；地址是 `IP:端口`。每个会话只服务一台设备，关闭后重新创建。监听会话在连接后保留端口，同一台设备再次连入时以 `interrupted` 结束旧会话。
   `renameDuplicateFiles(true)` 让之后接收的同名文件自动加编号，默认仍然拒收。
   不知道地址时改用 `TransferSession.discover(identityDir, peerCertificate, inbox, known, networks, sweep)` 查找一轮并直接连接。`known` 是候选 `IP:端口`，`networks` 是要广播探测的本机网段（如 `192.168.43.1/24`），`sweep` 是其中允许逐个探测的网段。找不到时 `closed` 的 `value` 为 `not_found`，不发 `error`。监听非回环 IPv4 地址的会话会在 UDP 7357 端口应答探测。
5. 定期调用非阻塞的 `nextEvent()`，取到空值时暂停。收到 `connected` 后才能 `sendText` 或 `sendFile`。`cancelFile()` 取消本机当前发送并丢弃对端断点；`disconnect()` 正常结束会话，对端保留已收前缀。关闭后重新创建会话，再发送同一文件即可续传。Android 端释放时还应调用 `close()`。配对对象同样用 `nextEvent()` / `cancel()`，事件为 `listening`、`request`、`paired`、`error`、`closed`。

`TransferEvent.kind` 是事件名，`value` 携带对应内容：

- `listening`、`connected`：监听地址、远端地址。
- `text`、`sent_text`：收到的文本、已写入连接的本机文本。
- `sending`、`receiving`：使用 `transferred` / `total` 字节数显示进度；仅发送时有本机路径。
- `sent`、`rejected`、`cancelled`：源路径，分别代表对端已校验保存、同名拒收、本机取消。`peer_cancelled` 表示对方取消。
- `failed`：源路径。文件不存在、无法读取或文件名不受支持，会话保持可用。
- `received`：已验证并保存的本机路径。`error` 是错误说明，`closed` 是最后一个事件。已建立的连接意外中断时不发 `error`，`closed` 的 `value` 为 `interrupted`，调用方可以重连；其余情况 `value` 为空。
- 配对对象另用 `listening`（配对监听地址）、`request`（待确认的对方证书）和 `paired`（已确认的对方证书）。

`takeDiagnostics()` 取走自上次调用以来的诊断记录（最多缓存 500 条），每条含时间、是否警告、类别和说明。记录不含聊天内容、文件内容、文件名和密钥。

`UsbLink(ports)` 通过 `adb reverse` 把唯一一台 USB 连接的手机上的这些端口转到本机同一端口，`model()` 返回机型，`shutdown()` 撤销映射。构造和关闭都会阻塞等待 adb，请放在后台线程。

发送命令按顺序处理，最多积压 16 条，同一方向同时只接受一个文件。需要持续消费事件：队列积压到 128 条后，桥接层会终止会话以限制内存占用。

## 生成和验证

在仓库根目录执行，主机可以是 Linux 或 macOS：

```sh
cargo test --locked -p easy-transmit-ffi
./scripts/generate-bindings.sh

# 另需 swiftc、kotlinc、JDK 和 JVM 版 JNA（不是 Android AAR）
JNA_JAR=/absolute/path/to/jna-5.19.1.jar ./scripts/test-bindings.sh
```

只有启用 `bindgen` 时才编译生成器。产物位于 `target/bindings/`，不提交到仓库。修改接口后需重新构建主机库并生成绑定。

- macOS：将 `easy_transmit_ffi.swift` 加入 Swift 工程，使用 `easy_transmit_ffiFFI.modulemap` 导入同目录的 C 头文件，并链接对应架构的 Rust 库（`.a` 或 `.dylib`）。
- Android：将 `uniffi/easy_transmit_ffi/easy_transmit_ffi.kt` 加入 Kotlin 工程，引入 JNA，并用 NDK 和对应的 Rust target 为各 ABI 构建 `libeasy_transmit_ffi.so`。

`test-bindings.sh` 先在 JVM 内验证两个会话，再由 Swift 进程启动独立的 Kotlin 客户端：先完成扫码配对，再互发中文文本并逐字节核对返回的文件。邀请通过标准输入传递，不放进命令行。它不测试原生 UI、系统文件选择器、扫码相机或真实局域网权限。目标库构建无需启用 `bindgen`。

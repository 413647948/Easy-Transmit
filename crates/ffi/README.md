# Easy-Transmit M0：UniFFI 验证

本包只转发 `easy-transmit-core` 的两个接口，不暴露配对或传输会话：

- `protocolVersion()`：返回协议版本（Swift `UInt32`，Kotlin `UInt`）。
- `certificateFingerprint`：接收证书的原始 DER 字节（Swift `Data`，Kotlin `ByteArray`），返回指纹字符串。它不解析或验证证书。

在仓库根目录执行（Linux 主机，macOS 将 `.so` 换成 `.dylib`）：

```sh
cargo +stable test --locked -p easy-transmit-ffi
cargo +stable build --locked -p easy-transmit-ffi --lib
cargo +stable run --locked -p easy-transmit-ffi --features bindgen --bin uniffi-bindgen -- \
  generate target/debug/libeasy_transmit_ffi.so \
  --language swift --language kotlin --out-dir target/bindings --metadata-no-deps --no-format
```

只有启用 `bindgen` 时才编译生成器。产物位于 `target/bindings/`，不提交到仓库。修改接口后需重新构建主机库并生成绑定。

- macOS：将 `easy_transmit_ffi.swift` 加入 Swift 工程，使用 `easy_transmit_ffiFFI.modulemap` 导入同目录的 C 头文件，并链接对应架构的 Rust 库（`.a` 或 `.dylib`）。
- Android：将 `uniffi/easy_transmit_ffi/easy_transmit_ffi.kt` 加入 Kotlin 工程，引入 JNA，并用 NDK 和对应的 Rust target 为各 ABI 构建 `libeasy_transmit_ffi.so`。

生成源码不等于完成目标平台构建。构建目标库无需启用 `bindgen`。

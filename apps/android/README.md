# Easy-Transmit · Android

原生 Kotlin / Jetpack Compose 客户端，支持 Android 8.0 及以上的 ARM64 手机。仅主动连接 Mac，不监听端口。

## 构建

准备 JDK 17 或 21、Android SDK（`platforms;android-37.2`、`build-tools;36.0.0`）、NDK、Rust、CMake。自行阅读并接受所需 SDK 许可，设置 `ANDROID_HOME` 和 `ANDROID_NDK_HOME` 分别指向 SDK 和具体版本的 NDK 目录。然后在仓库根目录运行：

```sh
rustup target add aarch64-linux-android
./scripts/build-android.sh
```

脚本生成 `target/bindings/uniffi/easy_transmit_ffi/easy_transmit_ffi.kt` 和 `target/android/jniLibs/arm64-v8a/libeasy_transmit_ffi.so`，再调用 `apps/android/gradlew :app:assembleDebug`。安装包位于 `apps/android/app/build/outputs/apk/debug/app-debug.apk`。修改 Rust 后重新运行脚本。

`./scripts/build-android.sh release` 构建经过 R8 压缩的发布包。签名方法见[发布说明](../../docs/release.md)。

Gradle Wrapper 9.9.4，AGP 9.4.1，Kotlin 与 Compose 编译插件 2.5.0，Compose BOM 2026.12.00，Activity 1.13.1，Lifecycle 2.11.1，协程 1.11.0，JNA 5.19.1（AAR），扫码使用 `zxing-android-embedded` 4.3.0 与 ZXing 3.6.0，不依赖 Google Play 服务。`minSdk` 26，`targetSdk` 37。

## 使用

1. 没有路由器时，可点右上角「热点」开启仅本地热点，再让 Mac 加入该网络。热点不提供互联网，开启时可能断开当前 Wi-Fi。Android 13 及以上需允许附近设备；更早系统需开启定位服务并允许精确位置，应用不会读取位置。传输结束后请手动停止热点。
2. 首次配对：在 Mac 打开「扫码配对」，手机点「扫描 Mac 配对二维码」。扫码只在本机完成，需要相机权限；没有相机时可改用下方手动配对。核对 Mac 完整指纹后才发送请求，并在等待期间显示本机指纹，供 Mac 核对。双方确认后才保存这台 Mac，并自动尝试连接。二维码含一次性邀请，有效期 2 分钟，请勿分享截图。
3. 再次连接：Mac 开始监听后，手机会按已信任指纹搜索附近的 Mac。发现结果只提供地址，连接时仍校验证书。搜索不到时可刷新，或手填 Mac 的局域网地址（如 `192.168.1.23:7357`）。Android 17 及以上需允许局域网访问。
4. 无法扫码时，双方复制本机配对码并在另一端粘贴。逐字核对对方显示的完整指纹，一致后才信任。手机记住一台 Mac；更换时先断开并忘记旧设备。
5. 可以双向聊天、选文件、取消本机发送。也可从其他应用把文字或文件分享到 Easy-Transmit；若尚未连接，应用会先收下，连接后再发送。一次最多接收 20 个分享文件，并按顺序发出。发送前会复制到应用私有目录，需预留一份文件的空间。未连接时也可以点「添加待发送文件」。待发送文件和分享文字会一直保留，直到发出、取消或清空。连接期间自动接收受信任 Mac 的文件，在「收件箱」选择「导出」。同名文件不覆盖，导出不会删除应用内副本。意外断开后会自动重连，最多连续尝试 6 次，未完成的文件从断点继续。
6. 与当前 Mac 的最近 100 条文字和文件记录保存在本机，重新打开后仍可查看。忘记设备会删除这些记录和尚未发出的队列，不会删除收件箱里的文件。
7. 没有无线网络时，开启 USB 调试并用数据线连接 Mac。Mac 在「USB」模式下开始监听后，点「通过 USB 连接」。扫码配对也可以走 USB。

私钥位于独立的免备份目录。旋转屏幕不重连；无后台保活，系统结束进程后需重新连接，已保存的待发送队列仍在。卸载前请先导出需要保留的文件，卸载后需重新配对。两端需要使用同一版本的应用。

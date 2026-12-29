# Easy-Transmit · Android

原生 Kotlin / Jetpack Compose 客户端，支持 Android 8.0 及以上的 ARM64 手机。仅主动连接 Mac，不监听端口。

## 构建

准备 JDK 17 或 21、Android SDK（`platforms;android-37.2`、`build-tools;36.0.0`）、NDK、Rust、CMake。自行阅读并接受所需 SDK 许可，设置 `ANDROID_HOME` 和 `ANDROID_NDK_HOME` 分别指向 SDK 和具体版本的 NDK 目录。然后在仓库根目录运行：

```sh
rustup target add aarch64-linux-android
./scripts/build-android.sh
```

脚本生成 `target/bindings/uniffi/easy_transmit_ffi/easy_transmit_ffi.kt` 和 `target/android/jniLibs/arm64-v8a/libeasy_transmit_ffi.so`，再调用 `apps/android/gradlew :app:assembleDebug`。安装包位于 `apps/android/app/build/outputs/apk/debug/app-debug.apk`。修改 Rust 后重新运行脚本。

Gradle Wrapper 9.9.4，AGP 9.4.1，Kotlin 与 Compose 编译插件 2.5.0，Compose BOM 2026.12.00，Activity 1.13.1，Lifecycle 2.11.1，协程 1.11.0，JNA 5.19.1（AAR）。`minSdk` 26，`targetSdk` 37。

## 使用

1. 双方复制本机配对码，在另一端粘贴。逐字核对对方显示的完整指纹，一致后才信任。手机记住一台 Mac；更换时先断开并忘记旧设备。
2. 在 Mac 上开始监听，手机输入 Mac 的局域网地址（如 `192.168.1.23:7357`）并连接。Android 17 及以上需允许局域网访问。
3. 可以双向聊天、选文件、取消本机发送。发送前会流式复制到私有缓存，需预留一份文件的空间。连接期间自动接收受信任 Mac 的文件，在「收件箱」选择「导出」。同名文件不覆盖，导出不会删除应用内副本。

私钥位于独立的免备份目录。旋转屏幕不重连；无后台保活，系统结束进程后需重新连接。卸载前请先导出需要保留的文件，卸载后需重新配对。

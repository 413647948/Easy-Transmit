# Easy-Transmit · Android

原生 Kotlin / Jetpack Compose 客户端，支持 Android 8.0 及以上的 ARM64 手机。仅主动连接 Mac，不监听端口。

## 构建

准备 JDK 17 或 21、Android SDK（`platforms;android-37.2`、`build-tools;36.0.0`）、NDK、Rust、CMake。自行阅读并接受所需 SDK 许可，设置 `ANDROID_HOME` 和 `ANDROID_NDK_HOME` 分别指向 SDK 和具体版本的 NDK 目录。然后在仓库根目录运行：

```sh
rustup target add aarch64-linux-android
./scripts/build-android.sh
```

脚本生成 `target/bindings/uniffi/easy_transmit_ffi/easy_transmit_ffi.kt` 和 `target/android/jniLibs/arm64-v8a/libeasy_transmit_ffi.so`，再调用 `apps/android/gradlew :app:assembleDebug`。安装包位于 `apps/android/app/build/outputs/apk/debug/app-debug.apk`。修改 Rust 后重新运行脚本。

`./scripts/build-android.sh preview` 构建便于真机调试的测试包：可调试、不经过 R8，但使用发布密钥签名，可以和同一密钥签名的旧包互相覆盖安装，输出 `target/dist/Easy-Transmit-<版本>-android-arm64-debug.apk`。

`./scripts/build-android.sh release` 构建经过 R8 压缩的发布包。签名方法见[发布说明](../../docs/release.md)。

Gradle Wrapper 9.9.4，AGP 9.4.1，Kotlin 与 Compose 编译插件 2.5.0，Compose BOM 2026.12.00，Activity 1.13.1，Lifecycle 2.11.1，协程 1.11.0，JNA 5.19.1（AAR），扫码使用 `zxing-android-embedded` 4.3.0 与 ZXing 3.6.0，不依赖 Google Play 服务。`minSdk` 26，`targetSdk` 37。

## 使用

1. 打开手机系统自带的个人热点，让 Mac 连上它，或让两台设备连同一个 Wi-Fi。应用直接使用这个网络，不会另开热点。没有可用网络时，可点「打开热点设置」跳到系统设置。
2. 首次配对：在 Mac 打开「扫码配对」，手机点「扫描 Mac 配对二维码」。扫码只在本机完成，需要相机权限。扫码后手机直接发送配对请求，在 Mac 上点「允许」后才保存这台 Mac 并自动连接。二维码含一次性邀请，有效期 2 分钟，请勿分享截图。
3. 再次连接：打开应用就会自动查找并连接已信任的 Mac。查找覆盖手机自己的热点网段和已加入的 Wi-Fi，依次尝试上次的地址、Bonjour、局域网广播和网段探测。查找结果只提供地址，连接时仍校验证书。Android 17 及以上需允许局域网访问。
4. 可以双向聊天、一次选择最多 100 个文件、取消本机发送。也可从其他应用把文字或文件分享到 Easy-Transmit；若尚未连接，应用会先收下，连接后再发送。未连接时也可以先选文件。待发送文件和分享文字会一直保留，直到发出、取消或清空。意外断开后会重新查找并自动连接（USB 连接最多连续尝试 6 次），未完成的文件从断点继续。
5. 右上角齿轮打开「设置」，可以重新连接、忘记设备、管理权限和导出诊断日志。手机记住一台 Mac。与当前 Mac 的最近 100 条文字和文件记录保存在本机，忘记设备会删除这些记录和尚未发出的队列，不会删除已收到的文件。
6. 齿轮左边的垃圾桶按钮可清理本机的聊天记录。已收到的文件默认保留；勾选「同时删除记录中收到的文件」会把记录里列出的已收文件从相册和下载目录中删除。
7. 右上角的咖啡杯按钮打开打赏。如果喜欢这款软件，可以按 3 元、5 元、9 元三档建议金额打赏。弹窗里是微信个人收款码，金额不能由应用锁定，付款时请在微信里输入所选金额。可以保存二维码，也可以长按二维码保存；保存后打开微信扫一扫，从相册选择这张图。用另一部手机直接扫屏幕上的二维码也可以。
8. 「设置 → 高级设置」里有双方指纹、手动填写地址（如 `192.168.43.20:7357`）和「通过 USB 连接」。

## 选择和保存文件

- 第一次选文件时，应用引导开启「所有文件访问权限」（Android 11 及以上；更早的版本是存储权限）。点「去开启」跳到对应开关，打开后返回应用会自动进入文件浏览器。
- 文件浏览器分为最近、照片视频、文档、下载和全部文件夹，支持按文件名搜索和跨分类多选。浏览时只读取文件名、大小和修改时间，用类型图标代替缩略图；只有选中发送的文件才会被读取，并直接从原位置发送。以点开头的隐藏文件和系统限制访问的 `Android/data`、`Android/obb` 不会列出。
- 不授权时可以使用系统相册和系统文件选择器，两者都支持多选。这种方式以及从其他应用分享的文件，发送前会复制到应用私有目录，需预留一份文件的空间。
- 收到的照片存入 `Pictures/Easy-Transmit`，视频存入 `Movies/Easy-Transmit`，都会出现在相册里；其他文件存入 `Download/Easy-Transmit`。同名文件自动加编号。保存失败的文件留在「收件箱」，可以重试或手动导出。
- 每项权限只主动询问一次。拒绝后界面上保留「去设置」按钮，不会反复弹窗。
- Google Play 对 `MANAGE_EXTERNAL_STORAGE` 有上架限制，目前的安装包面向直接安装。

## 诊断日志

`adb logcat -s EasyTransmit` 可实时查看日志。同一份日志保存在应用免备份目录，两份 512 KB 轮转，可在「设置」里导出。日志不包含聊天内容、文件内容、文件名和密钥。

私钥位于独立的免备份目录。旋转屏幕不重连；无后台保活，自动查找只在前台进行，传输期间屏幕保持常亮。系统结束进程后重新打开应用即可，已保存的待发送队列仍在。卸载后需重新配对，已存入相册和下载目录的文件会保留。当前 Android 版本是 0.5.1，仍可与 0.5.0 的 Mac 互传。

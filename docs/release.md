# 发布 Easy-Transmit

正式安装包需要你自己的签名凭据：Android 用自建的密钥库，macOS 用 Apple 开发者账号下的 Developer ID Application 证书。仓库里不包含任何凭据。产物和 SHA-256 校验文件都输出到 `target/dist/`。

两个平台都可以用 `EASY_TRANSMIT_VERSION`（如 `0.2.0`）和 `EASY_TRANSMIT_BUILD`（递增的整数）覆盖版本号。

## Android

生成一次密钥库并妥善备份。丢失后无法覆盖升级已安装的应用。

```sh
keytool -genkeypair -v -keystore ~/easy-transmit.jks -alias easy-transmit \
  -keyalg RSA -keysize 4096 -validity 10000
```

新建 `apps/android/keystore.properties`（已被 Git 忽略）：

```properties
storeFile=/Users/you/easy-transmit.jks
storePassword=你的密钥库密码
keyAlias=easy-transmit
keyPassword=你的密钥密码
```

也可以改用环境变量 `EASY_TRANSMIT_KEYSTORE`、`EASY_TRANSMIT_KEYSTORE_PASSWORD`、`EASY_TRANSMIT_KEY_ALIAS` 和 `EASY_TRANSMIT_KEY_PASSWORD`。省略密钥密码时沿用密钥库密码。

```sh
./scripts/build-android.sh release
```

脚本会校验签名并输出 `Easy-Transmit-<版本>-android-arm64.apk`。没有配置密钥库时只生成未签名的 APK，它不能直接安装。默认的 `debug` 调试包和发布包签名不同，切换前要先卸载旧包。

测试阶段用 `./scripts/build-android.sh preview` 构建可调试、未经 R8 压缩的测试包 `Easy-Transmit-<版本>-android-arm64-debug.apk`。它使用上面配置的同一把密钥，可以和发布包互相覆盖安装并保留配对数据。没有配置密钥时退回本机调试签名；设置 `EASY_TRANSMIT_REQUIRE_SIGNING=1` 可在缺少密钥时直接报错。

## macOS

在钥匙串中准备好 Developer ID Application 证书，再保存一份公证凭据：

```sh
xcrun notarytool store-credentials easy-transmit \
  --apple-id you@example.com --team-id TEAMID
```

```sh
EASY_TRANSMIT_SIGN_IDENTITY="Developer ID Application: 你的名字 (TEAMID)" \
EASY_TRANSMIT_NOTARY_PROFILE=easy-transmit \
./scripts/package-macos.sh
```

脚本以强化运行时签名应用，提交 Apple 公证，装订公证票据，再生成 DMG。只提供证书时会签名但不公证；两者都不提供时使用本地临时签名。未公证的 DMG 文件名带 `-unnotarized`，在其他 Mac 上会被 Gatekeeper 拦截。

## 在 GitHub Actions 上发布

在仓库的 `release` 环境中添加以下机密：

| 机密 | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 密钥库文件的 Base64 |
| `ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` | 密钥库密码、别名和密钥密码 |
| `MACOS_CERTIFICATE_BASE64`、`MACOS_CERTIFICATE_PASSWORD` | 导出的 Developer ID `.p12` 的 Base64 及其密码 |
| `MACOS_SIGN_IDENTITY` | 证书全名 |
| `APPLE_NOTARY_KEY`、`APPLE_NOTARY_KEY_ID`、`APPLE_NOTARY_ISSUER` | App Store Connect API 密钥 `.p8` 的文本内容、Key ID 和 Issuer ID |

然后手动运行 **Release** 工作流，填入版本号和构建号。它会先跑测试，再构建、签名两端安装包，最后创建一个草稿 Release，由你检查后发布。缺少签名凭据时工作流会失败。

## 体积

发布构建对 Rust 启用 LTO 并去除符号，传输、加密和摘要相关的库仍按速度优化。Android 发布包启用 R8 代码和资源压缩，`apps/android/app/proguard-rules.pro` 保留 JNA 和 UniFFI 绑定，因为它们依赖反射。macOS 链接时去除未使用代码和本地符号。CI 要求两端安装包都小于 20 MB。Android ARM64 发布包约 6 MB，调试包约 18 MB。

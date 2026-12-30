#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mode="${1:-debug}"
case "$mode" in
  debug|preview|release) ;;
  *) echo "用法：$0 [debug|preview|release]" >&2; exit 2 ;;
esac
export CARGO_TARGET_DIR="$PWD/target"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
: "${ANDROID_HOME:?请设置 ANDROID_HOME 指向已安装的 Android SDK}"
: "${ANDROID_NDK_HOME:?请设置 ANDROID_NDK_HOME 指向已安装的 NDK}"
case "$(uname -s)" in
  Linux) host=linux-x86_64 ;;
  Darwin) host=darwin-x86_64 ;;
  *) echo "需要 Linux 或 macOS 构建主机" >&2; exit 1 ;;
esac
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host/bin"
target=aarch64-linux-android
if [[ ! -x "$bin/${target}26-clang" ]]; then
  echo "找不到 ARM64 编译器，请检查 ANDROID_NDK_HOME：$bin" >&2
  exit 1
fi

./scripts/generate-bindings.sh
export ANDROID_NDK="$ANDROID_NDK_HOME"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
export CC_aarch64_linux_android="$bin/${target}26-clang"
export CXX_aarch64_linux_android="$bin/${target}26-clang++"
export AR_aarch64_linux_android="$bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
cargo build --locked --release -p easy-transmit-ffi --lib --target "$target"
out="$CARGO_TARGET_DIR/android/jniLibs/arm64-v8a"
mkdir -p "$out"
"$bin/llvm-strip" --strip-unneeded -o "$out/libeasy_transmit_ffi.so" \
  "$CARGO_TARGET_DIR/$target/release/libeasy_transmit_ffi.so"

cd apps/android
if [[ $mode == debug ]]; then
  ./gradlew :app:assembleDebug
  exit 0
fi

outputs=app/build/outputs/apk/$mode
apk="$outputs/app-$mode.apk"
suffix=
rm -f "$outputs"/*.apk
if [[ $mode == preview ]]; then
  if [[ -n ${EASY_TRANSMIT_REQUIRE_SIGNING:-} && -z ${EASY_TRANSMIT_KEYSTORE:-} && ! -f keystore.properties ]]; then
    echo "缺少签名配置，见 apps/android/README.md。" >&2
    exit 1
  fi
  ./gradlew :app:assemblePreview
  suffix=-debug
else
  ./gradlew :app:assembleRelease
fi
if [[ ! -f $apk ]]; then
  echo "已生成未签名的发布包 apps/android/$outputs/app-release-unsigned.apk" >&2
  echo "安装前需要签名，见 apps/android/README.md。" >&2
  if [[ -n ${EASY_TRANSMIT_REQUIRE_SIGNING:-} ]]; then exit 1; fi
  exit 0
fi

apksigner=$(find "$ANDROID_HOME/build-tools" -name apksigner -type f | sort -V | tail -n 1)
: "${apksigner:?找不到 apksigner，请安装 Android SDK build-tools}"
"$apksigner" verify --print-certs "$apk"
version=$(sed -n 's/.*"versionName": *"\([^"]*\)".*/\1/p' "$outputs/output-metadata.json")
dist="$CARGO_TARGET_DIR/dist"
mkdir -p "$dist"
name="Easy-Transmit-$version-android-arm64$suffix.apk"
cp "$apk" "$dist/$name"
(cd "$dist" && shasum -a 256 "$name" > "$name.sha256")
echo "已生成 target/dist/${name}（$(du -h "$dist/$name" | cut -f1)）"

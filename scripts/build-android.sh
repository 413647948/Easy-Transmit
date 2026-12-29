#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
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
./gradlew :app:assembleDebug

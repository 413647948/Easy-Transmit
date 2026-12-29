#!/usr/bin/env bash
set -euo pipefail

if [[ $(uname -s) != Darwin ]]; then
    echo "请在 macOS 上使用 Xcode 命令行工具构建。" >&2
    exit 1
fi

cd "$(dirname "$0")/../.."
export MACOSX_DEPLOYMENT_TARGET=13.0
export CARGO_TARGET_DIR="$PWD/target"
bindings="$CARGO_TARGET_DIR/bindings"
release="$CARGO_TARGET_DIR/release"
app="$release/Easy-Transmit.app"

./scripts/generate-bindings.sh
cargo build --release --locked -p easy-transmit-ffi --lib

mkdir -p "$app/Contents/MacOS"
cp apps/macos/Info.plist "$app/Contents/"
plutil -lint "$app/Contents/Info.plist"
xcrun --sdk macosx swiftc -O -swift-version 5 -parse-as-library \
    -target "$(uname -m)-apple-macos${MACOSX_DEPLOYMENT_TARGET}" \
    -module-name EasyTransmit \
    -I "$bindings" -Xcc "-fmodule-map-file=$bindings/easy_transmit_ffiFFI.modulemap" \
    apps/macos/Sources/*.swift "$bindings/easy_transmit_ffi.swift" \
    "$release/libeasy_transmit_ffi.a" \
    -framework Security -framework SystemConfiguration -framework CoreFoundation -liconv \
    -o "$app/Contents/MacOS/Easy-Transmit"
codesign --force --sign - "$app"
codesign --verify --strict "$app"
echo "已生成 $app"

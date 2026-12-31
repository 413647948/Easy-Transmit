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

rm -rf "$app"
mkdir -p "$app/Contents/MacOS"
cp apps/macos/Info.plist "$app/Contents/"
mkdir -p "$app/Contents/Resources"
cp apps/macos/Resources/AppIcon.icns "$app/Contents/Resources/"
cp apps/macos/Resources/tip_wechat.png "$app/Contents/Resources/"
if [[ -n ${EASY_TRANSMIT_VERSION:-} ]]; then
    plutil -replace CFBundleShortVersionString -string "$EASY_TRANSMIT_VERSION" "$app/Contents/Info.plist"
fi
if [[ -n ${EASY_TRANSMIT_BUILD:-} ]]; then
    plutil -replace CFBundleVersion -string "$EASY_TRANSMIT_BUILD" "$app/Contents/Info.plist"
fi
plutil -lint "$app/Contents/Info.plist"
xcrun --sdk macosx swiftc -O -swift-version 5 -parse-as-library \
    -target "$(uname -m)-apple-macos${MACOSX_DEPLOYMENT_TARGET}" \
    -module-name EasyTransmit \
    -I "$bindings" -Xcc "-fmodule-map-file=$bindings/easy_transmit_ffiFFI.modulemap" \
    apps/macos/Sources/*.swift "$bindings/easy_transmit_ffi.swift" \
    "$release/libeasy_transmit_ffi.a" \
    -Xlinker -dead_strip \
    -framework Security -framework SystemConfiguration -framework CoreFoundation -liconv \
    -o "$app/Contents/MacOS/Easy-Transmit"
strip -x "$app/Contents/MacOS/Easy-Transmit"

# Without a Developer ID the app gets an ad-hoc signature for local use.
if [[ -n ${EASY_TRANSMIT_SIGN_IDENTITY:-} ]]; then
    codesign --force --options runtime --timestamp \
        --sign "$EASY_TRANSMIT_SIGN_IDENTITY" "$app"
else
    codesign --force --sign - "$app"
fi
codesign --verify --strict "$app"
echo "已生成 $app"

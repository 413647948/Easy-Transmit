#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export CARGO_TARGET_DIR="$PWD/target"
case "$(uname -s)" in
  Darwin) ext=dylib ;;
  Linux) ext=so ;;
  *) echo "需要 Linux 或 macOS 构建主机" >&2; exit 1 ;;
esac
cargo build --locked -p easy-transmit-ffi --lib
cargo run --locked -p easy-transmit-ffi --features bindgen --bin uniffi-bindgen -- \
  generate "target/debug/libeasy_transmit_ffi.$ext" \
  --language swift --language kotlin --out-dir target/bindings --metadata-no-deps --no-format

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${JNA_JAR:?请将 JNA_JAR 设为 JVM 版 jna.jar 的绝对路径}"
./scripts/generate-bindings.sh
bindings="$PWD/target/bindings"
kotlinc "$bindings/uniffi/easy_transmit_ffi/easy_transmit_ffi.kt" \
  crates/ffi/tests/SessionSmoke.kt -cp "$JNA_JAR" -include-runtime -d target/smoke.jar
client=(java "-Djna.library.path=$PWD/target/debug" -cp "target/smoke.jar:$JNA_JAR" SessionSmokeKt)
"${client[@]}"
swiftc -swift-version 5 -parse-as-library \
  -I "$bindings" -Xcc "-fmodule-map-file=$bindings/easy_transmit_ffiFFI.modulemap" \
  "$bindings/easy_transmit_ffi.swift" crates/ffi/tests/SessionSmoke.swift \
  -L target/debug -leasy_transmit_ffi -Xlinker -rpath -Xlinker "$PWD/target/debug" \
  -o target/swift-smoke
target/swift-smoke "${client[@]}"

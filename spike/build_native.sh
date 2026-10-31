#!/usr/bin/env bash
# 编译 spike 的 Swift dylib（arm64, macOS 14+）
set -euo pipefail
cd "$(dirname "$0")"
OUT=src/main/resources/natives
mkdir -p "$OUT"
swiftc -emit-library \
  -target arm64-apple-macos14.0 \
  -O \
  src/main/swift/libpom.swift \
  -framework Cocoa -framework Metal -framework QuartzCore \
  -o "$OUT/libpom.dylib"
echo "built $OUT/libpom.dylib"

#!/usr/bin/env bash
# 编译 mod 的 Swift dylib（arm64, macOS 14+）：src/main/swift/*.swift → natives/libpom.dylib
# 需要 jni.h（pom-jni.h bridging header）：JAVA_HOME 或 /usr/libexec/java_home -v 17
set -euo pipefail
cd "$(dirname "$0")"
OUT=src/main/resources/natives
mkdir -p "$OUT"
JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 17 2>/dev/null || true)}"
if [ -z "${JAVA_HOME:-}" ] || [ ! -f "$JAVA_HOME/include/jni.h" ]; then
  echo "error: jni.h not found (set JAVA_HOME to a JDK 17 home)"; exit 1
fi
swiftc -emit-library \
  -target arm64-apple-macos14.0 \
  -O \
  -import-objc-header src/main/swift/pom-jni.h \
  -Xcc -I"$JAVA_HOME/include" -Xcc -I"$JAVA_HOME/include/darwin" \
  src/main/swift/*.swift \
  -framework Cocoa -framework Metal -framework QuartzCore \
  -o "$OUT/libpom.dylib"
echo "built $OUT/libpom.dylib (JAVA_HOME=$JAVA_HOME)"

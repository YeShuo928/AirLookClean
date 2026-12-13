#!/usr/bin/env bash
# 从原版 AIR-Look APK 里解出 libmlcamera-2.5.so，放到 jniLibs/ 下。
# 仓库不包含这两个 so：版权归深圳市模联科技有限公司，只在你自己的设备上做互操作时使用。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="${1:-${AIRLOOK_APK:-$ROOT/.local/base.apk}}"
OUT="$ROOT/app/src/main/jniLibs"

if [ ! -f "$APK" ]; then
  echo "找不到 APK：$APK"
  echo "用法：tools/extract-libs.sh /path/to/base.apk"
  exit 1
fi

for abi in arm64-v8a armeabi-v7a; do
  mkdir -p "$OUT/$abi"
  unzip -o -j "$APK" "lib/$abi/libmlcamera-2.5.so" -d "$OUT/$abi" >/dev/null
  echo "ok  $OUT/$abi/libmlcamera-2.5.so"
done

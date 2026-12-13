#!/usr/bin/env bash
# 从本机已有的安装包里解出 libmlcamera-2.5.so，放到 jniLibs/ 下。
# 仓库不包含这些二进制；请在你合法持有、且仅用于自己设备的前提下使用。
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

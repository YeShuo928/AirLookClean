#!/usr/bin/env bash
# 不依赖 Gradle / Android Studio 的构建脚本：aapt2 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"

for f in "$BT/aapt2" "$PLATFORM"; do
  [ -e "$f" ] || { echo "缺少 $f，请先安装 platform 34 与 build-tools 34.0.0"; exit 1; }
done

BUNDLE_LIBS="${BUNDLE_LIBS:-1}"
VERSION_CODE="${VERSION_CODE:-7}"
VERSION_NAME="${VERSION_NAME:-1.6}"

JNILIBS="$ROOT/app/src/main/jniLibs"

# 取流库 libmlcamera-2.5.so 不从仓库分发，构建时从本机已有的安装包里解出来
if [ "$BUNDLE_LIBS" = "0" ]; then
  echo "==> BUNDLE_LIBS=0：不打包取流库，APK 里不含任何第三方二进制"
elif ! ls "$JNILIBS"/*/libmlcamera-2.5.so >/dev/null 2>&1; then
  APK="${AIRLOOK_APK:-$ROOT/.local/base.apk}"
  if [ -f "$APK" ]; then
    echo "==> 从 $APK 提取 libmlcamera-2.5.so"
    mkdir -p "$JNILIBS/arm64-v8a" "$JNILIBS/armeabi-v7a"
    unzip -o -j "$APK" "lib/arm64-v8a/libmlcamera-2.5.so" -d "$JNILIBS/arm64-v8a" >/dev/null
    unzip -o -j "$APK" "lib/armeabi-v7a/libmlcamera-2.5.so" -d "$JNILIBS/armeabi-v7a" >/dev/null
  else
    echo "缺少 app/src/main/jniLibs/*/libmlcamera-2.5.so，也没找到安装包：$APK"
    echo "把安装包放到 $ROOT/.local/base.apk，或：AIRLOOK_APK=/path/app.apk ./build.sh"
    exit 1
  fi
fi

BUILD="$ROOT/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$ROOT/app/src/main/res" -o "$BUILD/res.zip"

echo "==> aapt2 link"
"$BT/aapt2" link \
  -o "$BUILD/base.apk" \
  -I "$PLATFORM" \
  --manifest "$ROOT/app/src/main/AndroidManifest.xml" \
  -R "$BUILD/res.zip" \
  --auto-add-overlay \
  --java "$BUILD/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

echo "==> javac"
find "$ROOT/app/src/main/java" "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
"${JAVA_BIN}javac" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLATFORM:$BT/core-lambda-stubs.jar" \
  -d "$BUILD/classes" @"$BUILD/sources.txt" 2> "$BUILD/javac.log" || { cat "$BUILD/javac.log"; exit 1; }
grep -v "bootstrap class path" "$BUILD/javac.log" || true

echo "==> d8"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
"$BT/d8" --lib "$PLATFORM" --min-api 24 --output "$BUILD/dex" @"$BUILD/classes.txt"

echo "==> package"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
(cd "$BUILD/dex" && zip -q -j "$BUILD/unsigned.apk" classes.dex)
if [ "$BUNDLE_LIBS" != "0" ] && [ -d "$ROOT/app/src/main/jniLibs" ]; then
  mkdir -p "$BUILD/jni/lib"
  cp -r "$ROOT/app/src/main/jniLibs/." "$BUILD/jni/lib/"
  (cd "$BUILD/jni" && zip -q -r "$BUILD/unsigned.apk" lib)
fi

echo "==> zipalign"
"$BT/zipalign" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "==> sign"
KS="$ROOT/debug.keystore"
if [ ! -f "$KS" ]; then
  "${JAVA_BIN}keytool" -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias androiddebugkey -dname "CN=AirLookClean" -keyalg RSA -keysize 2048 -validity 10000 >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$ROOT/AirLookClean.apk" "$BUILD/aligned.apk"

OUT="${OUT_APK:-$ROOT/AirLookClean.apk}"
[ "$OUT" = "$ROOT/AirLookClean.apk" ] || mv -f "$ROOT/AirLookClean.apk" "$OUT"
echo "完成: $OUT"
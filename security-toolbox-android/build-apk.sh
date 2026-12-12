#!/usr/bin/env bash
# 安防工具箱 —— 前端构建 + 手工打包 APK（无需 Gradle/AGP）
# 依赖：jdk8（javac）、Android SDK build-tools 33.0.2、platforms/android-33
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
WEB="$ROOT/../security-toolbox"
export JAVA_HOME="${JAVA_HOME:-/home/user/jdk8}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
BT="$ANDROID_SDK_ROOT/build-tools/33.0.2"
PLATFORM="$ANDROID_SDK_ROOT/platforms/android-33/android.jar"

echo "[1/6] 构建前端"
cd "$WEB" && npm run build >/dev/null

echo "[2/6] 同步 Web 产物到 assets/www"
rm -rf "$ROOT/assets/www"
mkdir -p "$ROOT/assets/www"
cp -r "$WEB/dist/output/." "$ROOT/assets/www/"
cp -r "$WEB/dist/output_resource/assets" "$ROOT/assets/www/assets"
rm -f "$ROOT/assets/www/routes.json"

cd "$ROOT"
rm -rf build && mkdir -p build/gen build/classes build/dex

echo "[3/6] aapt2 编译资源与链接"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" \
  --manifest AndroidManifest.xml -R build/res.zip --java build/gen \
  --auto-add-overlay --min-sdk-version 24 --target-sdk-version ${TARGET_SDK:-33} -A assets

echo "[4/6] javac 编译 Java"
"$JAVA_HOME/bin/javac" -source 1.8 -target 1.8 -bootclasspath "$PLATFORM" \
  -encoding UTF-8 -nowarn -d build/classes \
  $(find src build/gen -name "*.java")

echo "[5/6] d8 生成 classes.dex"
"$BT/d8" --lib "$PLATFORM" --min-api 24 --output build/dex \
  $(find build/classes -name "*.class")

cp build/base.apk build/unsigned.apk
(cd build && zip -q -j unsigned.apk dex/classes.dex)
# 原生 UVC 驱动（libuvc + libjpeg-turbo + libusb100），必须不压缩打包，运行时按 abi 直接 mmap
if [ -d "$ROOT/native-libs" ]; then
  (cd "$ROOT/native-libs" && zip -q -0 -r "$ROOT/build/unsigned.apk" lib)
fi
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk

echo "[6/6] 签名"
# 签名密钥优先用仓库自带的 debug.keystore（口令固定 android），本地与 CI 产物签名一致，可互相覆盖升级。
# 仓库里存的是 base64 文本 debug.keystore.b64，缺失时自动解出到 ~/.android/。
KS="${ANFANG_KEYSTORE:-$ROOT/debug.keystore}"
if [ ! -f "$KS" ] && [ -f "$ROOT/debug.keystore.b64" ]; then
  KS="$HOME/.android/debug.keystore"
  mkdir -p "$(dirname "$KS")"
  base64 -d "$ROOT/debug.keystore.b64" > "$KS"
fi
mkdir -p "$(dirname "$KS")"
[ -f "$KS" ] || "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -alias androiddebugkey \
  -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Android Debug,O=Android,C=US"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey --out build/anfang-toolbox-1.11.1.apk build/aligned.apk
"$BT/apksigner" verify build/anfang-toolbox-1.11.1.apk && echo "OK -> build/anfang-toolbox-1.11.1.apk"
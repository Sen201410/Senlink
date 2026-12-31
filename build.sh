#!/bin/bash
# SenLink APK 手工打包（无 Gradle）：javac -> d8 -> aapt2 link -> zipalign -> apksigner
# 前置：
#   - JDK 17（JAVA_HOME 指向它，或 javac/keytool 在 PATH）
#   - Android SDK build-tools 34.0.0 与 platform android-34
#     可用环境变量 ANDROID_HOME / ANDROID_SDK_ROOT 指定 SDK 目录，
#     或把 sdk/ 放在本仓库根目录（sdk/build-tools/34.0.0、sdk/platforms/android-34）。
#   - zip 命令
# 签名：首次运行自动生成 build/debug.keystore（自签 debug 密钥，密码取
#   环境变量 SENLINK_KEYSTORE_PASS，未设置时用公开的 debug 默认值）。
#   正式分发请换自己的 keystore 并妥善保管，不要提交到仓库。
set -e
cd "$(dirname "$0")"
if [ -n "$JAVA_HOME" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-sdk}}"
BT="$SDK_DIR/build-tools/34.0.0"
AJ="$SDK_DIR/platforms/android-34/android.jar"
KS_PASS="${SENLINK_KEYSTORE_PASS:-android}"
# libbox: sing-box core AAR, build it yourself (see README), unzip to core/libbox-aar/
LIBBOX="${LIBBOX_DIR:-core/libbox-aar}"
mkdir -p build/classes build/dex
javac -encoding UTF-8 -source 17 -target 17 -cp "$AJ:$LIBBOX/classes.jar" -d build/classes \
  app/src/com/senlink/app/MainActivity.java app/src/com/senlink/app/SenLinkVpnService.java app/src/com/senlink/app/SenLinkLatency.java
"$BT/d8" --lib "$AJ" --min-api 26 --output build/dex $(find build/classes -name '*.class') "$LIBBOX/classes.jar"
"$BT/aapt2" compile --dir app/res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJ" --manifest app/AndroidManifest.xml -A app/assets --min-sdk-version 26 --target-sdk-version 34 build/res.zip
cp build/dex/classes.dex build/classes.dex
mkdir -p build/lib/arm64-v8a && cp "$LIBBOX/jni/arm64-v8a/libbox.so" build/lib/arm64-v8a/
(cd build && zip -q unsigned.apk classes.dex && zip -q -r unsigned.apk lib)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
[ -f build/debug.keystore ] || keytool -genkeypair -keystore build/debug.keystore -storepass "$KS_PASS" -keypass "$KS_PASS" -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=SenLink Debug"
"$BT/apksigner" sign --ks build/debug.keystore --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" --out senlink.apk build/aligned.apk
"$BT/apksigner" verify senlink.apk && echo BUILD_OK && ls -lh senlink.apk

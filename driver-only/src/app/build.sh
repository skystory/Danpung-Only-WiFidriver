#!/bin/bash
# 상태 화면 앱 빌드: aapt → javac → d8 → zip → zipalign → apksigner (Android 4.4 = API 19)
set -e
cd "$(dirname "$0")"
ANDROID_JAR=/usr/lib/android-sdk/platforms/android-23/android.jar
D8_JAR=/home/claude/tools/jadx/lib/jadx-1.5.1-all.jar
KEYSTORE=release.keystore
rm -rf build && mkdir -p build/gen build/classes build/dex
aapt package -f -M AndroidManifest.xml -S res -I "$ANDROID_JAR" -F build/res.apk -J build/gen
javac -source 8 -target 8 -Xlint:-options -Xlint:deprecation -encoding UTF-8 -bootclasspath "$ANDROID_JAR" -cp "$ANDROID_JAR" -d build/classes \
      $(find build/gen -name R.java) $(find src -name '*.java')
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 19 --lib "$ANDROID_JAR" --output build/dex $(find build/classes -name '*.class')
cp build/res.apk build/unsigned.apk
(cd build/dex && zip -q -u ../unsigned.apk classes.dex)
zipalign -f 4 build/unsigned.apk build/aligned.apk
[ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -alias danpungwifi -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass danpungwifi -keypass danpungwifi -dname 'CN=Danpung-Only-WiFidriver,O=skystory,C=KR' >/dev/null 2>&1
apksigner sign --ks "$KEYSTORE" --ks-key-alias danpungwifi --ks-pass pass:danpungwifi --key-pass pass:danpungwifi \
      --min-sdk-version 19 --v1-signing-enabled true --v2-signing-enabled true --out build/DanpungWifiStatus.apk build/aligned.apk
apksigner verify --min-sdk-version 19 --verbose build/DanpungWifiStatus.apk | head -4

#!/bin/bash
set -euo pipefail
export JAVA_HOME=$HOME/jdk17 PATH=$HOME/jdk17/bin:$PATH
BT=$HOME/android-sdk/build-tools/34.0.0
AJAR=$HOME/android-sdk/platforms/android-34/android.jar
cd "$(dirname "$0")"
rm -rf build && mkdir -p build/classes build/dex build/res-compiled
$BT/aapt2 compile --dir res -o build/res-compiled/res.zip
$BT/aapt2 link -o build/app-unsigned.apk -I "$AJAR" \
  --manifest AndroidManifest.xml -A assets \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 6 --version-name 6.0 \
  build/res-compiled/res.zip
javac -encoding UTF-8 -source 17 -target 17 -cp "$AJAR" -d build/classes \
  src/com/xiaolin/phonecontrol/*.java
$BT/d8 --lib "$AJAR" --min-api 26 --output build/dex $(find build/classes -name '*.class')
cd build/dex && zip -q ../app-unsigned.apk classes.dex && cd ../..
$BT/zipalign -f -p 4 build/app-unsigned.apk build/app-aligned.apk
if [ ! -f phonecontrol.keystore ]; then
  keytool -genkeypair -keystore phonecontrol.keystore -alias phonecontrol -keyalg RSA -keysize 2048 \
    -validity 10950 -storepass phonecontrol123 -keypass phonecontrol123 \
    -dname "CN=MusePhoneControl, OU=SparePhone, O=xiaolin, C=CN"
fi
mkdir -p "$HOME/workspace/your_files"
$BT/apksigner sign --ks phonecontrol.keystore --ks-pass pass:phonecontrol123 --key-pass pass:phonecontrol123 \
  --out "$HOME/workspace/your_files/muse-phone-control-v6.apk" build/app-aligned.apk
$BT/apksigner verify --verbose "$HOME/workspace/your_files/muse-phone-control-v6.apk"
$BT/aapt2 dump badging "$HOME/workspace/your_files/muse-phone-control-v6.apk" | sed -n "1,12p"
ls -lh "$HOME/workspace/your_files/muse-phone-control-v6.apk"

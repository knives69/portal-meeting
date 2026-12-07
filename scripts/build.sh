#!/usr/bin/env bash
#
# scripts/build.sh — Fast zero-Gradle build script for Portal Meeting v2.2.1 (zero root / zero uid 0)
#
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="${ROOT_DIR}/app/src/main"
LIBS_DIR="${ROOT_DIR}/libs"
OUT_DIR="${ROOT_DIR}/build"

ANDROID_JAR="/home/nuc/android-sdk/platforms/android-29/android.jar"
AAPT2="/home/nuc/deep_carve/bt/aapt2"
ZIPALIGN="/home/nuc/deep_carve/bt/zipalign"
APKSIGNER="/home/nuc/deep_carve/bt/apksigner"
D8="$(find /home/nuc/android-sdk -name d8 2>/dev/null | head -n 1 || true)"
if [ -z "${D8}" ] || [ ! -f "${D8}" ]; then
    D8="/home/nuc/deep_carve/bt/d8"
fi

KEYSTORE="${HOME}/.android/debug.keystore"
if [ ! -f "${KEYSTORE}" ]; then
    mkdir -p "$(dirname "${KEYSTORE}")"
    keytool -genkeypair -v -keystore "${KEYSTORE}" -storepass android \
        -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}/gen" "${OUT_DIR}/classes" "${OUT_DIR}/lib/arm64-v8a"

echo "[1/6] Compiling resources..."
"${AAPT2}" compile --dir "${APP_DIR}/res" -o "${OUT_DIR}/comp.zip"

echo "[2/6] Linking APK (with assets & uncompressed .tflite)..."
"${AAPT2}" link -o "${OUT_DIR}/base.apk" \
    -I "${ANDROID_JAR}" \
    --manifest "${APP_DIR}/AndroidManifest.xml" \
    --java "${OUT_DIR}/gen" \
    -A "${APP_DIR}/assets" \
    -0 .tflite \
    --min-sdk-version 26 \
    --target-sdk-version 28 \
    "${OUT_DIR}/comp.zip"

echo "[3/6] Compiling Java sources..."
JARS=("${LIBS_DIR}"/*.jar "${LIBS_DIR}/deps"/*.jar)
CP="${ANDROID_JAR}$(printf ':%s' "${JARS[@]}")"
find "${APP_DIR}/java" "${OUT_DIR}/gen" -name '*.java' > "${OUT_DIR}/sources.txt"
javac -source 8 -target 8 -nowarn -cp "${CP}" -d "${OUT_DIR}/classes" @"${OUT_DIR}/sources.txt"

echo "[4/6] Running D8..."
"${D8}" --min-api 26 --lib "${ANDROID_JAR}" --output "${OUT_DIR}/" \
    $(find "${OUT_DIR}/classes" -name '*.class') \
    "${JARS[@]}"

echo "[5/6] Packaging APK + native MediaPipe JNI..."
cp "${OUT_DIR}/base.apk" "${OUT_DIR}/unsigned.apk"
cp "${LIBS_DIR}/arm64-v8a/"*.so "${OUT_DIR}/lib/arm64-v8a/"
(cd "${OUT_DIR}" && zip -q -u unsigned.apk classes*.dex && zip -q -0 -r unsigned.apk lib)

echo "[6/6] Aligning & Signing..."
"${ZIPALIGN}" -f 4 "${OUT_DIR}/unsigned.apk" "${OUT_DIR}/aligned.apk"
"${APKSIGNER}" sign \
    --ks "${KEYSTORE}" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "${ROOT_DIR}/portal-meeting.apk" \
    "${OUT_DIR}/aligned.apk"

"${APKSIGNER}" verify -v "${ROOT_DIR}/portal-meeting.apk" >/dev/null
echo "SUCCESS! Created ${ROOT_DIR}/portal-meeting.apk"
ls -lh "${ROOT_DIR}/portal-meeting.apk"

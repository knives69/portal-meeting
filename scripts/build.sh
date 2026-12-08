#!/usr/bin/env bash
#
# scripts/build.sh — Fast zero-Gradle build script for Portal Meeting v2.3.0 (zero root / zero uid 0)
#
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="${ROOT_DIR}/app/src/main"
LIBS_DIR="${ROOT_DIR}/libs"
OUT_DIR="${ROOT_DIR}/build"

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/home/nuc/android-sdk}}"
BT_DIR="$(ls -1d "${SDK_ROOT}/build-tools/"* 2>/dev/null | sort -V | tail -n 1 || true)"
ANDROID_JAR="${ANDROID_JAR:-${SDK_ROOT}/platforms/android-29/android.jar}"
AAPT2="${AAPT2:-$(command -v aapt2 || echo "${BT_DIR}/aapt2")}"
ZIPALIGN="${ZIPALIGN:-$(command -v zipalign || echo "${BT_DIR}/zipalign")}"
APKSIGNER="${APKSIGNER:-$(command -v apksigner || echo "${BT_DIR}/apksigner")}"
D8="${D8:-$(command -v d8 || echo "${BT_DIR}/d8")}"
[ -x "${AAPT2}" ] || AAPT2="/home/nuc/deep_carve/bt/aapt2"
[ -x "${ZIPALIGN}" ] || ZIPALIGN="/home/nuc/deep_carve/bt/zipalign"
[ -x "${APKSIGNER}" ] || APKSIGNER="/home/nuc/deep_carve/bt/apksigner"
[ -x "${D8}" ] || D8="/home/nuc/deep_carve/bt/d8"

KEYSTORE="${KEYSTORE:-${HOME}/.android/debug.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASS:-android}"
if [ ! -f "${KEYSTORE}" ]; then
    mkdir -p "$(dirname "${KEYSTORE}")"
    keytool -genkeypair -v -keystore "${KEYSTORE}" -storepass "${KEYSTORE_PASS}" \
        -alias "${KEY_ALIAS}" -keypass "${KEY_PASS}" -keyalg RSA -keysize 2048 \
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
    --ks-pass "pass:${KEYSTORE_PASS}" \
    --ks-key-alias "${KEY_ALIAS}" \
    --key-pass "pass:${KEY_PASS}" \
    --out "${ROOT_DIR}/portal-meeting.apk" \
    "${OUT_DIR}/aligned.apk"

"${APKSIGNER}" verify -v "${ROOT_DIR}/portal-meeting.apk" >/dev/null
echo "SUCCESS! Created ${ROOT_DIR}/portal-meeting.apk"
ls -lh "${ROOT_DIR}/portal-meeting.apk"

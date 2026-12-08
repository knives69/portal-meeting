#!/usr/bin/env bash
#
# scripts/fetch-deps.sh — Download MediaPipe tasks-vision:1.0.0 & transitive JARs into libs/
#
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="${ROOT_DIR}/libs"
TMP="${ROOT_DIR}/tmp_dl"
GMAVEN="https://dl.google.com/dl/android/maven2"
MCENTRAL="https://repo1.maven.org/maven2"

mkdir -p "${LIBS_DIR}/deps" "${LIBS_DIR}/arm64-v8a" "${TMP}"

curl -fsSL "${GMAVEN}/com/google/mediapipe/tasks-vision/1.0.0/tasks-vision-1.0.0.aar" -o "${TMP}/tasks-vision.aar"
curl -fsSL "${GMAVEN}/com/google/mediapipe/tasks-core/1.0.0/tasks-core-1.0.0.aar" -o "${TMP}/tasks-core.aar"
curl -fsSL "${GMAVEN}/com/google/android/datatransport/transport-api/3.0.0/transport-api-3.0.0.aar" -o "${TMP}/transport-api.aar"
curl -fsSL "${GMAVEN}/com/google/android/datatransport/transport-runtime/3.1.0/transport-runtime-3.1.0.aar" -o "${TMP}/transport-runtime.aar"
curl -fsSL "${GMAVEN}/com/google/android/datatransport/transport-backend-cct/3.1.0/transport-backend-cct-3.1.0.aar" -o "${TMP}/transport-backend-cct.aar"
curl -fsSL "${GMAVEN}/androidx/annotation/annotation/1.1.0/annotation-1.1.0.jar" -o "${LIBS_DIR}/deps/androidx-annotation.jar"

unzip -p "${TMP}/tasks-vision.aar" classes.jar > "${LIBS_DIR}/mediapipe-tasks-vision.jar"
unzip -p "${TMP}/tasks-core.aar" classes.jar > "${LIBS_DIR}/mediapipe-tasks-core.jar"
unzip -p "${TMP}/tasks-core.aar" jni/arm64-v8a/libmediapipe_tasks_jni.so > "${LIBS_DIR}/arm64-v8a/libmediapipe_tasks_jni.so"
unzip -p "${TMP}/transport-api.aar" classes.jar > "${LIBS_DIR}/deps/transport-api.jar"
unzip -p "${TMP}/transport-runtime.aar" classes.jar > "${LIBS_DIR}/deps/transport-runtime.jar"
unzip -p "${TMP}/transport-backend-cct.aar" classes.jar > "${LIBS_DIR}/deps/transport-backend-cct.jar"

curl -fsSL "${MCENTRAL}/com/google/guava/guava/27.0.1-android/guava-27.0.1-android.jar" -o "${LIBS_DIR}/deps/guava.jar"
curl -fsSL "${MCENTRAL}/com/google/guava/failureaccess/1.0.1/failureaccess-1.0.1.jar" -o "${LIBS_DIR}/deps/failureaccess.jar"
curl -fsSL "${MCENTRAL}/com/google/flogger/flogger/0.6/flogger-0.6.jar" -o "${LIBS_DIR}/deps/flogger.jar"
curl -fsSL "${MCENTRAL}/com/google/flogger/flogger-system-backend/0.6/flogger-system-backend-0.6.jar" -o "${LIBS_DIR}/deps/flogger-system-backend.jar"
curl -fsSL "${MCENTRAL}/com/google/protobuf/protobuf-javalite/4.26.1/protobuf-javalite-4.26.1.jar" -o "${LIBS_DIR}/deps/protobuf-javalite.jar"
curl -fsSL "${MCENTRAL}/javax/inject/javax.inject/1/javax.inject-1.jar" -o "${LIBS_DIR}/deps/javax-inject.jar"

rm -rf "${TMP}"
echo "Verifying SHA-256 checksums..."
(cd "${LIBS_DIR}" && sha256sum -c - <<'CHECKSUMS'
59708f0daa04d24d42e48de7a3c2b73fff12e460004266b026787274effe700a  ./arm64-v8a/libmediapipe_tasks_jni.so
d38d63edb30f1467818d50aaf05f8a692dea8b31392a049bfa991b159ad5b692  ./deps/androidx-annotation.jar
a171ee4c734dd2da837e4b16be9df4661afab72a41adaf31eb84dfdaf936ca26  ./deps/failureaccess.jar
3145669db60c7b1d63b4e1f7137ea1a5de6ea91c516a68e8cfdd25794d81b7c4  ./deps/flogger.jar
af7f9f049c79f67941e1e47637b20634594788398aa0aabcddbc7af0af3df5b1  ./deps/flogger-system-backend.jar
caf0955aed29a1e6d149f85cfb625a89161b5cf88e0e246552b7ffa358204e28  ./deps/guava.jar
91c77044a50c481636c32d916fd89c9118a72195390452c81065080f957de7ff  ./deps/javax-inject.jar
ae83d2b063988c4565462845269472ddc817117506b6e467a2c3222c96636829  ./deps/protobuf-javalite.jar
f4c3c4136b405671ac98e38356f07bb7501f6db00a20f34d85cb3094513f98ac  ./deps/transport-api.jar
a90a6b1e86e69e939d616fccc933466bf5d7b215d261e08451f0651cb3781253  ./deps/transport-backend-cct.jar
70892e72cdb19765624f490d88de4c903053648ef437f341e275684c092d9471  ./deps/transport-runtime.jar
de1322e89f201b8cd4f0be52c577fd70fe4edb64d16e0d9e8c02b340f2805602  ./mediapipe-tasks-core.jar
e7edf3608c461a843fa987ed438ad1bf7f87ba7b9d2fea9a78a0c9e13f10302e  ./mediapipe-tasks-vision.jar
CHECKSUMS
)
echo "Dependencies fetched and verified in ${LIBS_DIR}"

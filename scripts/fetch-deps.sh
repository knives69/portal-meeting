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
echo "Dependencies fetched into ${LIBS_DIR}"

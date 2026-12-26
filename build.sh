#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"

./gradlew assembleDebug --no-daemon

APK="app/build/outputs/apk/debug/app-debug.apk"
mkdir -p dist
cp "$APK" dist/Svitlo.apk

echo "APK готов: dist/Svitlo.apk"
md5sum dist/Svitlo.apk

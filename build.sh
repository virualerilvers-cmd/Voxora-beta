#!/usr/bin/env bash
# Build APK debug Reactive Sticker LIVE di VM Muse.
# Mengenkapsulasi keunikan jaringan VM: tool Java harus koneksi langsung
# (env proxy dicabut) dan socket loopback IPv4 diterjemahkan ke ::1
# lewat shim loopback6.so. Lihat MEMORY.md / setup-tahap0.sh.
set -euo pipefail

TC="$HOME/workspace/android-toolchain"
PROJ="$HOME/workspace/reactive-sticker-live"
export JAVA_HOME="$TC/jdk-17"
export ANDROID_HOME="$TC/android-sdk"
export ANDROID_SDK_ROOT="$TC/android-sdk"
export PATH="$TC/jdk-17/bin:$PATH"
export JAVA_OPTS=""
export GRADLE_OPTS=""
cd "$PROJ"
echo "sdk.dir=$TC/android-sdk" > local.properties
mkdir -p dist

env -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY \
    -u http_proxy -u https_proxy -u all_proxy \
    LD_PRELOAD="$TC/loopback6.so" \
    ./gradlew --no-daemon -Dkotlin.compiler.execution.strategy=in-process \
    assembleDebug --console=plain

VERSION=$(grep -o 'versionName = "[^"]*"' app/build.gradle.kts | cut -d'"' -f2)
APK="dist/Voxora-${VERSION}-debug.apk"
cp app/build/outputs/apk/debug/app-debug.apk "$APK"
"$TC/android-sdk/build-tools/36.0.0/aapt" dump badging "$APK" | head -5 || true
"$TC/android-sdk/build-tools/36.0.0/apksigner" verify "$APK" && echo "apksigner verify: OK"
ls -lh "$APK"
sha256sum "$APK"

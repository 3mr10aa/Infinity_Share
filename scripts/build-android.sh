#!/usr/bin/env bash
# Build the Android debug APK from this Linux box.
# Prerequisites (not yet installed here): OpenJDK 17, Android cmdline-tools,
# platform-tools, platforms;android-35, build-tools, NDK 27/28, cargo-ndk,
# Rust Android targets. See docs/phase1.md.
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$HOME/.cargo/bin:$PATH"

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 \
  -o apps/android/app/src/main/jniLibs \
  build --release -p continuum-share-ffi

cargo run -p continuum-share-ffi --features cli --bin uniffi-bindgen -- generate \
  --library target/release/libcontinuum_share_ffi.so \
  --language kotlin \
  --out-dir apps/android/app/src/main/java

cd apps/android
./gradlew assembleDebug
echo "APK: apps/android/app/build/outputs/apk/debug/app-debug.apk"

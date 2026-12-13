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

# الـbindgen بيقرا الـmetadata من رموز المكتبة. بروفايل release في Cargo.toml فيه
# strip = "symbols"، فالرموز بتتشال وبيطلع «no crate metadata» وصفر ملفات.
# بنبني نسخة debug للمكتبة على الهوست (من غير strip) للـbindings بس — نفس الـmetadata.
cargo build -p continuum-share-ffi --lib
cargo run -p continuum-share-ffi --bin uniffi-bindgen -- generate \
  --library target/debug/libcontinuum_share_ffi.so \
  --language kotlin \
  --out-dir apps/android/app/src/main/java

# فشل صامت ممنوع: لو الملف ما اتولدش، السكربت يقف بدل ما يكمّل بbindings قديمة
test -s apps/android/app/src/main/java/uniffi/continuum_share_ffi/continuum_share_ffi.kt \
  || { echo "uniffi bindings not generated" >&2; exit 1; }

cd apps/android
./gradlew assembleDebug
echo "APK: apps/android/app/build/outputs/apk/debug/app-debug.apk"

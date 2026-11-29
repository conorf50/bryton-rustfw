#!/bin/sh
# Builds the Rust core (app/core) for Android phones (arm64) and writes the Kotlin bindings with UniFFI's bindgen.
# Output (gitignored): app/android/Generated/ (jniLibs/ and kotlin/, both read by app/build.gradle.kts).
# Run it before building the app; Gradle does not run it. Needs `cargo install cargo-ndk`,
# `rustup target add aarch64-linux-android` and ANDROID_NDK_HOME set to the NDK named in app/build.gradle.kts.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
core=$(cd "$here/../core" && pwd)
out="$here/Generated"
name=bryton_app_core
cd "$core"

rm -rf "$out"
mkdir -p "$out/jniLibs" "$out/kotlin"
cargo ndk -t arm64-v8a -o "$out/jniLibs" build --release

# library mode: the bindings are read from the compiled library's metadata
cargo run --release --features bindgen --target aarch64-apple-darwin --bin uniffi-bindgen -- \
    generate --library "target/aarch64-linux-android/release/lib$name.so" --language kotlin --no-format --out-dir "$out/kotlin"
echo "built $out"

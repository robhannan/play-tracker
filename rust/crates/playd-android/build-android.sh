#!/bin/sh
# Builds libplayd_android.so for the SHIELD (WP16 R8) and puts it where :app packs it. :app's Gradle build runs this
# (task cargoAndroid); it also runs by hand:
#   ANDROID_NDK_HOME=<ndk> rust/crates/playd-android/build-android.sh <jniLibs dir>   -> <dir>/arm64-v8a/libplayd_android.so
# Needs the toolchain of rust/rust-toolchain.toml with the aarch64-linux-android target
# (rustup target add aarch64-linux-android), the NDK, and node and npm (playd-core's build.rs compiles the page scripts).
# No other toolchain change: the NDK's clang compiles the C code (SQLite, ring) and links, for API 28 (:app's minSdk).
set -eu
out=${1:?jniLibs output directory}
ndk=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the NDK (android.ndkVersion in android/app/build.gradle.kts)}
api=28
triple=aarch64-linux-android
case "$(uname -s)" in
  Darwin) tag=darwin-x86_64 ;;   # the NDK's macOS build is universal, under this name on Apple silicon too
  Linux) tag=linux-x86_64 ;;
  *) echo "no NDK prebuilt for $(uname -s)" >&2; exit 2 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$tag/bin"
[ -x "$bin/$triple$api-clang" ] || { echo "no $triple$api-clang in $bin" >&2; exit 2; }
export "CC_aarch64_linux_android=$bin/$triple$api-clang" "AR_aarch64_linux_android=$bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/$triple$api-clang"
# Small, as the SHIELD budget counts (section 3); the release profile in Cargo.toml stays the server's. Measured in R8:
# default 10.6 MB, + fat LTO and one codegen unit 9.9 MB, + opt-level s 8.3 MB, z 7.3 MB (s keeps derive and the
# report's rendering at speed; see docs/PLAN.md, "WP16 · R8"). Symbols stripped; the JNI entry points stay exported.
export CARGO_PROFILE_RELEASE_STRIP=symbols CARGO_PROFILE_RELEASE_LTO=fat CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1
export CARGO_PROFILE_RELEASE_OPT_LEVEL=s
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
target_dir=${CARGO_TARGET_DIR:-$(pwd)/target}
cargo build --locked --release --target "$triple" -p playd-android
mkdir -p "$out/arm64-v8a"
cp "$target_dir/$triple/release/libplayd_android.so" "$out/arm64-v8a/libplayd_android.so.tmp"
mv "$out/arm64-v8a/libplayd_android.so.tmp" "$out/arm64-v8a/libplayd_android.so"

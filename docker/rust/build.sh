#!/bin/sh
# Builds a static musl `playd` for one architecture (WP16 R6), on any build machine: the Dockerfile's builder (Linux, amd64
# or arm64) and a Mac alike. Needs the toolchain of rust/rust-toolchain.toml with the two musl targets, zig on the PATH
# (the C compiler, docker/rust/zig-cc), and node and npm (playd-core's build.rs compiles the page scripts).
#   docker/rust/build.sh amd64|arm64      -> rust/target/<triple>/release/playd
set -eu
case "${1:?amd64 or arm64}" in
  amd64) triple=x86_64-unknown-linux-musl; zig=x86_64-linux-musl ;;
  arm64) triple=aarch64-unknown-linux-musl; zig=aarch64-linux-musl ;;
  *) echo "unknown architecture: $1" >&2; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd)
env=$(echo "$triple" | tr 'a-z-' 'A-Z_')
lower=$(echo "$triple" | tr '-' '_')
export ZIG_CC_TARGET="$zig"
export "CC_$lower=$here/zig-cc" "AR_$lower=$here/zig-ar"
# rustc's own lld links against the musl libc and start files the Rust target ships (static, no zig link step).
export "CARGO_TARGET_${env}_LINKER=rust-lld"
# flate2's zlib backend: always build zlib from source and link it statically, never a system libz found by pkg-config.
export LIBZ_SYS_STATIC=1
# No symbol table in the image (panics still print their message; RUST_BACKTRACE frames show addresses only).
export CARGO_PROFILE_RELEASE_STRIP=symbols
cd "$here/../../rust"
exec cargo build --locked --release --target "$triple" -p playd

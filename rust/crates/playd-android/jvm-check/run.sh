#!/bin/sh
# The hand-written JNI layer (rust/crates/playd-android/src/jni.rs) against a real JVM, with -Xcheck:jni (WP16 R8). The library is built for this
# machine; Java classes with Native.kt's and NativeShell.kt's methods drive it (see src/). Needs a JDK (17 or later) on JAVA_HOME or the PATH.
#   rust/crates/playd-android/jvm-check/run.sh
set -eu
here=$(cd "$(dirname "$0")" && pwd)
rust="$here/../../.."
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
javac=${JAVA_HOME:+$JAVA_HOME/bin/}javac
(cd "$rust" && cargo build --locked -q -p playd-android)
target=${CARGO_TARGET_DIR:-$rust/target}
lib="$target/debug/libplayd_android.dylib"; [ -f "$lib" ] || lib="$target/debug/libplayd_android.so"
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
"$javac" -d "$work/classes" $(find "$here/src" -name '*.java')
"$java" -Xcheck:jni -Dplayd.lib="$lib" -cp "$work/classes" JniCheck "$work" "$rust/golden/schema/kotlin-v19.db" >"$work/out" 2>&1 || {
  cat "$work/out"; exit 1; }
# Any complaint of -Xcheck:jni fails the check, except one the JDK's own file code prints on macOS (temurin 17), seen before the library's first
# call and during calls that make no JNI call at all.
known='Warning: Calling other JNI functions in the scope of Get/ReleasePrimitiveArrayCritical or Get/ReleaseStringCritical'
if grep -v -F "$known" "$work/out" | grep -E -i 'warning|fatal|jni error|exception' >/dev/null; then cat "$work/out"; exit 1; fi
grep -v -F "$known" "$work/out"

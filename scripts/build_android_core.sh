#!/usr/bin/env bash
set -euo pipefail

# Builds the Rust core (core-ffi with the on-device engines) for the Android app and stages what
# the app build picks up:
#
#   <out>/jniLibs/arm64-v8a/liblocal_interpreter_core.so
#   <out>/kotlin/uniffi/local_interpreter_core/local_interpreter_core.kt   (UniFFI bindings, needs JNA)
#
# Only the core library is staged: the app already ships llama.cpp (built by its own CMake from the
# same android/vendor/llama.cpp), sherpa-onnx and libc++_shared, and the core uses those at runtime.
# The Gradle task `buildRustCore` (android/app/build.gradle.kts) runs this before every build;
# cargo only rebuilds what changed.
#
# Needs: Rust (rustup) with the aarch64-linux-android target, CMake (llama-sys builds the vendored
# llama.cpp; the Android SDK's CMake is used when none is on PATH), and ANDROID_NDK_HOME (Gradle
# passes the app's NDK).

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

OUT_DIR="${1:?usage: build_android_core.sh <out-dir>}"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the Android NDK directory}"
export ANDROID_NDK_HOME
API_LEVEL="${ANDROID_API_LEVEL:-29}"
export ANDROID_PLATFORM="android-${API_LEVEL}"

# Gradle started from an IDE or a non-login shell may not have the login shell's PATH (on macOS the
# Homebrew paths come from ~/.zprofile). rustup's cargo goes first; Homebrew's own `rust` formula
# has no Android standard library.
export PATH="${CARGO_HOME:-$HOME/.cargo}/bin:$PATH"
for dir in /opt/homebrew/opt/rustup/bin /usr/local/opt/rustup/bin /opt/homebrew/bin /usr/local/bin; do
  [[ -d "$dir" && ":$PATH:" != *":$dir:"* ]] && PATH="$PATH:$dir"
done
command -v cargo >/dev/null || { echo "cargo not found: install Rust with rustup (https://rustup.rs)" >&2; exit 1; }
if command -v rustup >/dev/null; then
  rustup target list --installed | grep -qx aarch64-linux-android || rustup target add aarch64-linux-android
elif [[ ! -d "$(rustc --print sysroot)/lib/rustlib/aarch64-linux-android" ]]; then
  echo "$(command -v cargo) has no aarch64-linux-android target and rustup is not installed: install Rust with rustup (https://rustup.rs)" >&2
  exit 1
fi

# CMake: the one on PATH, else the newest the Android SDK has (Android Studio installs it for the
# app's own native build). The SDK is the NDK's grandparent, or ANDROID_HOME / ANDROID_SDK_ROOT.
if ! command -v cmake >/dev/null; then
  for sdk in "$(dirname "$(dirname "$ANDROID_NDK_HOME")")" "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    [[ -n "$sdk" ]] || continue
    for bin in "$sdk"/cmake/*/bin; do
      [[ -x "$bin/cmake" ]] && SDK_CMAKE_BIN="$bin"
    done
    [[ -n "${SDK_CMAKE_BIN:-}" ]] && break
  done
  [[ -n "${SDK_CMAKE_BIN:-}" ]] || { echo "cmake not found: install CMake, or the Android SDK's CMake (SDK Manager → SDK Tools)" >&2; exit 1; }
  export PATH="$SDK_CMAKE_BIN:$PATH"
fi
echo "cargo: $(command -v cargo)  cmake: $(command -v cmake) ($(cmake --version | head -n1))"

# Plain cargo with the NDK's clang, as scripts/build_li_bench_android.sh does.
HOST_TAG=$(ls "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" | head -n1 || true)
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
NDK_CLANG="$NDK_BIN/aarch64-linux-android${API_LEVEL}-clang"
[[ -x "$NDK_CLANG" ]] || { echo "NDK clang not found: $NDK_CLANG" >&2; exit 1; }
export CC_aarch64_linux_android="$NDK_CLANG"
export CXX_aarch64_linux_android="${NDK_CLANG}++"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export RANLIB_aarch64_linux_android="$NDK_BIN/llvm-ranlib"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_CLANG"

cargo build --target aarch64-linux-android --release -p core-ffi --lib --features local-engine

LIB="target/aarch64-linux-android/release/liblocal_interpreter_core.so"
mkdir -p "$OUT_DIR"
rm -rf "$OUT_DIR/jniLibs" "$OUT_DIR/kotlin.tmp"
mkdir -p "$OUT_DIR/jniLibs/arm64-v8a"
cp "$LIB" "$OUT_DIR/jniLibs/arm64-v8a/"

# Bindings read from the Android library itself (library mode), so they match it exactly.
cargo run --release -p core-ffi --bin uniffi-bindgen -- generate \
  --library "$LIB" --language kotlin --out-dir "$OUT_DIR/kotlin.tmp"
KT="$OUT_DIR/kotlin.tmp/uniffi/local_interpreter_core/local_interpreter_core.kt"
grep -q "class LocalEngine" "$KT" || { echo "Kotlin bindings lack LocalEngine: was local-engine built?" >&2; exit 1; }
# Replace the bindings only when they changed, so Kotlin does not recompile them every build.
if [[ -f "$OUT_DIR/kotlin/uniffi/local_interpreter_core/local_interpreter_core.kt" ]] &&
   cmp -s "$KT" "$OUT_DIR/kotlin/uniffi/local_interpreter_core/local_interpreter_core.kt"; then
  rm -rf "$OUT_DIR/kotlin.tmp"
else
  rm -rf "$OUT_DIR/kotlin"
  mv "$OUT_DIR/kotlin.tmp" "$OUT_DIR/kotlin"
fi
echo "Rust core staged in $OUT_DIR"

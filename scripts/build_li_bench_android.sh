#!/usr/bin/env bash
set -euo pipefail

# Cross-compile the li-bench speed test (Rust translation + speech engines) and the Rust core library for
# Android arm64-v8a, and stage everything the tablet needs in one folder:
#
#   dist/li-bench-android/
#     li-bench                     the test program
#     liblocal_interpreter_core.so the Rust core with the on-device engines (core-ffi, feature local-engine)
#     kotlin/                      its UniFFI Kotlin bindings (package uniffi.local_interpreter_core, needs JNA)
#     libllama.so libggml*.so      llama.cpp, including every CPU variant (dotprod / i8mm / sve ...)
#     libc++_shared.so             C++ runtime from the NDK
#     libsherpa-onnx-c-api.so      speech recognition (sherpa-onnx v2.0.1, the same files the app
#     libonnxruntime.so            ships, from android/vendor/sherpa)
#     silero_vad.onnx test_zh.wav  VAD model and test recording bundled with the app
#     run.sh                       sets LD_LIBRARY_PATH and --lib-dir, passes the rest through
#
# Prerequisites: Android NDK (ANDROID_NDK_HOME), `rustup target add aarch64-linux-android`, python3.
# See core/crates/li-bench/README.md for the adb steps.

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the Android NDK directory (27.2.12479018 is what CI uses)}"
export ANDROID_NDK_HOME
API_LEVEL="${ANDROID_API_LEVEL:-29}"
export ANDROID_PLATFORM="android-${API_LEVEL}"

# Output folder: only ever empty a folder that is new, empty, or a bundle this script made.
MARKER=".li-bench-bundle"
OUT_DIR="${1:-$ROOT_DIR/dist/li-bench-android}"
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd -P)"
ROOT_REAL="$(pwd -P)"
case "$ROOT_REAL/" in
  "$OUT_DIR"/*) echo "refusing to use $OUT_DIR: it is the repository or one of its parent folders" >&2; exit 1 ;;
esac
if [[ "$OUT_DIR" == "/" || "$OUT_DIR" == "$(cd ~ && pwd -P)" ]]; then
  echo "refusing to use $OUT_DIR as the output folder" >&2
  exit 1
fi
if [[ -n "$(ls -A "$OUT_DIR")" && ! -f "$OUT_DIR/$MARKER" ]]; then
  echo "refusing to empty $OUT_DIR: it is not empty and was not made by this script" >&2
  exit 1
fi
find "$OUT_DIR" -mindepth 1 -delete
touch "$OUT_DIR/$MARKER"

rustup target add aarch64-linux-android >/dev/null 2>&1 || true

# Plain cargo with the NDK's clang (cargo-ndk would swallow the JSON messages read below).
HOST_TAG=$(ls "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" | head -n1 || true)
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
NDK_CLANG="$NDK_BIN/aarch64-linux-android${API_LEVEL}-clang"
[[ -x "$NDK_CLANG" ]] || { echo "NDK clang not found: $NDK_CLANG" >&2; exit 1; }
export CC_aarch64_linux_android="$NDK_CLANG"
export CXX_aarch64_linux_android="${NDK_CLANG}++"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export RANLIB_aarch64_linux_android="$NDK_BIN/llvm-ranlib"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_CLANG"

echo "==> Building li-bench + llama.cpp for arm64-v8a (API ${API_LEVEL})..."
CARGO_JSON="$(mktemp)"
trap 'rm -f "$CARGO_JSON"' EXIT
cargo build --target aarch64-linux-android --release -p li-bench \
  --message-format=json-render-diagnostics > "$CARGO_JSON"

cp target/aarch64-linux-android/release/li-bench "$OUT_DIR/"

echo "==> Building the Rust core library (core-ffi + local engines) for arm64-v8a..."
cargo build --target aarch64-linux-android --release -p core-ffi --lib --features local-engine
cp target/aarch64-linux-android/release/liblocal_interpreter_core.so "$OUT_DIR/"
# Kotlin bindings, read from the Android library itself (library mode), so they match it exactly.
cargo run --release -p core-ffi --bin uniffi-bindgen -- generate \
  --library "$OUT_DIR/liblocal_interpreter_core.so" --language kotlin --out-dir "$OUT_DIR/kotlin"
[[ -f "$OUT_DIR/kotlin/uniffi/local_interpreter_core/local_interpreter_core.kt" ]] || {
  echo "Kotlin bindings were not generated" >&2
  exit 1
}
grep -q "class LocalEngine" "$OUT_DIR/kotlin/uniffi/local_interpreter_core/local_interpreter_core.kt" || {
  echo "Kotlin bindings lack LocalEngine: was the local-engine feature built?" >&2
  exit 1
}

# llama.cpp's shared libraries live in llama-sys's build-script output folder. Cargo reports that
# folder in its JSON messages even when the build was cached, so this works on repeat runs too.
LLAMA_OUT=$(python3 - "$CARGO_JSON" <<'PY'
import json, sys
out = ""
for line in open(sys.argv[1], encoding="utf-8"):
    try:
        msg = json.loads(line)
    except ValueError:
        continue
    if msg.get("reason") == "build-script-executed" and "llama-sys" in msg.get("package_id", ""):
        out = msg["out_dir"]
print(out)
PY
)
if [[ -z "$LLAMA_OUT" || ! -d "$LLAMA_OUT" ]]; then
  echo "could not find llama-sys build output in cargo's messages" >&2
  exit 1
fi
for sub in lib lib64 bin; do
  if [[ -d "$LLAMA_OUT/$sub" ]]; then
    find "$LLAMA_OUT/$sub" -maxdepth 1 -type f -name '*.so' -exec cp {} "$OUT_DIR/" \;
  fi
done

LIBCXX=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so' 2>/dev/null | head -n1 || true)
if [[ -z "$LIBCXX" ]]; then
  echo "libc++_shared.so not found in $ANDROID_NDK_HOME" >&2
  exit 1
fi
cp "$LIBCXX" "$OUT_DIR/"

# Speech recognition: the app's sherpa-onnx libraries plus its bundled VAD model and test recording.
SHERPA_DIR="$ROOT_DIR/android/vendor/sherpa/jniLibs/arm64-v8a"
cp "$SHERPA_DIR/libsherpa-onnx-c-api.so" "$SHERPA_DIR/libonnxruntime.so" "$OUT_DIR/"
cp "$ROOT_DIR/android/app/src/main/assets/silero_vad.onnx" "$ROOT_DIR/android/app/src/main/assets/test_zh.wav" "$OUT_DIR/"

# Shared-library dependencies. Note: never pipe into `grep -q` here; with pipefail the writer can
# die of SIGPIPE when grep exits early, which made this check silently skip libomp.so on macOS.
READELF="$NDK_BIN/llvm-readelf"
[[ -x "$READELF" ]] || { echo "llvm-readelf not found at $READELF" >&2; exit 1; }
needed_libs() {
  "$READELF" -d "$OUT_DIR/li-bench" "$OUT_DIR"/*.so 2>/dev/null | sed -n 's/.*(NEEDED).*\[\(.*\)\].*/\1/p' | sort -u
}

# If the NDK linked OpenMP dynamically (it does for the ggml CPU backends), ship its runtime too.
if [[ " $(needed_libs | tr '\n' ' ') " == *" libomp.so "* ]]; then
  LIBOMP=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/aarch64/libomp.so' 2>/dev/null | head -n1 || true)
  [[ -n "$LIBOMP" ]] || { echo "libomp.so is needed but was not found in the NDK" >&2; exit 1; }
  cp "$LIBOMP" "$OUT_DIR/"
fi

cat > "$OUT_DIR/run.sh" <<'EOF'
#!/system/bin/sh
# Usage (on the device):
#   sh run.sh --model /data/local/tmp/li/model.gguf [options]      translation speed
#   sh run.sh asr --sensevoice /data/local/tmp/li/sensevoice [options]  speech recognition speed
#   sh run.sh fluid --model ... --xasr /data/local/tmp/li/xasr [options]   live fluid pipeline
DIR=$(cd "$(dirname "$0")" && pwd)
export LD_LIBRARY_PATH="$DIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
if [ "$1" = "asr" ] || [ "$1" = "fluid" ]; then
  MODE="$1"
  shift
  exec "$DIR/li-bench" "$MODE" --lib-dir "$DIR" "$@"
fi
exec "$DIR/li-bench" --lib-dir "$DIR" "$@"
EOF
chmod +x "$OUT_DIR/li-bench" "$OUT_DIR/run.sh"

for lib in libllama.so libggml.so libggml-base.so libsherpa-onnx-c-api.so libonnxruntime.so liblocal_interpreter_core.so; do
  [[ -f "$OUT_DIR/$lib" ]] || { echo "missing $lib in $OUT_DIR" >&2; exit 1; }
done
if ! ls "$OUT_DIR"/libggml-cpu*.so >/dev/null 2>&1; then
  echo "no CPU backend variants (libggml-cpu*.so) in $OUT_DIR" >&2
  exit 1
fi

# Every library the program or a bundled library needs must be in the bundle or be one of
# Android's public system libraries; otherwise it fails on the tablet with "library not found".
SYSTEM_LIBS=" libc.so libm.so libdl.so liblog.so libandroid.so libz.so libstdc++.so libjnigraphics.so \
libEGL.so libGLESv1_CM.so libGLESv2.so libGLESv3.so libOpenSLES.so libOpenMAXAL.so libmediandk.so \
libvulkan.so libnativewindow.so libsync.so libcamera2ndk.so libneuralnetworks.so libaaudio.so \
libamidi.so libbinder_ndk.so "
missing=()
while IFS= read -r lib; do
  [[ -z "$lib" || -f "$OUT_DIR/$lib" || "$SYSTEM_LIBS" == *" $lib "* ]] || missing+=("$lib")
done < <(needed_libs)
if (( ${#missing[@]} )); then
  echo "bundle is missing libraries that the binaries need: ${missing[*]}" >&2
  exit 1
fi

echo "==> Staged in $OUT_DIR:"
ls -lh "$OUT_DIR"

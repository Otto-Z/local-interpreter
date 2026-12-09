#!/usr/bin/env bash
set -euo pipefail

# Cross-compile the li-bench speed test (Rust llama engine) for Android arm64-v8a and stage
# everything the tablet needs in one folder:
#
#   dist/li-bench-android/
#     li-bench                     the test program
#     libllama.so libggml*.so      llama.cpp, including every CPU variant (dotprod / i8mm / sve ...)
#     libc++_shared.so             C++ runtime from the NDK
#     run.sh                       sets LD_LIBRARY_PATH and --lib-dir, passes the rest through
#
# Prerequisites: Android NDK (ANDROID_NDK_HOME), `rustup target add aarch64-linux-android`,
# `cargo install cargo-ndk`. See core/crates/li-bench/README.md for the adb steps.

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the Android NDK directory (27.2.12479018 is what CI uses)}"
export ANDROID_NDK_HOME
API_LEVEL="${ANDROID_API_LEVEL:-29}"
export ANDROID_PLATFORM="android-${API_LEVEL}"

OUT_DIR="${1:-$ROOT_DIR/dist/li-bench-android}"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

rustup target add aarch64-linux-android >/dev/null 2>&1 || true

echo "==> Building li-bench + llama.cpp for arm64-v8a (API ${API_LEVEL})..."
LLAMA_SYS_COPY_LIBS_TO="$OUT_DIR" \
  cargo ndk -t arm64-v8a -P "$API_LEVEL" build --release -p li-bench

cp target/aarch64-linux-android/release/li-bench "$OUT_DIR/"

LIBCXX=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so' | head -n1)
if [[ -z "$LIBCXX" ]]; then
  echo "libc++_shared.so not found in $ANDROID_NDK_HOME" >&2
  exit 1
fi
cp "$LIBCXX" "$OUT_DIR/"

# If the NDK linked OpenMP dynamically, ship its runtime too.
READELF=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-readelf -type f -o -name llvm-readelf -type l | head -n1)
if [[ -n "$READELF" ]] && "$READELF" -d "$OUT_DIR"/*.so 2>/dev/null | grep -q 'NEEDED.*libomp\.so'; then
  LIBOMP=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/aarch64/libomp.so' | head -n1)
  [[ -n "$LIBOMP" ]] || { echo "libomp.so is needed but was not found in the NDK" >&2; exit 1; }
  cp "$LIBOMP" "$OUT_DIR/"
fi

cat > "$OUT_DIR/run.sh" <<'EOF'
#!/system/bin/sh
# Usage (on the device): sh run.sh --model /data/local/tmp/li/model.gguf [li-bench options]
DIR=$(cd "$(dirname "$0")" && pwd)
export LD_LIBRARY_PATH="$DIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
exec "$DIR/li-bench" --lib-dir "$DIR" "$@"
EOF
chmod +x "$OUT_DIR/li-bench" "$OUT_DIR/run.sh"

for lib in libllama.so libggml.so libggml-base.so; do
  [[ -f "$OUT_DIR/$lib" ]] || { echo "missing $lib in $OUT_DIR" >&2; exit 1; }
done
if ! ls "$OUT_DIR"/libggml-cpu*.so >/dev/null 2>&1; then
  echo "no CPU backend variants (libggml-cpu*.so) in $OUT_DIR" >&2
  exit 1
fi

echo "==> Staged in $OUT_DIR:"
ls -lh "$OUT_DIR"

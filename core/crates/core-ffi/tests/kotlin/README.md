# Kotlin bridge test

Compiles the UniFFI Kotlin bindings of `local_interpreter_core` (built with `--features local-engine`)
on the JVM and runs a fluid session through them, with JNA loading the Linux library. It checks the
exact surface the Android app calls (`LocalEngine`, `FluidSessionHandle`, `FluidListener`).

```bash
cargo build -p core-ffi --features local-engine
cargo run -p core-ffi --features local-engine --bin uniffi-bindgen -- generate \
  --library target/debug/liblocal_interpreter_core.so --language kotlin --out-dir target/uniffi-kotlin
cd core/crates/core-ffi/tests/kotlin
UNIFFI_KOTLIN_DIR=$PWD/../../../../../target/uniffi-kotlin CORE_LIB_DIR=$PWD/../../../../../target/debug \
SHERPA_ONNX_LIB=... STREAMING_ASR_DIR=... LI_TINY_GGUF=... APP_ASSETS=$PWD/../../../../../android/app/src/main/assets \
  gradle test
```

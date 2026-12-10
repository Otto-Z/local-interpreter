# sherpa-onnx C API header

`sherpa-onnx/c-api/c-api.h` is the C API header of **sherpa-onnx v2.0.1**, the same release as the
prebuilt libraries in `../jniLibs` (their `SherpaOnnxGetVersionStr()` reports `2.0.1`).

- Source: https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.1/sherpa-onnx/c-api/c-api.h
- SHA-256: `5698f38ba09ad2bdf085c56a6cbbd7741acf15e25f4ce5c7097b9702cadf437f`
- License: Apache-2.0

The Rust bindings in `core/crates/core-asr/src/sys.rs` are generated from it by
`scripts/gen_sherpa_bindings.sh`. When the libraries are upgraded, replace this header with the one
from the same tag and regenerate; the struct layouts must match the libraries exactly.

The prebuilt `arm64-v8a` libraries in `../jniLibs` (and `android/app/src/main/jniLibs/arm64-v8a`)
are byte-identical to the ones in the official `sherpa-onnx-v2.0.1-android.tar.bz2` release
(checked 2026-12-09; archive SHA-256 `39003753ec293425ed56723ea9b972b98841a490af3311670c3060548d654330`).

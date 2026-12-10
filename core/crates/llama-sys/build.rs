//! Builds the vendored llama.cpp (`android/vendor/llama.cpp`, which carries the STQ1_0 kernel the
//! 1.25-bit Hy-MT2 model needs) with CMake and links it.
//!
//! * Android: shared libraries with `GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS`, exactly like the
//!   current `llama-jni` build, so the fastest CPU kernels (i8mm / dotprod / sve) are picked at
//!   runtime by `ggml_backend_load_all_from_path`. The `.so` files must ship next to the app's
//!   native libraries. Packaging scripts find them in this build script's `out_dir` (`lib/` and
//!   `bin/`), reported by `cargo build --message-format=json` even when the build is cached; see
//!   `scripts/build_li_bench_android.sh`.
//! * macOS / iOS: static libraries with Metal (shaders embedded) and Accelerate.
//! * Other hosts (Linux / Windows dev machines, CI tests): static CPU-only build. Set
//!   `LLAMA_SYS_NATIVE=0` to build without `-march=native`.
//!
//! `LLAMA_CPP_DIR` overrides the source directory.

use std::env;
use std::path::PathBuf;

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let llama_dir = env::var("LLAMA_CPP_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|_| manifest_dir.join("../../../android/vendor/llama.cpp"));
    let llama_dir = llama_dir.canonicalize().unwrap_or_else(|e| {
        panic!(
            "llama.cpp sources not found at {}: {e}",
            llama_dir.display()
        )
    });

    for var in [
        "LLAMA_CPP_DIR",
        "LLAMA_SYS_NATIVE",
        "LLAMA_SYS_SHARED",
        "ANDROID_NDK_HOME",
        "ANDROID_NDK_ROOT",
        "ANDROID_NDK",
        "ANDROID_PLATFORM",
    ] {
        println!("cargo:rerun-if-env-changed={var}");
    }
    println!("cargo:rerun-if-changed=build.rs");
    for sub in [
        "include",
        "src",
        "ggml/include",
        "ggml/src",
        "CMakeLists.txt",
        "ggml/CMakeLists.txt",
    ] {
        println!("cargo:rerun-if-changed={}", llama_dir.join(sub).display());
    }

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap();
    let pointer_width = env::var("CARGO_CFG_TARGET_POINTER_WIDTH").unwrap();
    assert_eq!(
        pointer_width, "64",
        "llama-sys bindings are generated for 64-bit targets only"
    );

    let android = target_os == "android";
    let apple = target_os == "macos" || target_os == "ios";
    let shared = android || env_flag("LLAMA_SYS_SHARED", false);

    let mut cfg = cmake::Config::new(&llama_dir);
    cfg.profile("Release")
        .define("LLAMA_BUILD_COMMON", "OFF")
        .define("LLAMA_BUILD_TESTS", "OFF")
        .define("LLAMA_BUILD_EXAMPLES", "OFF")
        .define("LLAMA_BUILD_TOOLS", "OFF")
        .define("LLAMA_BUILD_SERVER", "OFF")
        .define("LLAMA_BUILD_APP", "OFF")
        .define("LLAMA_BUILD_UI", "OFF")
        .define("LLAMA_BUILD_MTMD", "OFF")
        .define("LLAMA_CURL", "OFF")
        .define("LLAMA_OPENSSL", "OFF")
        .define("GGML_LLAMAFILE", "OFF")
        .define("BUILD_SHARED_LIBS", if shared { "ON" } else { "OFF" });

    if android {
        let ndk = android_ndk_dir();
        let abi = match target_arch.as_str() {
            "aarch64" => "arm64-v8a",
            "x86_64" => "x86_64",
            other => panic!("unsupported Android architecture: {other}"),
        };
        cfg.define(
            "CMAKE_TOOLCHAIN_FILE",
            ndk.join("build/cmake/android.toolchain.cmake"),
        )
        .define("ANDROID_ABI", abi)
        .define(
            "ANDROID_PLATFORM",
            env::var("ANDROID_PLATFORM").unwrap_or_else(|_| "android-29".into()),
        )
        .define("ANDROID_STL", "c++_shared")
        .define("GGML_NATIVE", "OFF")
        .define("GGML_BACKEND_DL", "ON")
        .define("GGML_CPU_ALL_VARIANTS", "ON")
        .define("GGML_OPENMP", "ON")
        // Android 15 devices may use 16 KB memory pages.
        .define("CMAKE_SHARED_LINKER_FLAGS", "-Wl,-z,max-page-size=16384")
        .define("CMAKE_MODULE_LINKER_FLAGS", "-Wl,-z,max-page-size=16384");
        if target_arch == "aarch64" {
            cfg.define("GGML_SYSTEM_ARCH", "ARM");
        }
    } else if apple {
        cfg.define("GGML_METAL", "ON")
            .define("GGML_METAL_EMBED_LIBRARY", "ON")
            .define("GGML_BLAS", "ON")
            .define("GGML_OPENMP", "OFF")
            .define("GGML_NATIVE", "OFF");
    } else {
        cfg.define("GGML_OPENMP", "OFF").define(
            "GGML_NATIVE",
            if env_flag("LLAMA_SYS_NATIVE", true) {
                "ON"
            } else {
                "OFF"
            },
        );
    }

    let dst = cfg.build();
    for sub in ["lib", "lib64", "bin"] {
        let dir = dst.join(sub);
        if dir.is_dir() {
            println!("cargo:rustc-link-search=native={}", dir.display());
        }
    }
    // Exposed to dependents as DEP_LLAMA_LIB_DIR.
    println!("cargo:lib_dir={}", dst.join("lib").display());

    if shared {
        for lib in ["llama", "ggml", "ggml-base"] {
            println!("cargo:rustc-link-lib=dylib={lib}");
        }
        return;
    }

    // Static: order matters for single-pass linkers (each library only needs the ones after it).
    let mut libs = vec!["llama", "ggml", "ggml-cpu"];
    if apple {
        libs.extend(["ggml-metal", "ggml-blas"]);
    }
    libs.push("ggml-base");
    for lib in libs {
        println!("cargo:rustc-link-lib=static={lib}");
    }
    if apple {
        for fw in ["Foundation", "Metal", "MetalKit", "Accelerate"] {
            println!("cargo:rustc-link-lib=framework={fw}");
        }
        println!("cargo:rustc-link-lib=dylib=c++");
    } else if target_os == "linux" {
        println!("cargo:rustc-link-lib=dylib=stdc++");
        println!("cargo:rustc-link-lib=dylib=m");
    }
}

fn env_flag(name: &str, default: bool) -> bool {
    match env::var(name) {
        Ok(v) => !matches!(v.trim(), "" | "0" | "false" | "off" | "OFF" | "no"),
        Err(_) => default,
    }
}

fn android_ndk_dir() -> PathBuf {
    for var in ["ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK"] {
        if let Ok(v) = env::var(var) {
            let p = PathBuf::from(v);
            if p.join("build/cmake/android.toolchain.cmake").is_file() {
                return p;
            }
        }
    }
    panic!("building llama-sys for Android needs ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) pointing at an NDK");
}

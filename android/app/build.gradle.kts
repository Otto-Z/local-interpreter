plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 仅调试包：-PrustCore=<scripts/build_li_bench_android.sh 的输出目录> 把 Rust 核心（liblocal_interpreter_core.so、
// 它的 UniFFI Kotlin 绑定和 JNA）编进调试包，流体模式可以用 adb --ez li_fluid_rust true 改走 Rust 核心（见 live/RustFluid.kt）。
// 不给就和以前一样。
val rustCoreDir: File? = project.findProperty("rustCore")?.toString()?.takeIf { it.isNotBlank() }?.let { file(it) }

android {
    namespace = "com.localinterpreter.tablet"
    compileSdk = 34
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.localinterpreter.tablet"
        minSdk = 29
        targetSdk = 34
        versionCode = 24
        versionName = "2.5.5"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                val enableVulkan = (project.findProperty("enableVulkan")?.toString()?.toBoolean() == true)
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DBUILD_SHARED_LIBS=ON",
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_BACKEND_DL=ON",
                    "-DGGML_CPU_ALL_VARIANTS=ON",
                    "-DGGML_LLAMAFILE=OFF",
                    "-DLLAMA_OPENSSL=OFF",
                )
                if (enableVulkan) {
                    arguments += "-DLOCAL_ENABLE_VULKAN=ON"
                }
                // 实验性 Adreno GPU 翻译（llama.cpp OpenCL 后端）。需要 Khronos OpenCL 头文件和一个用来链接的
                // libOpenCL.so（目录结构：include/CL/*.h、lib/libOpenCL.so），CI 里现场编译；运行时用设备自带的驱动。
                val enableOpenCL = (project.findProperty("enableOpenCL")?.toString()?.toBoolean() == true)
                if (enableOpenCL) {
                    val sdk = (project.findProperty("openclSdkDir")?.toString() ?: System.getenv("OPENCL_SDK_DIR"))
                        ?.takeIf { it.isNotBlank() }
                        ?: throw GradleException("enableOpenCL=true 需要 -PopenclSdkDir=<含 include/CL 与 lib/libOpenCL.so 的目录>")
                    arguments += listOf(
                        "-DLOCAL_ENABLE_OPENCL=ON",
                        "-DOpenCL_INCLUDE_DIR=$sdk/include",
                        "-DOpenCL_LIBRARY=$sdk/lib/libOpenCL.so",
                    )
                }
                cppFlags += "-O3"
            }
        }
    }

    buildFeatures {
        compose = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }

    packaging {
        jniLibs {
            // 必须解压 .so 到 nativeLibraryDir，供 llama.cpp 的 ggml_backend_load_all_from_path
            // 在运行期按当前设备 CPU 特性自动加载最快的 dotprod/fp16/i8mm/sve2 后端。
            useLegacyPackaging = true
            // GPU 模块编译时链接的是 Khronos ICD Loader，AGP 会把它当依赖一起打包。必须排除：
            // 包里一旦带了 libOpenCL.so，系统会优先加载它而不是平板自带的高通驱动，GPU 就永远不可用。
            excludes += "**/libOpenCL.so"
        }
    }

    if (rustCoreDir != null) {
        val so = File(rustCoreDir, "liblocal_interpreter_core.so")
        val bindings = File(rustCoreDir, "kotlin")
        if (!so.isFile || !bindings.isDirectory) {
            throw GradleException("-PrustCore=$rustCoreDir 里要有 liblocal_interpreter_core.so 和 kotlin/（build_li_bench_android.sh 的输出）")
        }
        // 只放 Rust 核心自己：libllama/libggml*/sherpa/libc++_shared/libomp App 已经带了（同一份源码编的），重复打包会冲突。
        val jniRoot = layout.buildDirectory.dir("rustCoreJni").get().asFile
        File(jniRoot, "arm64-v8a").mkdirs()
        so.copyTo(File(jniRoot, "arm64-v8a/${so.name}"), overwrite = true)
        sourceSets.getByName("debug") {
            java.srcDir(bindings)
            java.srcDir("src/rustcore/java")
            jniLibs.srcDir(jniRoot)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    signingConfigs {
        create("release") {
            // 默认使用公开社区构建密钥以保持开源版本覆盖升级一致；独立发版请通过环境变量注入私有 keystore。
            storeFile = file(System.getenv("ANDROID_KEYSTORE_PATH") ?: "localinterpreter.jks")
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "localinterpreter"
            keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "localinterpreter"
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "localinterpreter"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // UniFFI 的 Kotlin 绑定靠 JNA 调 Rust 核心（只在 -PrustCore 时需要）。
    if (rustCoreDir != null) debugImplementation("net.java.dev.jna:jna:5.14.0@aar")
    testImplementation("junit:junit:4.13.2")
}

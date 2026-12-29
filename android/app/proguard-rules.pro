# JNI entry points: class and method names are referenced from C++.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.localinterpreter.tablet.llm.LlamaNative { *; }
-keep class com.localinterpreter.tablet.llm.LlamaNative$** { *; }
-keepclassmembers interface com.localinterpreter.tablet.llm.LlamaNative$TokenCallback {
    void onToken(java.lang.String);
}
-keep class com.localinterpreter.tablet.llm.LlamaNative$TokenCallback { *; }

# PDFBox-Android uses reflection for fonts and filters.
-keep class com.tom_roush.** { *; }
-dontwarn com.tom_roush.**
-dontwarn org.bouncycastle.**
-dontwarn javax.**
-dontwarn java.awt.**

# Rust core: the UniFFI Kotlin bindings call liblocal_interpreter_core.so through JNA, which finds
# structures, their fields and callback methods by reflection.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.local_interpreter_core.** { *; }
-dontwarn com.sun.jna.**

# commons-compress（解压流式识别模型）：只用 bzip2 和 tar，其余格式依赖的可选库不在包里。
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.objectweb.asm.**
-dontwarn org.osgi.**

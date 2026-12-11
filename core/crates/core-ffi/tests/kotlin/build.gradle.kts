// Runs the generated Kotlin bindings (JNA) against the Linux build of local_interpreter_core with
// the `local-engine` feature, the same surface the Android app will call. See README.md.
plugins { kotlin("jvm") version "2.0.21" }
repositories {
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    mavenCentral()
}
dependencies {
    implementation("net.java.dev.jna:jna:5.14.0")
    testImplementation("junit:junit:4.13.2")
}
sourceSets { main { kotlin.srcDir(System.getenv("UNIFFI_KOTLIN_DIR") ?: "build/uniffi") } }
tasks.test {
    systemProperty("jna.library.path", System.getenv("CORE_LIB_DIR") ?: "")
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

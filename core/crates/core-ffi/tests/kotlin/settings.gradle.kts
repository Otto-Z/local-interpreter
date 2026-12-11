// Maven Central answers GitHub's shared runner IPs with 429 at times (seen 2026-12-11), so the
// Kotlin plugin and the test dependencies come from Google's mirror of Maven Central first.
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
    }
}
rootProject.name = "core-ffi-kotlin-test"

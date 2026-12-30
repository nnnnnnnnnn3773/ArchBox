// Top-level build file. Versions mirror the proven CronyX toolchain on this PC:
// Gradle 8.10.2, AGP 8.1.1, Kotlin 2.2.21 (see gradle/libs.versions.toml).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

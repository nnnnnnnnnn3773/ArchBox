// Pure-JVM verification module for ArchBox (no Android SDK needed).
//
// Integration: include from the root settings.gradle.kts as
//     include(":modules:tests")
// Repositories are inherited from the root dependencyResolutionManagement
// (FAIL_ON_PROJECT_REPOS) - do NOT add a repositories block here.
//
// Run from the repo root:  ./gradlew :modules:tests:test
// (On Windows: .\gradlew.bat :modules:tests:test)
//
// The tests are self-contained: GuestEnvTest and PathRewriteTest carry
// pure-Kotlin reference implementations in the test source set. The
// production native shim / GuestEnv builder must match their semantics.

plugins {
    kotlin("jvm") version "2.2.21"
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

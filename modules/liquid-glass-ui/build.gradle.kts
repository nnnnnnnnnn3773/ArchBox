// ArchBox liquid-glass-ui library module (template).
//
// Copy this module into the ArchBox build (`include(":liquid-glass-ui")` in
// settings.gradle.kts) or lift the dependency block into the app module.
// If your root build already declares plugin versions (version catalog /
// buildSrc), remove the versions below — they are pinned here only so this
// folder also builds standalone.
//
// Baseline this code is written against: Compose BOM 2024.10.01
// (ui 1.7.5, material3 1.3.0), Kotlin 2.0.20, AGP 8.5.0.
// Kotlin < 2.0: drop the compose plugin line and use
//   android { buildFeatures { compose = true }
//             composeOptions { kotlinCompilerExtensionVersion = "1.5.14" } }
// instead (see README-INTEGRATION.md).
plugins {
    id("com.android.library") version "8.5.0"
    id("org.jetbrains.kotlin.android") version "2.0.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20"
}

android {
    namespace = "com.archbox.ui.glass"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.animation:animation")

    // No activity-compose / icons / third-party glass library on purpose:
    // MainActivity wiring lives in the app module (README-INTEGRATION.md).

    debugImplementation("androidx.compose.ui:ui-tooling")
}

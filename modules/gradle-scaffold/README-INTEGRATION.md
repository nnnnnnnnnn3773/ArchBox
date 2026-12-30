# ArchBox — Gradle scaffold (integration guide)

New, separate Android app (`com.archbox.app`, Arch Linux native launcher) in
Kotlin DSL. This directory is the build scaffold every other module merges
into. It builds standalone: `:app:assembleDebug` succeeds with the stub
`MainActivity` and stub native library included here.

## Layout

```
settings.gradle.kts            plugin/dependency repos, rootProject.name = ArchBox
build.gradle.kts               root plugins (apply false)
gradle/libs.versions.toml      SINGLE SOURCE OF TRUTH for all versions
gradle.properties              AndroidX, JVM args, space-in-path workaround
gradle/wrapper/*, gradlew*     Gradle 8.10.2 wrapper (see "Wrapper" below)
app/build.gradle.kts           the app module (compileSdk/targetSdk 35, minSdk 26)
app/src/main/AndroidManifest.xml
app/src/main/java/com/archbox/app/MainActivity.kt   STUB — replace at merge
app/src/main/cpp/CMakeLists.txt + archbox_stub.cpp  STUB — replace at merge
local.properties.example       copy to local.properties, never commit the copy
```

## Version pins and why they differ from CronyX

Reference read (read-only) from
`D:\procect vscode\winlator-ref4ik--bionic-ref4ik`: Gradle wrapper properties,
root `build.gradle`, `settings.gradle`, `app/build.gradle`,
`gradle/libs.versions.toml`, `gradle.properties`.

| Component | CronyX (reference) | ArchBox scaffold | Reason |
|---|---|---|---|
| Gradle | 8.10.2 | **8.10.2 (copied verbatim)** | kept — satisfies AGP 8.7.3's Gradle 8.9+ floor |
| AGP | 8.1.1 | **8.7.3** | 8.1.1 cannot target compileSdk 35; 8.7.x is the first line officially supporting SDK 35 and requires Gradle 8.9+ / JDK 17 |
| Kotlin | 2.2.21 | **2.0.21** | 2.0.21 is the coherent pairing for AGP 8.7.x + Compose BOM 2024.10.01; it provides the `org.jetbrains.kotlin.plugin.compose` plugin. CronyX's Kotlin 2.2.21 belongs with a much newer AGP/Gradle pair and would not be consistent with AGP 8.1.1 or SDK 35 here |
| Compose BOM | 2025.02.00 | **2024.10.01** | as specified; pairs with Kotlin 2.0.21. Bump BOM, Kotlin and AGP together, never one alone |
| activity-compose | 1.9.2 | 1.9.3 | matches BOM 2024.10.01 era |
| core-ktx | 1.13.1 | 1.13.1 | unchanged |
| commons-compress | 1.20 (app) / 1.21 (catalog) | 1.27.1 | installer (tar rootfs) dependency; bumped to a current stable with the same `TarArchiveInputStream` API |
| NDK | 27.0.12077973 | **27.0.12077973** | pinned in `app/build.gradle.kts`; installed on this PC |
| CMake | (AGP default) | **3.22.1 explicit** | AGP 8.7.3's default, and the version installed in the SDK |
| compileSdk / targetSdk | 34 / 28 | **35 / 35** | as specified; no `suppressUnsupportedCompileSdk` needed with AGP 8.7.3 |
| JDK | 17 | 17 | Temurin 17.0.2 at `D:\procect vscode\sdkkkk\jdk-17.0.2` |

Everything version-like lives in `gradle/libs.versions.toml`; module build
files reference it via `libs.*`. Do not reintroduce CronyX's AGP 8.1.1 /
Kotlin 2.2.21 pins at merge time — that combination breaks compileSdk 35.

## App module contract (`app/build.gradle.kts`)

- `namespace` / `applicationId`: `com.archbox.app` (the manifest therefore has
  no `package=` attribute — AGP 8.x requires the namespace in Gradle).
- `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `versionCode 1`,
  `versionName "0.1.0"`, `buildToolsVersion = "35.0.0"` (installed here).
- `ndkVersion = "27.0.12077973"`, `abiFilters += "arm64-v8a"` only.
- Native build: `externalNativeBuild.cmake.path = src/main/cpp/CMakeLists.txt`,
  `version = "3.22.1"`, arguments `-DANDROID_PLATFORM=android-26` (same value
  AGP derives from minSdk 26, pinned explicitly) and `-DANDROID_STL=c++_shared`,
  `cppFlags += "-std=c++17"`.
- Java/Kotlin 17. Compose enabled (`buildFeatures.compose`, Kotlin compose
  compiler plugin). `packaging.jniLibs.useLegacyPackaging = true` mirrors
  CronyX so native binaries are extracted to a real filesystem path the
  launcher can exec/load — the native module should confirm this assumption.
- Dependencies: Compose BOM platform, `material3`, `ui`, `activity-compose`,
  `core-ktx`, `commons-compress` (installer). Add further deps through the
  version catalog, not literals in module files.

## Manifest contract

- Launcher `MainActivity` (`.MainActivity`, exported, MAIN/LAUNCHER).
- Permissions: `INTERNET` (rootfs download), `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` (Android 13+
  rendering of the FGS notification), legacy `READ/WRITE_EXTERNAL_STORAGE`
  capped (`maxSdkVersion` 32/29), and `MANAGE_EXTERNAL_STORAGE`.
- Storage guidance for the installer/backend modules: put the rootfs in
  app-specific storage (`getExternalFilesDir(...)` / internal files dir) —
  that needs **no** permission. `MANAGE_EXTERNAL_STORAGE` is a Settings-granted
  special access, only request it if the user must pick a shared-storage
  location themselves. Legacy READ/WRITE are no-ops on modern Android.
- **Integration point:** declare the real session service in the manifest when
  the backend module lands (a commented `specialUse` example is included).
  On targetSdk 35 the service *must* set `foregroundServiceType` and hold the
  matching `FOREGROUND_SERVICE_*` permission, plus the
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property for `specialUse`, or
  `startForegroundService()` throws at runtime on Android 14+.

## Wrapper

`gradle/wrapper/gradle-wrapper.properties` is copied verbatim from CronyX
(Gradle 8.10.2, `-all` distribution). `gradle-wrapper.jar`, `gradlew` and
`gradlew.bat` are copied as-is from the same project so the scaffold runs
immediately; the wrapper itself downloads
`gradle-8.10.2-all.zip` from services.gradle.org into
`GRADLE_USER_HOME/wrapper/dists` on first run (already cached on this PC from
CronyX builds). To regenerate instead of copying:
`gradle wrapper --gradle-version 8.10.2` with any Gradle 8.10.2 on PATH.
Note the project lives under a path with a space (`E:\linux arm`) and the SDK
path also contains one — `android.overridePathCheck=true` in
`gradle.properties` (as in CronyX) suppresses AGP's path check for this.

## Building on this PC

Toolchain (verified present): SDK
`D:\procect vscode\sdkkkk\android-sdk` (platforms 34/35/36, build-tools
35.0.0, NDK 27.0.12077973, CMake 3.22.1), JDK 17.0.2 Temurin at
`D:\procect vscode\sdkkkk\jdk-17.0.2`.

```powershell
Copy-Item local.properties.example local.properties   # from the project root
$env:JAVA_HOME = "D:\procect vscode\sdkkkk\jdk-17.0.2"
.\gradlew.bat :app:assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk
```

`local.properties` (machine-specific `sdk.dir`, escaped backslashes) must not
be committed along with the scaffold; `local.properties.example` is the
template. Do not set `ndk.dir` — the NDK comes from the `ndkVersion` pin.

## Merging the other modules

1. Copy this scaffold's root files to the real project root (or make this
   directory the project root) so `settings.gradle.kts`, the root
   `build.gradle.kts`, `gradle/libs.versions.toml`, `gradle.properties` and the
   wrapper sit at the top level, with `app/` below them.
2. Drop the real modules in; add every new dependency/plugin version to
   `gradle/libs.versions.toml` and reference it as `libs.*`. If a module needs
   its own `include(...)` in `settings.gradle.kts`, add it there (repositories
   are already managed centrally with `FAIL_ON_PROJECT_REPOS`).
3. Replace the two stubs: real `MainActivity` (same package/class name, or
   update the manifest entry) and real `src/main/cpp/CMakeLists.txt` (+ sources)
   for the native module. Keep the CMake 3.22.1 / `ANDROID_PLATFORM=android-26`
   / arm64-v8a contract, or change it in `app/build.gradle.kts` and here together.
4. Declare the foreground service in the manifest (see above) and request
   `POST_NOTIFICATIONS` at runtime before starting it.
5. Re-run `:app:assembleDebug` after the merge.

## Known follow-ups (not scaffold blockers)

- App icon/resources and theme: real modules should supply `res/`; the stub
  uses a platform theme and a literal label so the scaffold needs no `res/`.
- Release signing/minification: deliberately unset (debug signing only);
  add a release signing config when shipping.
- 16 KB page-size alignment of native binaries (targetSdk 35 devices):
  confirm the real native module's `.so`/executables are 16 KB-aligned.
- Lint is not run by `assembleDebug`; run `:app:lintDebug` after merging real
  modules (the manifest's `MANAGE_EXTERNAL_STORAGE` carries a ScopedStorage
  ignore for this reason).

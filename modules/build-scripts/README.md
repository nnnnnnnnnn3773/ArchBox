# Build scripts - `E:\linux arm\modules\build-scripts\`

Entrypoints for building the **new** app whose project root is
`E:\linux arm`. These scripts are self-contained and reuse the verified
local toolchain under `D:\procect vscode\sdkkkk`. They were written from
the pattern of the CronyX `assembleDebug.bat` (the logic is copied into
*these* scripts only - no CronyX file is ever modified).

| File | Purpose |
| --- | --- |
| `doctor.ps1` | Read-only toolchain check (run this first). |
| `assembleDebug.bat` | Debug build via `gradlew.bat :app:assembleDebug`. |
| `assembleRelease.bat` | Release build via `gradlew.bat :app:assembleRelease`. |
| `build.ps1` | PowerShell equivalent of both `.bat` files, plus optional device install. |
| `README.md` | This file. |

All scripts are safe to run repeatedly (idempotent): cache directories are
created only if missing, `local.properties` is rewritten identically,
nothing is installed globally, and no network is assumed beyond the Gradle
wrapper/dependency cache already in `GRADLE_USER_HOME` (a completely cold
cache would make *Gradle itself* fetch the wrapper/dependencies).

## Layout and project-root resolution

Expected app-project layout (scaffolded separately):

```
E:\linux arm\
  gradlew.bat
  app\            (module built by :app:assembleDebug / :app:assembleRelease)
  modules\build-scripts\   <- these scripts
    assembleDebug.bat
    assembleRelease.bat
    build.ps1
    doctor.ps1
    README.md
```

Every script resolves the project root as follows, so both layouts work:

1. If `gradlew.bat` is **next to the script** (`%~dp0` / `$PSScriptRoot`),
   that folder is the project root - this covers copying the scripts into
   the project root.
2. Otherwise the project root is **two levels up** from the script folder
   (`modules\build-scripts\` -> `E:\linux arm`).

If no `gradlew.bat` exists at the resolved root, the build scripts stop
immediately (before writing anything) with an error naming the expected
path. `doctor.ps1` reports the same situation as a `WARN`, not a failure.

## Pinned toolchain

| Component | Pinned location / value |
| --- | --- |
| JDK 17 (Temurin) | `D:\procect vscode\sdkkkk\jdk-17.0.2` (`JAVA_HOME`) |
| Android SDK | `D:\procect vscode\sdkkkk\android-sdk` (`ANDROID_SDK_ROOT` and `ANDROID_HOME`) |
| Android platform | `platforms\android-35` (`doctor.ps1` FAILs if missing; the build scripts warn and continue - Gradle then fails clearly if `compileSdk` needs it) |
| NDK | `27.0.12077973` at `<sdk>\ndk\27.0.12077973` (`ndk-build.cmd`, also exported as `ANDROID_NDK_HOME`) |
| CMake | `<sdk>\cmake\3.22.1\bin\cmake.exe` |
| adb (install only) | `<sdk>\platform-tools\adb.exe` |
| Gradle cache/state | `GRADLE_USER_HOME=D:\procect vscode\sdkkkk\.gradle-local` |
| Android user state | `ANDROID_USER_HOME=D:\procect vscode\sdkkkk\.android-home` |

If a pinned path is missing, `JAVA_HOME` / `ANDROID_SDK_ROOT` /
`ANDROID_HOME` already set in your environment are used as a fallback;
otherwise the scripts exit `1` with the exact missing path and the
SDK component to install.

## Usage

Run everything from `E:\linux arm` (any working directory also works -
paths are resolved from the script location, not the current directory).

### 1. Check the toolchain (read-only)

```powershell
powershell -ExecutionPolicy Bypass -File .\modules\build-scripts\doctor.ps1
```

Prints a `PASS` / `FAIL` / `WARN` table: JDK 17 `java.exe` + `java -version`
at `JAVA_HOME`, `platforms\android-35`, pinned NDK dir + `ndk-build.cmd`,
CMake 3.22.1, free space on `E:` (threshold 10 GB), plus `WARN`-only rows
for `adb` and `gradlew.bat`. Exit code: `0` = no `FAIL`, `1` = a core check
failed, `2` = doctor itself errored. It creates nothing and writes nothing.

### 2. Build Debug

```bat
modules\build-scripts\assembleDebug.bat
```

or the PowerShell equivalent:

```powershell
.\modules\build-scripts\build.ps1
.\modules\build-scripts\build.ps1 -Configuration Debug
```

On success it prints `BUILD OK` and the APK path:

```
E:\linux arm\app\build\outputs\apk\debug\app-debug.apk
```

### 3. Build Release

```bat
modules\build-scripts\assembleRelease.bat
```

or:

```powershell
.\modules\build-scripts\build.ps1 -Configuration Release
```

Expected APK: `app\build\outputs\apk\release\app-release.apk`
(or `app-release-unsigned.apk` until signing is wired - see below).

### 4. Build and install to a device/emulator (PowerShell only)

```powershell
.\modules\build-scripts\build.ps1 -Configuration Debug -InstallToDevice
# more than one device connected - pick one:
.\modules\build-scripts\build.ps1 -InstallToDevice -DeviceSerial emulator-5554
```

This runs `adb install -r <apk>` using
`<ANDROID_SDK_ROOT>\platform-tools\adb.exe` after a successful build.
Extra Gradle arguments can be appended with `-GradleArgs`, e.g.
`-GradleArgs '--stacktrace'`.

`build.ps1` parameters: `-Configuration Debug|Release` (default `Debug`),
`-InstallToDevice`, `-DeviceSerial <serial>`, `-GradleArgs <string[]>`.
Exit codes: `0` success; `1` preflight/install error or missing APK;
otherwise the `gradlew.bat`/`adb` exit code is propagated.

## Environment set by the build scripts (process-local only)

Set fresh in each script process (`.bat` via `setlocal`, `.ps1` via `$env:`):

| Variable | Value | Why |
| --- | --- | --- |
| `JAVA_HOME` | pinned JDK 17 (fallback: existing `JAVA_HOME`) | reproducible JDK |
| `ANDROID_SDK_ROOT`, `ANDROID_HOME` | pinned SDK (fallback: existing env vars) | reproducible SDK |
| `ANDROID_NDK_HOME` | `<sdk>\ndk\27.0.12077973` | pin the NDK, not "latest" |
| `GRADLE_USER_HOME` | `D:\procect vscode\sdkkkk\.gradle-local` | caches outside the project, reused across runs |
| `ANDROID_USER_HOME` | `D:\procect vscode\sdkkkk\.android-home` | Android user state outside the project |
| `GRADLE_OPTS` | `-Xmx4096m -Dfile.encoding=UTF-8 -Dkotlin.daemon.jvm.options=-Xmx2048m` | 4 GB Gradle + 2 GB Kotlin daemon; this machine has ~15 GB RAM, more risks OOM |
| `JAVA_TOOL_OPTIONS` | `-Dfile.encoding=UTF-8` | consistent encoding |
| `HOME`, `USERPROFILE` | `D:\procect vscode\sdkkkk` | some Android tooling resolves via the profile/`user.home`; the real profile is preserved first in `REAL_USERPROFILE`. Process-local only - nothing global is changed. |
| `PATH` | `<JAVA_HOME>\bin` prepended (ps1: only if absent) | `java` first |

Each build also (re)writes `<project>\local.properties` with a single line,
`sdk.dir=D:/procect vscode/sdkkkk/android-sdk` (forward slashes), and runs
Gradle with `--no-configuration-cache` to avoid stale configuration-cache
state. Do not hand-edit `local.properties` expecting it to stick; do not
commit it.

## Release signing - TODO

Signing is **not wired yet**: until `app\build.gradle.kts` reads the
variables below, `assembleRelease` produces an *unsigned* APK
(`app-release-unsigned.apk`) and the scripts print a warning.

Planned environment variables (set them in your shell/user environment -
never commit passwords, never hardcode them in build files):

| Variable | Meaning |
| --- | --- |
| `RELEASE_KEYSTORE_FILE` | path to the `.keystore`/`.jks` file |
| `RELEASE_KEYSTORE_PASSWORD` | keystore password |
| `RELEASE_KEY_ALIAS` | key alias |
| `RELEASE_KEY_PASSWORD` | key password |

PowerShell example (current session only):

```powershell
$env:RELEASE_KEYSTORE_FILE     = 'D:\path\to\release.keystore'
$env:RELEASE_KEYSTORE_PASSWORD = '...'
$env:RELEASE_KEY_ALIAS         = '...'
$env:RELEASE_KEY_PASSWORD      = '...'
.\modules\build-scripts\build.ps1 -Configuration Release
```

TODO in `app\build.gradle.kts`: add a `release` signing config that reads
exactly these names via `System.getenv(...)`, assigns it to
`buildTypes.release` only when `RELEASE_KEYSTORE_FILE` is non-blank
(otherwise leave the build unsigned), after which the output becomes
`app-release.apk`.

## Troubleshooting

- **`gradlew.bat not found`** - the app project is not scaffolded at the
  resolved root yet, or the scripts were moved. Scaffold the project at
  `E:\linux arm` (or copy the scripts next to its `gradlew.bat`) and retry.
- **`doctor.ps1` `FAIL` row** - the detail column names the exact missing
  file; install that SDK component (`platforms;android-35`,
  `ndk;27.0.12077973`, `cmake;3.22.1`, `platform-tools`) via SDK Manager,
  or free disk space on `E:` (10 GB threshold).
- **`BUILD FAILED with exit code N`** - Gradle (or `adb install`) failed;
  `N` is propagated unchanged. Re-run `doctor.ps1`, then the build; add
  `-GradleArgs '--stacktrace'` (PowerShell) for a full trace.
- **Multiple devices for `-InstallToDevice`** - pass `-DeviceSerial`.
- **First build is slow / downloads** - expected only if the Gradle
  wrapper/dependency cache in `.gradle-local` is cold; later runs reuse it.
- **Out of memory** - do not raise the pinned `-Xmx` values on this
  ~15 GB machine; close other heavy processes instead.

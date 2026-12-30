@echo off
setlocal EnableExtensions EnableDelayedExpansion

rem =====================================================================
rem assembleRelease.bat - Release build for the NEW app in E:\linux arm.
rem This script lives in modules\build-scripts\ and reuses the pinned
rem local toolchain under D:\procect vscode\sdkkkk (pattern copied from
rem the CronyX assembleDebug.bat; CronyX files are never modified).
rem
rem Usage:  modules\build-scripts\assembleRelease.bat
rem         (copying this file to the project root also works)
rem Output: <project>\app\build\outputs\apk\release\app-release.apk
rem         (or app-release-unsigned.apk while signing is not wired - see TODO below)
rem Exit:   0 = success, otherwise the Gradle/preflight exit code.
rem =====================================================================

rem --- Resolve project root --------------------------------------------
rem Preferred: %~dp0 is the project root and gradlew.bat is beside us.
rem Actual layout: this script is in modules\build-scripts\, so the
rem project root is two levels up. Both layouts are detected.
set "SCRIPT_DIR=%~dp0"
if "%SCRIPT_DIR:~-1%"=="\" set "SCRIPT_DIR=%SCRIPT_DIR:~0,-1%"
set "PROJECT_DIR=%SCRIPT_DIR%"
if not exist "%SCRIPT_DIR%\gradlew.bat" (
  rem Script lives in modules\build-scripts\: project root is two levels up.
  rem pushd resolves the two-levels-up path without a FOR loop.
  pushd "%SCRIPT_DIR%\..\.." >nul 2>&1
  set "PROJECT_DIR=!CD!"
  popd >nul 2>&1
)

if not exist "%PROJECT_DIR%\gradlew.bat" (
  echo ERROR: gradlew.bat not found: "%PROJECT_DIR%\gradlew.bat"
  echo Expected the Android app project at the project root, two levels above this scripts folder.
  echo Scaffold the app there first, or copy these scripts into the project root next to gradlew.bat.
  exit /b 1
)

rem --- Pinned local toolchain ------------------------------------------
set "PINNED_JAVA_HOME=D:\procect vscode\sdkkkk\jdk-17.0.2"
set "PINNED_ANDROID_SDK_ROOT=D:\procect vscode\sdkkkk\android-sdk"
set "PINNED_NDK_VERSION=27.0.12077973"

if exist "%PINNED_JAVA_HOME%\bin\java.exe" (
  set "JAVA_HOME=%PINNED_JAVA_HOME%"
) else if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
  rem keep existing JAVA_HOME
) else (
  echo ERROR: JDK 17 not found at pinned JAVA_HOME: %PINNED_JAVA_HOME%
  echo Install Temurin JDK 17 there, or set JAVA_HOME to an existing JDK 17 installation.
  exit /b 1
)

if exist "%PINNED_ANDROID_SDK_ROOT%\platforms" (
  set "ANDROID_SDK_ROOT=%PINNED_ANDROID_SDK_ROOT%"
) else if defined ANDROID_SDK_ROOT if exist "%ANDROID_SDK_ROOT%\platforms" (
  rem keep existing ANDROID_SDK_ROOT
) else if defined ANDROID_HOME if exist "%ANDROID_HOME%\platforms" (
  set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
) else (
  echo ERROR: Android SDK not found at pinned ANDROID_SDK_ROOT: %PINNED_ANDROID_SDK_ROOT%
  echo Install the Android SDK there, or set ANDROID_SDK_ROOT/ANDROID_HOME to an existing SDK.
  exit /b 1
)
set "ANDROID_HOME=%ANDROID_SDK_ROOT%"

if not exist "%JAVA_HOME%\bin\java.exe" (
  echo ERROR: JAVA_HOME has no bin\java.exe: %JAVA_HOME%
  exit /b 1
)

if not exist "%ANDROID_SDK_ROOT%\platforms\android-35" (
  echo WARNING: Android platform android-35 not found under: %ANDROID_SDK_ROOT%\platforms
  echo doctor.ps1 reports this as FAIL. Continuing anyway - Gradle will fail clearly if compileSdk requires android-35.
  echo Install component "platforms;android-35" via SDK Manager into: %ANDROID_SDK_ROOT%
)

rem Pinned NDK: 27.0.12077973 under <sdk>\ndk\27.0.12077973
set "NDK_DIR=%ANDROID_SDK_ROOT%\ndk\%PINNED_NDK_VERSION%"
if not exist "%NDK_DIR%\ndk-build.cmd" (
  echo ERROR: Pinned NDK %PINNED_NDK_VERSION% not found at: %NDK_DIR%\ndk-build.cmd
  echo Install NDK %PINNED_NDK_VERSION% via SDK Manager, i.e. component "ndk;%PINNED_NDK_VERSION%".
  exit /b 1
)
set "ANDROID_NDK_HOME=%NDK_DIR%"

if not exist "%ANDROID_SDK_ROOT%\cmake\3.22.1\bin\cmake.exe" (
  echo ERROR: CMake 3.22.1 not found at: %ANDROID_SDK_ROOT%\cmake\3.22.1\bin\cmake.exe
  echo Install component "cmake;3.22.1" into the Android SDK.
  exit /b 1
)

rem --- Gradle/JVM sizing for a ~15 GB RAM machine -----------------------
rem 4 GB Gradle daemon + 2 GB Kotlin daemon; more risks OOM on this box.
set "GRADLE_OPTS=-Xmx4096m -Dfile.encoding=UTF-8 -Dkotlin.daemon.jvm.options=-Xmx2048m"
set "JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8"
set "PATH=%JAVA_HOME%\bin;%PATH%"

rem --- Caches/state outside the project --------------------------------
rem Idempotent: created only if missing, reused on every re-run.
set "GRADLE_USER_HOME=D:\procect vscode\sdkkkk\.gradle-local"
set "ANDROID_USER_HOME=D:\procect vscode\sdkkkk\.android-home"
if not exist "%GRADLE_USER_HOME%" mkdir "%GRADLE_USER_HOME%" >nul 2>&1
if not exist "%ANDROID_USER_HOME%" mkdir "%ANDROID_USER_HOME%" >nul 2>&1
if not exist "%GRADLE_USER_HOME%" (
  echo ERROR: cannot create GRADLE_USER_HOME: %GRADLE_USER_HOME%
  exit /b 1
)
if not exist "%ANDROID_USER_HOME%" (
  echo ERROR: cannot create ANDROID_USER_HOME: %ANDROID_USER_HOME%
  exit /b 1
)

rem --- HOME/USERPROFILE redirect ----------------------------------------
rem Some Android tooling resolves through HOME/USERPROFILE or user.home.
rem Preserve the real profile first, then redirect for this process only
rem (setlocal scopes it; no global/system setting is changed).
set "REAL_USERPROFILE=%USERPROFILE%"
set "HOME=D:\procect vscode\sdkkkk"
set "USERPROFILE=D:\procect vscode\sdkkkk"

rem --- Release signing TODO ---------------------------------------------
rem NOT wired yet: app\build.gradle.kts has no release signingConfig that
rem reads these variables, so assembleRelease currently produces an
rem UNSIGNED apk. Before distributing a release build:
rem   1. Set RELEASE_KEYSTORE_FILE / RELEASE_KEYSTORE_PASSWORD /
rem      RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD in your shell env
rem      (never commit passwords; see README.md in this folder).
rem   2. Wire them into signingConfigs.release in app\build.gradle.kts.
if not defined RELEASE_KEYSTORE_FILE (
  echo NOTE: RELEASE_KEYSTORE_FILE is not set - this release build will be UNSIGNED.
  echo       Wire the RELEASE_KEYSTORE_* signing TODO - see modules\build-scripts\README.md.
)

rem --- local.properties: sdk.dir with forward slashes -------------------
(
  echo sdk.dir=%ANDROID_SDK_ROOT:\=/%
) > "%PROJECT_DIR%\local.properties"

echo ========================================
echo PROJECT_DIR=%PROJECT_DIR%
echo JAVA_HOME=%JAVA_HOME%
echo ANDROID_SDK_ROOT=%ANDROID_SDK_ROOT%
echo NDK_DIR=%NDK_DIR%
echo GRADLE_USER_HOME=%GRADLE_USER_HOME%
echo ANDROID_USER_HOME=%ANDROID_USER_HOME%
echo GRADLE_OPTS=%GRADLE_OPTS%
echo ========================================

call "%PROJECT_DIR%\gradlew.bat" :app:assembleRelease --no-configuration-cache
set "ERR=%ERRORLEVEL%"

if not "%ERR%"=="0" (
  echo.
  echo BUILD FAILED with exit code %ERR%
  exit /b %ERR%
)

set "SIGNED_APK=%PROJECT_DIR%\app\build\outputs\apk\release\app-release.apk"
set "UNSIGNED_APK=%PROJECT_DIR%\app\build\outputs\apk\release\app-release-unsigned.apk"
set "BUILT_APK="
if exist "%SIGNED_APK%" set "BUILT_APK=%SIGNED_APK%"
if not defined BUILT_APK if exist "%UNSIGNED_APK%" set "BUILT_APK=%UNSIGNED_APK%"

if not defined BUILT_APK (
  echo ERROR: Gradle exited 0 but no release APK was found under: "%PROJECT_DIR%\app\build\outputs\apk\release"
  echo Looked for app-release.apk and app-release-unsigned.apk.
  exit /b 1
)

echo.
echo BUILD OK
if "%BUILT_APK%"=="%UNSIGNED_APK%" echo WARNING: unsigned APK - wire the RELEASE_KEYSTORE_* signing TODO before distributing.
echo APK:
echo %BUILT_APK%
exit /b 0

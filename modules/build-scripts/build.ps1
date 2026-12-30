<#
.SYNOPSIS
    Debug/Release build for the NEW app in E:\linux arm, using the pinned
    local toolchain under D:\procect vscode\sdkkkk.
.DESCRIPTION
    PowerShell equivalent of assembleDebug.bat / assembleRelease.bat.
    Sets JAVA_HOME, ANDROID_SDK_ROOT/ANDROID_HOME, the pinned NDK
    (27.0.12077973), GRADLE_USER_HOME, ANDROID_USER_HOME, GRADLE_OPTS and
    JAVA_TOOL_OPTIONS for this process only, redirects HOME/USERPROFILE
    (real profile preserved in REAL_USERPROFILE), writes local.properties
    (sdk.dir with forward slashes) at the project root, and runs
    gradlew.bat :app:assemble<Configuration> --no-configuration-cache.

    Project-root resolution: if gradlew.bat sits next to this script, this
    script's folder is the project root; otherwise the project root is two
    levels up (modules\build-scripts\ -> E:\linux arm). Copying the scripts
    to the project root therefore also works.

    Safe to re-run: cache dirs are created only if missing, local.properties
    is rewritten identically, and no network is assumed beyond the Gradle
    wrapper/dependency cache already in GRADLE_USER_HOME.
.PARAMETER Configuration
    Debug (default) or Release.
.PARAMETER InstallToDevice
    After a successful build, install the APK with adb from
    <ANDROID_SDK_ROOT>\platform-tools\adb.exe (adb install -r).
.PARAMETER DeviceSerial
    Optional adb -s <serial>, for machines with more than one device/emulator.
.PARAMETER GradleArgs
    Extra arguments appended to the gradlew.bat invocation.
.EXAMPLE
    .\modules\build-scripts\build.ps1
.EXAMPLE
    .\modules\build-scripts\build.ps1 -Configuration Release
.EXAMPLE
    .\modules\build-scripts\build.ps1 -Configuration Debug -InstallToDevice
.EXAMPLE
    .\modules\build-scripts\build.ps1 -InstallToDevice -DeviceSerial emulator-5554
.NOTES
    Exit codes: 0 = success; 1 = preflight/install error or missing APK;
    otherwise the gradlew.bat/adb exit code is propagated.
    Release signing is a TODO: set RELEASE_KEYSTORE_FILE,
    RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD
    and wire them into signingConfigs.release in app\build.gradle.kts
    (see README.md next to this script). Until then Release is unsigned.
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('Debug', 'Release')]
    [string]$Configuration = 'Debug',

    [switch]$InstallToDevice,

    [string]$DeviceSerial,

    [string[]]$GradleArgs = @()
)

$ErrorActionPreference = 'Stop'

# --- Pinned local toolchain ----------------------------------------------
$PinnedJavaHome        = 'D:\procect vscode\sdkkkk\jdk-17.0.2'
$PinnedAndroidSdkRoot  = 'D:\procect vscode\sdkkkk\android-sdk'
$PinnedNdkVersion      = '27.0.12077973'
$PinnedGradleUserHome   = 'D:\procect vscode\sdkkkk\.gradle-local'
$PinnedAndroidUserHome  = 'D:\procect vscode\sdkkkk\.android-home'
$PinnedProfileRoot      = 'D:\procect vscode\sdkkkk'

function Stop-Build {
    param([string]$Message, [int]$Code = 1)
    Write-Host "ERROR: $Message" -ForegroundColor Red
    exit $Code
}

function Resolve-ProjectRoot {
    if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'gradlew.bat')) {
        return $PSScriptRoot
    }
    return (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
}

# --- Resolve project root / gradlew.bat (fail before writing anything) ---
$ProjectRoot = Resolve-ProjectRoot
$GradleBat   = Join-Path $ProjectRoot 'gradlew.bat'
if (-not (Test-Path -LiteralPath $GradleBat)) {
    Stop-Build ("gradlew.bat not found: $GradleBat`n" +
        "Expected the Android app project at the project root (two levels above modules\build-scripts).`n" +
        "Scaffold the app there first, or copy these scripts into the project root next to gradlew.bat.")
}

# --- JAVA_HOME: pinned first, existing JAVA_HOME as fallback -------------
if (Test-Path -LiteralPath (Join-Path $PinnedJavaHome 'bin\java.exe')) {
    $env:JAVA_HOME = $PinnedJavaHome
} elseif ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    # keep existing JAVA_HOME
} else {
    Stop-Build ("JDK 17 not found at pinned JAVA_HOME: $PinnedJavaHome`n" +
        "Install Temurin JDK 17 there, or set JAVA_HOME to an existing JDK 17 installation.")
}

# --- ANDROID_SDK_ROOT/ANDROID_HOME: pinned first, fallback to env --------
if (Test-Path -LiteralPath (Join-Path $PinnedAndroidSdkRoot 'platforms')) {
    $env:ANDROID_SDK_ROOT = $PinnedAndroidSdkRoot
} elseif ($env:ANDROID_SDK_ROOT -and (Test-Path -LiteralPath (Join-Path $env:ANDROID_SDK_ROOT 'platforms'))) {
    # keep existing ANDROID_SDK_ROOT
} elseif ($env:ANDROID_HOME -and (Test-Path -LiteralPath (Join-Path $env:ANDROID_HOME 'platforms'))) {
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
} else {
    Stop-Build ("Android SDK not found at pinned ANDROID_SDK_ROOT: $PinnedAndroidSdkRoot`n" +
        "Install the Android SDK there, or set ANDROID_SDK_ROOT/ANDROID_HOME to an existing SDK.")
}
$env:ANDROID_HOME = $env:ANDROID_SDK_ROOT

# --- Pinned component checks ---------------------------------------------
if (-not (Test-Path -LiteralPath (Join-Path $env:ANDROID_SDK_ROOT 'platforms\android-35'))) {
    Write-Host "WARNING: Android platform android-35 not found under: $($env:ANDROID_SDK_ROOT)\platforms" -ForegroundColor Yellow
    Write-Host '         doctor.ps1 reports this as FAIL. Continuing anyway - Gradle will fail clearly if compileSdk requires android-35.'
    Write-Host "         Install component `"platforms;android-35`" via SDK Manager into: $($env:ANDROID_SDK_ROOT)"
}

$NdkDir = Join-Path $env:ANDROID_SDK_ROOT "ndk\$PinnedNdkVersion"
if (-not (Test-Path -LiteralPath (Join-Path $NdkDir 'ndk-build.cmd'))) {
    Stop-Build ("Pinned NDK $PinnedNdkVersion not found at: $(Join-Path $NdkDir 'ndk-build.cmd')`n" +
        "Install NDK $PinnedNdkVersion via SDK Manager, i.e. component `"ndk;$PinnedNdkVersion`".")
}
$env:ANDROID_NDK_HOME = $NdkDir

$CmakeExe = Join-Path $env:ANDROID_SDK_ROOT 'cmake\3.22.1\bin\cmake.exe'
if (-not (Test-Path -LiteralPath $CmakeExe)) {
    Stop-Build ("CMake 3.22.1 not found at: $CmakeExe`n" +
        "Install component `"cmake;3.22.1`" into the Android SDK.")
}

# --- Gradle/JVM sizing for a ~15 GB RAM machine --------------------------
# 4 GB Gradle daemon + 2 GB Kotlin daemon; more risks OOM on this box.
$env:GRADLE_OPTS       = '-Xmx4096m -Dfile.encoding=UTF-8 -Dkotlin.daemon.jvm.options=-Xmx2048m'
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'

$javaBin = Join-Path $env:JAVA_HOME 'bin'
if (($env:PATH -split ';') -notcontains $javaBin) {
    $env:PATH = "$javaBin;$env:PATH"
}

# --- Caches/state outside the project (created only if missing) ----------
$env:GRADLE_USER_HOME  = $PinnedGradleUserHome
$env:ANDROID_USER_HOME = $PinnedAndroidUserHome
New-Item -ItemType Directory -Force -Path $env:GRADLE_USER_HOME, $env:ANDROID_USER_HOME | Out-Null

# --- HOME/USERPROFILE redirect (this process only) -----------------------
# Some Android tooling resolves through HOME/USERPROFILE or user.home.
# Preserve the real profile first; nothing global/system is changed.
$env:REAL_USERPROFILE = $env:USERPROFILE
$env:HOME             = $PinnedProfileRoot
$env:USERPROFILE      = $PinnedProfileRoot

# --- Release signing TODO -------------------------------------------------
if ($Configuration -eq 'Release' -and -not $env:RELEASE_KEYSTORE_FILE) {
    Write-Host 'NOTE: RELEASE_KEYSTORE_FILE is not set - this release build will be UNSIGNED.' -ForegroundColor Yellow
    Write-Host '      Wire the RELEASE_KEYSTORE_* signing TODO - see modules\build-scripts\README.md.'
}

# --- local.properties: sdk.dir with forward slashes -----------------------
$sdkForward = $env:ANDROID_SDK_ROOT -replace '\\', '/'
Set-Content -LiteralPath (Join-Path $ProjectRoot 'local.properties') `
    -Value "sdk.dir=$sdkForward" -Encoding Ascii

Write-Host '========================================'
Write-Host "PROJECT_DIR=$ProjectRoot"
Write-Host "JAVA_HOME=$($env:JAVA_HOME)"
Write-Host "ANDROID_SDK_ROOT=$($env:ANDROID_SDK_ROOT)"
Write-Host "NDK_DIR=$NdkDir"
Write-Host "GRADLE_USER_HOME=$($env:GRADLE_USER_HOME)"
Write-Host "ANDROID_USER_HOME=$($env:ANDROID_USER_HOME)"
Write-Host "GRADLE_OPTS=$($env:GRADLE_OPTS)"
Write-Host "Configuration=$Configuration"
Write-Host '========================================'

# --- Build ----------------------------------------------------------------
$taskName = switch ($Configuration) {
    'Debug'   { 'assembleDebug' }
    'Release' { 'assembleRelease' }
}
$gradleAllArgs = @(":app:$taskName", '--no-configuration-cache') + $GradleArgs

& $GradleBat @gradleAllArgs
$gradleExit = $LASTEXITCODE
if ($null -eq $gradleExit) { $gradleExit = 1 }
if ($gradleExit -ne 0) {
    Write-Host ''
    Write-Host "BUILD FAILED with exit code $gradleExit" -ForegroundColor Red
    exit $gradleExit
}

# --- Locate the APK --------------------------------------------------------
if ($Configuration -eq 'Debug') {
    $apkCandidates = @((Join-Path $ProjectRoot 'app\build\outputs\apk\debug\app-debug.apk'))
} else {
    $apkCandidates = @(
        (Join-Path $ProjectRoot 'app\build\outputs\apk\release\app-release.apk'),
        (Join-Path $ProjectRoot 'app\build\outputs\apk\release\app-release-unsigned.apk')
    )
}
$ApkPath = $apkCandidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $ApkPath) {
    Stop-Build "Gradle exited 0 but no APK was found. Looked for:`n$($apkCandidates -join "`n")"
}

Write-Host ''
Write-Host 'BUILD OK'
Write-Host 'APK:'
Write-Host $ApkPath
if ($Configuration -eq 'Release' -and $ApkPath -like '*app-release-unsigned.apk') {
    Write-Host 'WARNING: unsigned APK - wire the RELEASE_KEYSTORE_* signing TODO before distributing.' -ForegroundColor Yellow
}

# --- Optional: install to device/emulator ---------------------------------
if ($InstallToDevice) {
    $adb = Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe'
    if (-not (Test-Path -LiteralPath $adb)) {
        Stop-Build "adb not found at: $adb`nInstall component `"platform-tools`" into the Android SDK."
    }
    $adbPrefix = @()
    if ($DeviceSerial) { $adbPrefix = @('-s', $DeviceSerial) }

    Write-Host ''
    Write-Host "Installing $ApkPath via $adb ..."
    & $adb @adbPrefix devices
    & $adb @adbPrefix install -r $ApkPath
    $adbExit = $LASTEXITCODE
    if ($null -eq $adbExit) { $adbExit = 1 }
    if ($adbExit -ne 0) {
        Stop-Build "adb install failed with exit code $adbExit (check that exactly one device/emulator is connected, or pass -DeviceSerial)." $adbExit
    }
    Write-Host 'INSTALL OK'
}

exit 0

<#
.SYNOPSIS
    Read-only toolchain checks for the NEW app in E:\linux arm.
.DESCRIPTION
    Verifies the pinned local toolchain under D:\procect vscode\sdkkkk that
    assembleDebug.bat / assembleRelease.bat / build.ps1 rely on:
      * java.exe exists at JAVA_HOME and reports version 17
      * Android SDK platforms\android-35 is present
      * pinned NDK 27.0.12077973 directory and ndk-build.cmd
      * CMake 3.22.1 bin\cmake.exe
      * free disk space on E: (threshold: 10 GB)
    Plus WARN-only extras (adb, gradlew.bat at the project root); WARNs do
    not change the exit code. Prints a PASS/FAIL/WARN table.

    This script is READ-ONLY: it creates no directories, writes no
    local.properties, changes no persistent environment, and its only
    execution is `java -version` (plus read-only filesystem/drive queries).
.PARAMETER None
    No parameters.
.EXAMPLE
    .\modules\build-scripts\doctor.ps1
.NOTES
    Exit code: 0 if no FAIL rows, 1 if any core check FAILs, 2 if the
    script itself cannot run (e.g. unexpected error).
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Continue'

$PinnedJavaHome       = 'D:\procect vscode\sdkkkk\jdk-17.0.2'
$PinnedAndroidSdkRoot = 'D:\procect vscode\sdkkkk\android-sdk'
$PinnedNdkVersion     = '27.0.12077973'
$MinFreeGbOnE         = 10

$results = New-Object System.Collections.Generic.List[object]

function Add-Result {
    param([string]$Check, [string]$Detail, [string]$Status)
    $results.Add([PSCustomObject]@{ Check = $Check; Detail = $Detail; Status = $Status })
}

function Resolve-ProjectRoot {
    if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'gradlew.bat')) {
        return $PSScriptRoot
    }
    $up = Join-Path $PSScriptRoot '..\..'
    if (Test-Path -LiteralPath $up) {
        return (Resolve-Path -LiteralPath $up).Path
    }
    return $PSScriptRoot
}

try {
    # --- Resolve JAVA_HOME / ANDROID_SDK_ROOT (pinned first, env fallback) -
    $resolvedJavaHome = $null
    $pinnedJavaOk = $false
    if (Test-Path -LiteralPath (Join-Path $PinnedJavaHome 'bin\java.exe')) {
        $resolvedJavaHome = $PinnedJavaHome; $pinnedJavaOk = $true
    } elseif ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        $resolvedJavaHome = $env:JAVA_HOME
    }

    $resolvedSdkRoot = $null
    if (Test-Path -LiteralPath (Join-Path $PinnedAndroidSdkRoot 'platforms')) {
        $resolvedSdkRoot = $PinnedAndroidSdkRoot
    } elseif ($env:ANDROID_SDK_ROOT -and (Test-Path -LiteralPath (Join-Path $env:ANDROID_SDK_ROOT 'platforms'))) {
        $resolvedSdkRoot = $env:ANDROID_SDK_ROOT
    } elseif ($env:ANDROID_HOME -and (Test-Path -LiteralPath (Join-Path $env:ANDROID_HOME 'platforms'))) {
        $resolvedSdkRoot = $env:ANDROID_HOME
    }

    $ProjectRoot = Resolve-ProjectRoot

    Write-Host 'doctor.ps1 - read-only pinned-toolchain checks'
    Write-Host "Pinned JAVA_HOME        : $PinnedJavaHome"
    Write-Host "JAVA_HOME (inherited)   : $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { '(not set)' })"
    Write-Host "Pinned ANDROID_SDK_ROOT : $PinnedAndroidSdkRoot"
    Write-Host "ANDROID_SDK_ROOT (env)  : $(if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { '(not set)' })"
    Write-Host "Project root            : $ProjectRoot"
    Write-Host ''

    # --- Java: java.exe at JAVA_HOME ---------------------------------------
    $javaExe = if ($resolvedJavaHome) { Join-Path $resolvedJavaHome 'bin\java.exe' } else { $null }
    if ($javaExe -and (Test-Path -LiteralPath $javaExe)) {
        $origin = if ($pinnedJavaOk) { 'pinned JAVA_HOME' } else { 'inherited JAVA_HOME (pinned missing)' }
        Add-Result 'JDK 17 java.exe at JAVA_HOME' "$javaExe ($origin)" 'PASS'
    } else {
        Add-Result 'JDK 17 java.exe at JAVA_HOME' "not found - pinned: $PinnedJavaHome\bin\java.exe; inherited JAVA_HOME: $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { '(not set)' })" 'FAIL'
    }

    # --- Java: version is 17 ------------------------------------------------
    if ($javaExe -and (Test-Path -LiteralPath $javaExe)) {
        $captured   = @(& $javaExe -version 2>&1 | ForEach-Object { "$_" })
        $firstLine  = if ($captured.Count -gt 0) { $captured[0].Trim() } else { '' }
        $major      = $null
        if ($firstLine -match '"(\d+)') { $major = [int]$Matches[1] }
        if ($major -eq 17) {
            Add-Result 'java -version reports 17' $firstLine 'PASS'
        } else {
            Add-Result 'java -version reports 17' "$firstLine (expected major version 17)" 'FAIL'
        }
    } else {
        Add-Result 'java -version reports 17' 'not run: java.exe missing (see row above)' 'FAIL'
    }

    # --- Android SDK platforms ----------------------------------------------
    if ($resolvedSdkRoot -and (Test-Path -LiteralPath (Join-Path $resolvedSdkRoot 'platforms'))) {
        Add-Result 'Android SDK platforms dir' (Join-Path $resolvedSdkRoot 'platforms') 'PASS'
    } else {
        Add-Result 'Android SDK platforms dir' "not found - pinned: $PinnedAndroidSdkRoot\platforms" 'FAIL'
    }

    # --- android-35 ----------------------------------------------------------
    $android35 = if ($resolvedSdkRoot) { Join-Path $resolvedSdkRoot 'platforms\android-35' } else { $null }
    if ($android35 -and (Test-Path -LiteralPath $android35)) {
        Add-Result 'platforms\android-35 present' $android35 'PASS'
    } else {
        Add-Result 'platforms\android-35 present' "missing: $(if ($android35) { $android35 } else { "$PinnedAndroidSdkRoot\platforms\android-35" }) - install `"platforms;android-35`"" 'FAIL'
    }

    # --- Pinned NDK dir + ndk-build.cmd --------------------------------------
    $ndkDir = if ($resolvedSdkRoot) { Join-Path $resolvedSdkRoot "ndk\$PinnedNdkVersion" } else { Join-Path $PinnedAndroidSdkRoot "ndk\$PinnedNdkVersion" }
    if (Test-Path -LiteralPath $ndkDir) {
        Add-Result "NDK $PinnedNdkVersion dir" $ndkDir 'PASS'
    } else {
        Add-Result "NDK $PinnedNdkVersion dir" "missing: $ndkDir - install `"ndk;$PinnedNdkVersion`"" 'FAIL'
    }
    $ndkBuild = Join-Path $ndkDir 'ndk-build.cmd'
    if (Test-Path -LiteralPath $ndkBuild) {
        Add-Result 'ndk-build.cmd in pinned NDK' $ndkBuild 'PASS'
    } else {
        Add-Result 'ndk-build.cmd in pinned NDK' "missing: $ndkBuild" 'FAIL'
    }

    # --- CMake 3.22.1 ---------------------------------------------------------
    $cmakeExe = if ($resolvedSdkRoot) { Join-Path $resolvedSdkRoot 'cmake\3.22.1\bin\cmake.exe' } else { Join-Path $PinnedAndroidSdkRoot 'cmake\3.22.1\bin\cmake.exe' }
    if (Test-Path -LiteralPath $cmakeExe) {
        Add-Result 'CMake 3.22.1 bin\cmake.exe' $cmakeExe 'PASS'
    } else {
        Add-Result 'CMake 3.22.1 bin\cmake.exe' "missing: $cmakeExe - install `"cmake;3.22.1`"" 'FAIL'
    }

    # --- Free disk space on E: ------------------------------------------------
    $driveE = Get-PSDrive -Name E -ErrorAction SilentlyContinue
    if ($null -eq $driveE -or $null -eq $driveE.Free) {
        Add-Result 'Free disk space on E:' 'drive E: not found' 'FAIL'
    } else {
        $freeGb = [math]::Round($driveE.Free / 1GB, 1)
        if ($freeGb -ge $MinFreeGbOnE) {
            Add-Result 'Free disk space on E:' "$freeGb GB free (threshold $MinFreeGbOnE GB)" 'PASS'
        } else {
            Add-Result 'Free disk space on E:' "$freeGb GB free - below threshold $MinFreeGbOnE GB" 'FAIL'
        }
    }

    # --- WARN-only extras (do not affect exit code) ---------------------------
    $adbExe = if ($resolvedSdkRoot) { Join-Path $resolvedSdkRoot 'platform-tools\adb.exe' } else { $null }
    if ($adbExe -and (Test-Path -LiteralPath $adbExe)) {
        Add-Result 'adb (platform-tools)' $adbExe 'PASS'
    } else {
        Add-Result 'adb (platform-tools)' 'missing - only needed for build.ps1 -InstallToDevice' 'WARN'
    }

    $gradleBat = Join-Path $ProjectRoot 'gradlew.bat'
    if (Test-Path -LiteralPath $gradleBat) {
        Add-Result 'gradlew.bat at project root' $gradleBat 'PASS'
    } else {
        Add-Result 'gradlew.bat at project root' "missing: $gradleBat - app not scaffolded yet (not a toolchain failure)" 'WARN'
    }
}
catch {
    Write-Host "ERROR: doctor.ps1 itself failed: $($_.Exception.Message)" -ForegroundColor Red
    exit 2
}

# --- Table + summary ---------------------------------------------------------
$results | Format-Table -AutoSize | Out-String -Width 220 | Write-Host

$passCount = @($results | Where-Object { $_.Status -eq 'PASS' }).Count
$failCount = @($results | Where-Object { $_.Status -eq 'FAIL' }).Count
$warnCount = @($results | Where-Object { $_.Status -eq 'WARN' }).Count

Write-Host "Summary: $passCount PASS, $failCount FAIL, $warnCount WARN"

if ($failCount -gt 0) { exit 1 }
exit 0

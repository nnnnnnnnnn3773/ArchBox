<#
.SYNOPSIS
    ArchBox (com.archbox.app) reproducible on-device install + launch +
    evidence capture. Designed to degrade gracefully with a clear SKIP
    message when no phone is attached (the normal state of the dev host).

.DESCRIPTION
    Steps, in order:
      1. Locate adb: $env:ADB, else the pinned SDK path below, else PATH.
      2. Parse `adb devices -l`. Zero usable devices -> "SKIP: ..." and
         exit 2. A named -Serial that is not usable is also exit 2.
         Several usable devices without -Serial is a FAIL (exit 1),
         because picking one silently would corrupt the evidence trail.
      3. `adb install -r <ApkPath>`
      4. `adb logcat -c`
      5. `adb shell am start -W -n com.archbox.app/.MainActivity`
      6. Wait 3 s, then verify with `dumpsys activity top`.
      7. screencap on device + `adb pull` to screenshots\start-<ts>.png
         (shell+pull, NOT host redirection: PowerShell text redirection
         corrupts binary PNG data on Windows PowerShell 5.1).
      8. Capture 15 s of logcat to logs\logcat-<ts>.txt, filtered to
         ArchBox|AndroidRuntime|libarch|wnwayland|CRASH. The unfiltered
         capture is kept next to it as logcat-<ts>.raw.txt so a filter
         miss can never hide evidence.

    `screenshots\` and `logs\` are created next to this script
    (modules\m1-device-test\). No test result is claimed unless the
    step actually ran: every step prints PASS / FAIL / SKIP / INFO.

.PARAMETER ApkPath
    APK to install. Default: the debug build output of this repo.

.PARAMETER Serial
    adb serial (`adb devices -l` first column) when more than one
    usable device is attached. Optional on a single-device host.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\install-and-launch.ps1
    powershell -ExecutionPolicy Bypass -File .\install-and-launch.ps1 -Serial emulator-5554

.NOTES
    Exit codes: 0 = PASS (installed, launched, on top, evidence saved)
                1 = FAIL (adb/apk missing, install failed, app not on
                    top after launch, or evidence capture failed)
                2 = SKIP (no usable device: none attached, offline,
                    or unauthorized -- connect a phone / accept the
                    USB-debugging prompt, then rerun)
    Host: Windows PowerShell 5.1+ or PowerShell 7. Run from anywhere;
    paths below are absolute or relative to this script, not the cwd.
#>
[CmdletBinding()]
param(
    [string]$ApkPath = 'E:\linux arm\app\build\outputs\apk\debug\app-debug.apk',
    [string]$Serial = ''
)

$ErrorActionPreference = 'Continue'

$Package        = 'com.archbox.app'
$Activity       = '.MainActivity'
$PinnedAdb      = 'D:\procect vscode\sdkkkk\android-sdk\platform-tools\adb.exe'
$LogcatSeconds  = 15
$LaunchWaitSec  = 3
$LogPattern     = 'ArchBox|AndroidRuntime|libarch|wnwayland|CRASH'

$ScriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$ShotDir   = Join-Path $ScriptDir 'screenshots'
$LogDir    = Join-Path $ScriptDir 'logs'
$Stamp     = Get-Date -Format 'yyyyMMdd-HHmmss'

function Write-Line([string]$Text) { Write-Host $Text }
function Write-Pass([string]$Text) { Write-Host "PASS: $Text" }
function Write-Fail([string]$Text) { Write-Host "FAIL: $Text" }
function Write-Skip([string]$Text) { Write-Host "SKIP: $Text" }
function Write-Info([string]$Text) { Write-Host "INFO: $Text" }

function Resolve-Adb {
    if ($env:ADB -and (Test-Path -LiteralPath $env:ADB)) { return $env:ADB }
    if (Test-Path -LiteralPath $PinnedAdb) { return $PinnedAdb }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

$Adb = Resolve-Adb
if (-not $Adb) {
    Write-Fail "adb not found (checked `$env:ADB, pinned '$PinnedAdb', then PATH). Install platform-tools or set ADB."
    exit 1
}
Write-Info "adb: $Adb"

$AdbPrefix = @()
if ($Serial) { $AdbPrefix = @('-s', $Serial) }

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Rest)
    & $Adb @AdbPrefix @Rest
}

# ---- 2. Device check (before anything that touches the device) -----------
$deviceText = Invoke-Adb devices -l 2>$null
$seen   = @()   # "serial (state)" for every listed device
$usable = @()   # serials whose state is exactly 'device'
foreach ($line in ($deviceText -split "`r?`n")) {
    $t = $line.Trim()
    if (-not $t -or $t.StartsWith('*') -or $t -like 'List of devices*') { continue }
    $parts = $t -split '\s+'
    if ($parts.Count -lt 2) { continue }
    $seen += "$($parts[0]) ($($parts[1]))"
    if ($parts[1] -eq 'device') { $usable += $parts[0] }
}

if ($Serial) {
    if ($usable -notcontains $Serial) {
        Write-Skip "requested serial '$Serial' is not a usable device (seen: $($seen -join ', ')). Nothing attached, offline, or USB debugging not accepted. Connect the phone and rerun; no install attempted."
        exit 2
    }
    Write-Info "device: $Serial"
} elseif ($usable.Count -eq 0) {
    $detail = if ($seen.Count) { "seen but unusable: $($seen -join ', ')" } else { 'no devices listed' }
    Write-Skip "no usable Android device attached ($detail). Connect a phone with USB debugging enabled, then rerun. No install attempted."
    exit 2
} elseif ($usable.Count -gt 1) {
    Write-Fail "multiple usable devices ($($usable -join ', ')); rerun with -Serial <one-of-these> so evidence is attributable to a single phone."
    exit 1
} else {
    Write-Info "device: $($usable[0])"
}

foreach ($prop in 'ro.product.model', 'ro.hardware', 'ro.build.version.release', 'ro.build.version.sdk') {
    $val = (Invoke-Adb shell getprop $prop 2>$null | Out-String).Trim()
    Write-Info "$prop = $val"
}

# ---- 3. APK + install ------------------------------------------------------
if (-not (Test-Path -LiteralPath $ApkPath)) {
    Write-Fail "APK not found: $ApkPath (build first from repo root: .\gradlew.bat assembleDebug). No install attempted."
    exit 1
}
Write-Info "installing: $ApkPath"
$installOut = (Invoke-Adb install -r $ApkPath 2>&1 | Out-String).Trim()
Write-Info $installOut
if ($LASTEXITCODE -ne 0 -or $installOut -notmatch 'Success') {
    Write-Fail "adb install -r failed (exit $LASTEXITCODE). See output above; not attempting launch."
    exit 1
}
Write-Pass "installed $Package -r"

New-Item -ItemType Directory -Force -Path $ShotDir, $LogDir | Out-Null

# ---- 4/5. Clear logcat, launch --------------------------------------------
Invoke-Adb logcat -c 2>$null | Out-Null
Write-Info "logcat cleared"

Write-Info "launching: am start -W -n ${Package}/${Activity}"
$launchOut = (Invoke-Adb shell am start -W -n "${Package}/${Activity}" 2>&1 | Out-String).Trim()
Write-Info ($launchOut -replace "`r`n", "`n" -replace "`n", "`nINFO:   ")
$launched = ($LASTEXITCODE -eq 0)
if (-not $launched) { Write-Info "am start exited $LASTEXITCODE; dumpsys below is the authority" }

Start-Sleep -Seconds $LaunchWaitSec

$fail = $false

# ---- 6. dumpsys activity top check ----------------------------------------
Write-Info "checking foreground activity (dumpsys activity top)..."
$topText = (Invoke-Adb shell dumpsys activity top 2>&1 | Out-String)
$topHit = $false
foreach ($line in ($topText -split "`r?`n")) {
    if ($line -match [regex]::Escape($Package) -or $line -match 'MainActivity') {
        Write-Info "  $($line.Trim())"
        $topHit = $true
    }
}
if ($topHit -and $topText -match [regex]::Escape("$Package/$Activity")) {
    Write-Pass "dumpsys shows ${Package}/${Activity} on top"
} elseif ($topHit) {
    Write-Pass "dumpsys shows $Package in the top activity stack (exact component string differs; see lines above)"
} else {
    Write-Fail "dumpsys activity top does not mention $Package -- app did not come to foreground (crash on start? check logs\logcat-$Stamp.txt after capture)"
    $fail = $true
}

# ---- 7. Screenshot (device-side screencap + pull) -------------------------
$shotLocal  = Join-Path $ShotDir "start-$Stamp.png"
$shotRemote = "/sdcard/archbox-start-$Stamp.png"
Invoke-Adb shell screencap -p $shotRemote 2>$null | Out-Null
if ($LASTEXITCODE -eq 0) {
    $pullOut = (Invoke-Adb pull $shotRemote $shotLocal 2>&1 | Out-String).Trim()
    Write-Info $pullOut
}
Invoke-Adb shell rm -f $shotRemote 2>$null | Out-Null
if ((Test-Path -LiteralPath $shotLocal) -and (Get-Item -LiteralPath $shotLocal).Length -gt 0) {
    Write-Pass "screenshot saved: $shotLocal ($((Get-Item -LiteralPath $shotLocal).Length) bytes)"
} else {
    Write-Fail "screenshot missing or empty at $shotLocal (device screencap/pull failed; rerun and read the pull output above)"
    $fail = $true
}

# ---- 8. Logcat capture, 15 s, filtered ------------------------------------
$rawLog      = Join-Path $LogDir "logcat-$Stamp.raw.txt"
$filteredLog = Join-Path $LogDir "logcat-$Stamp.txt"
Write-Info "capturing logcat for ${LogcatSeconds}s -> $rawLog (filtered copy: $filteredLog)"
$logArgs = @($AdbPrefix) + @('logcat', '-v', 'threadtime')
$proc = Start-Process -FilePath $Adb -ArgumentList $logArgs `
    -RedirectStandardOutput $rawLog -RedirectStandardError "$rawLog.err" `
    -NoNewWindow -PassThru
Start-Sleep -Seconds $LogcatSeconds
if ($proc -and -not $proc.HasExited) { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue }
if ($proc) { $proc.WaitForExit() }

if ((Test-Path -LiteralPath $rawLog) -and (Get-Item -LiteralPath $rawLog).Length -gt 0) {
    @(
        "# ArchBox install-and-launch logcat capture $Stamp",
        "# device(s): $($seen -join ', ')   window: ${LogcatSeconds}s after launch of ${Package}/${Activity}",
        "# filter: $LogPattern   raw capture: $rawLog"
    ) | Set-Content -Encoding UTF8 -LiteralPath $filteredLog
    $hits = @(Get-Content -LiteralPath $rawLog | Select-String -Pattern $LogPattern)
    $hits | ForEach-Object { $_.Line } | Add-Content -Encoding UTF8 -LiteralPath $filteredLog
    Write-Pass "logcat saved: $filteredLog ($($hits.Count) filtered lines; raw capture kept alongside)"
    if ($hits.Count -eq 0) {
        Write-Info "no lines matched the filter -- inspect the raw capture before concluding the app was silent"
    }
} else {
    Write-Fail "logcat capture empty/missing: $rawLog (see $rawLog.err)"
    $fail = $true
}

# ---- Summary ----------------------------------------------------------------
Write-Info "evidence: $shotLocal"
Write-Info "evidence: $filteredLog"
if ($fail) {
    Write-Fail "install-and-launch finished WITH FAILURES (see FAIL lines above; evidence still captured)"
    exit 1
}
Write-Pass "install-and-launch complete"
exit 0

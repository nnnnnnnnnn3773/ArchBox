<#
.SYNOPSIS
    ArchBox (com.archbox.app) end-to-end on-device harness: install -r,
    launch, optional "Install Linux" tap, rootfs poll, LoaderProbe,
    logcat + screenshot evidence, summary table.

.DESCRIPTION
    Replaces/improves scripts\device-test\install-and-launch.ps1 (v2
    integrated harness). The v2 wrapper bug: its Invoke-Adb used a
    param() block with ValueFromRemainingArguments, so PowerShell
    parameter binding tried to eat dash-args such as `-r` (install),
    `-l` (devices/ls) or `-c` (logcat) as named parameters of the
    wrapper and the call died before adb ever ran. This script's
    Invoke-AdbNative deliberately has NO param() block and forwards
    $args verbatim:  & $Adb @prefix @args  -- dash-args survive.

    Steps, in order (see README.md in this directory for the runbook
    and marker interpretation):
      1. Resolve adb: -AdbPath, else $env:ADB, else
         $env:ANDROID_HOME / $env:ANDROID_SDK_ROOT platform-tools,
         else $env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe,
         else PATH. (No machine-specific pinned path is hardcoded.)
      2. Serial: -Serial, else $env:ADB_SERIAL, else
         $env:ANDROID_SERIAL, else auto-pick the single usable device.
         No usable device -> SKIP, exit 2. Several usable devices
         without a serial -> FAIL, exit 1 (evidence must be attributable).
      3. `adb install -r <ApkPath>` (must print Success, else FAIL 1).
      4. `adb logcat -c`, then launch MainActivity
         (`am start -W -n com.archbox.app/.MainActivity`), wait, verify
         with `dumpsys activity top` (the authority for "launched").
      5. Rootfs probe, FAIL-SOFT: `run-as com.archbox.app ls -l
         /data/data/com.archbox.app/files/archroot/current`.
         installed / not-installed / unknown(run-as denied). Unknown
         never aborts the run -- it is reported in the summary.
      6. If not installed: `uiautomator dump /sdcard/window_dump.xml`,
         pull it, parse the bounds of the node whose text is exactly
         "Install Linux" and compute the tap centre. The tap is ONLY
         issued with -TapInstall; the default (OFF) prints the planned
         tap and touches nothing.
      7. Poll the run-as marker every -PollSec (default 5 s) up to
         -TimeoutSec (default 600 s). Polling runs only when a tap was
         issued or the marker was already present -- with -TapInstall
         OFF and no rootfs there is nothing to wait for, so the run
         finishes fast and rerun guidance is printed instead of
         hanging for 10 minutes.
      8. LoaderProbe: `am start -n
         com.archbox.app/com.archbox.debugprobe.LoaderProbeActivity`,
         output captured and classified DENIED (exported=false refusal)
         / NOT_FOUND / RAN_PASS / RAN_FAIL / RAN_SKIP_NO_ROOTFS /
         RAN_UNKNOWN from the ARCHBOX_PROBE `OVERALL ...` logcat line.
      9. Logcat dump (`logcat -d -v threadtime`) saved raw plus a copy
         filtered to ARCHBOX|ARCHBOX_PROBE|AndroidRuntime|libarch.
     10. Final screencap (device-side `screencap -p` + pull; never host
         redirection, which corrupts PNGs on Windows PowerShell 5.1)
         and a summary table: installed? launched? rootfs? probe?

    Overall verdict: FAIL (exit 1) if install failed, the app is not
    on top, evidence capture failed, rootfs is not confirmed at the
    end (a probe OVERALL PASS also proves the rootfs), or the probe
    actually ran and reported OVERALL FAIL. Probe DENIED / NOT_FOUND
    is a loud WARN in the summary but does not by itself fail a run
    whose core install+launch+rootfs checks passed (see README).

.PARAMETER ApkPath
    APK to install -r. Default:
    E:\linux arm\app\build\outputs\apk\debug\app-debug.apk

.PARAMETER Serial
    adb serial for the target phone. Empty -> $env:ADB_SERIAL ->
    $env:ANDROID_SERIAL -> the single usable device. Nothing is
    hardcoded to a specific phone.

.PARAMETER AdbPath
    Explicit adb.exe path. Empty -> $env:ADB -> SDK env vars ->
    %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe -> PATH.

.PARAMETER TimeoutSec
    Max seconds to poll for the rootfs marker after a tap. Default 600.

.PARAMETER PollSec
    Seconds between marker polls. Default 5.

.PARAMETER TapInstall
    Actually tap the "Install Linux" button when found. Default OFF:
    only the planned tap centre is printed (safe dry behaviour).

.PARAMETER DryRun
    Print the full plan (resolved adb/serial/apk, every adb command,
    classification and exit-code rules) and exit 0 WITHOUT running any
    adb command or touching the device. Usable as a parse/smoke check
    on a host with no phone attached.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -DryRun

.EXAMPLE
    $env:ADB_SERIAL = '10CEA61LYF00131'   # e.g. the V2352A test phone
    powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -TapInstall

.NOTES
    Exit codes: 0 = PASS (installed, launched/on top, rootfs present,
                       evidence saved; probe DENIED is WARN-only, above)
                1 = FAIL (adb/apk missing, install failed, not on top,
                          rootfs unconfirmed after poll, probe ran+FAIL,
                          or evidence capture failed)
                2 = SKIP (no usable device: none/offline/unauthorized)
    Host: Windows PowerShell 5.1+ or PowerShell 7. This script never
    builds anything (no Gradle); the APK is an input. Evidence goes to
    screenshots\ and logs\ next to this script. No test result is
    claimed unless the step actually ran: every step prints
    PASS / FAIL / WARN / SKIP / INFO.
#>
[CmdletBinding()]
param(
    [string]$ApkPath = 'E:\linux arm\app\build\outputs\apk\debug\app-debug.apk',
    [string]$Serial = '',
    [string]$AdbPath = '',
    [ValidateRange(1, 86400)][int]$TimeoutSec = 600,
    [ValidateRange(1, 60)][int]$PollSec = 5,
    [switch]$TapInstall,
    [switch]$DryRun
)

$ErrorActionPreference = 'Continue'

$Package         = 'com.archbox.app'
$MainComponent   = "$Package/.MainActivity"
$ProbeComponent  = "$Package/com.archbox.debugprobe.LoaderProbeActivity"
$FilesDir        = "/data/data/$Package/files"
$MarkerPath      = "$FilesDir/archroot/current"
$InstallText     = 'Install Linux'
$LogPattern      = 'ARCHBOX|ARCHBOX_PROBE|AndroidRuntime|libarch'
$LaunchWaitSec   = 3
$ProbeWaitSec    = 20

$ScriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$ShotDir   = Join-Path $ScriptDir 'screenshots'
$LogDir    = Join-Path $ScriptDir 'logs'
$Stamp     = Get-Date -Format 'yyyyMMdd-HHmmss'

$script:Adb        = $null
$script:AdbPrefix  = @()

function Write-Pass([string]$Text) { Write-Host "PASS: $Text" }
function Write-Fail([string]$Text) { Write-Host "FAIL: $Text" }
function Write-Warn([string]$Text) { Write-Host "WARN: $Text" }
function Write-Skip([string]$Text) { Write-Host "SKIP: $Text" }
function Write-Info([string]$Text) { Write-Host "INFO: $Text" }

# --- adb / serial resolution (local filesystem + env only; runs no adb) ----
$script:AdbCandidates = @()
if ($AdbPath) { $script:AdbCandidates += $AdbPath }
if ($env:ADB) { $script:AdbCandidates += $env:ADB }
if ($env:ANDROID_HOME)    { $script:AdbCandidates += (Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe') }
if ($env:ANDROID_SDK_ROOT) { $script:AdbCandidates += (Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe') }
if ($env:LOCALAPPDATA)    { $script:AdbCandidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe') }

function Resolve-Adb {
    foreach ($cand in $script:AdbCandidates) {
        if ($cand -and (Test-Path -LiteralPath $cand)) { return $cand }
    }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}
$script:Adb = Resolve-Adb

$SerialEffective = $Serial
$SerialSource = '-Serial'
if (-not $SerialEffective -and $env:ADB_SERIAL) {
    $SerialEffective = $env:ADB_SERIAL; $SerialSource = '$env:ADB_SERIAL'
} elseif (-not $SerialEffective -and $env:ANDROID_SERIAL) {
    $SerialEffective = $env:ANDROID_SERIAL; $SerialSource = '$env:ANDROID_SERIAL'
} elseif (-not $SerialEffective) {
    $SerialSource = 'auto (single usable device)'
}
if (-not $SerialEffective) { $SerialEffective = '' }

# --- robust adb wrapper -----------------------------------------------------
# NO param() block on purpose: PowerShell parameter binding in a param()
# block eats dash-args (-r, -l, -c, -d, -s, -n, -W ...) as named wrapper
# parameters -- that is the v2 `install` bug. A simple function captures
# every token verbatim in $args, and `@args` splatting forwards it intact.
# Returns [pscustomobject]@{ ExitCode; Lines; Text } so callers never have
# to trust a stale $LASTEXITCODE left over from an unrelated native call.
function Invoke-AdbNative {
    $allArgs = @($script:AdbPrefix) + @($args)
    try {
        $out  = & $script:Adb @allArgs 2>&1
        $code = $LASTEXITCODE
        $lines = @($out | ForEach-Object { $_.ToString() })
        return [pscustomobject]@{ ExitCode = $code; Lines = $lines; Text = ($lines -join "`n") }
    } catch {
        $msg = $_.Exception.Message
        return [pscustomobject]@{ ExitCode = -1; Lines = @($msg); Text = $msg }
    }
}

# --- run-as rootfs marker probe (FAIL-SOFT) ---------------------------------
# archroot/current is a marker FILE holding the generation number
# (gen-<N>/ is the rootfs); a dir/symlink of that name (alternate layout)
# also counts as present. Single-command probes only: `adb shell` re-joins
# argv with spaces, so a remote `sh -c ...` script would be mangled.
# Returns State: installed | not-installed | unknown (run-as denied etc.).
# Unknown is a reportable state, never a crash and never a silent pass.
function Test-RootfsMarker {
    $r = Invoke-AdbNative shell run-as $Package ls -l $MarkerPath
    $text = $r.Text
    $first = ($r.Lines | Where-Object { $_.Trim() } | Select-Object -First 1)
    if ($first) { $first = $first.Trim() } else { $first = '<no output>' }
    if ($text -match 'not debuggable|run-as:.*fail|No such package|Permission denied') {
        return [pscustomobject]@{ State = 'unknown'; Detail = "run-as denied (exit $($r.ExitCode)): $first"; ExitCode = $r.ExitCode }
    }
    if ($r.ExitCode -eq 0 -and ($text -match 'archroot/current' -or $first -match '^[dl-]')) {
        return [pscustomobject]@{ State = 'installed'; Detail = $first; ExitCode = $r.ExitCode }
    }
    if ($text -match 'No such file or directory|cannot access.*archroot/current|No such') {
        return [pscustomobject]@{ State = 'not-installed'; Detail = $first; ExitCode = $r.ExitCode }
    }
    return [pscustomobject]@{ State = 'unknown'; Detail = "ls exit $($r.ExitCode): $first"; ExitCode = $r.ExitCode }
}

function Convert-BoundsToCenter([string]$Bounds) {
    if ($Bounds -match '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') {
        $x1 = [int]$Matches[1]; $y1 = [int]$Matches[2]
        $x2 = [int]$Matches[3]; $y2 = [int]$Matches[4]
        return [pscustomobject]@{
            X1 = $x1; Y1 = $y1; X2 = $x2; Y2 = $y2
            Cx = [int][Math]::Floor(($x1 + $x2) / 2)
            Cy = [int][Math]::Floor(($y1 + $y2) / 2)
            Bounds = $Bounds
        }
    }
    return $null
}

# Find the tap centre for a node whose text is exactly $WantedText in a
# uiautomator dump. XML parse first; attribute-order-independent chunk
# scan as fallback (uiautomator attribute order is not contractual).
function Find-TextCenter {
    param([string]$Path, [string]$WantedText)
    if (-not (Test-Path -LiteralPath $Path)) { return $null }
    $raw = Get-Content -LiteralPath $Path -Raw
    if (-not $raw -or -not $raw.Trim()) { return $null }
    try {
        $xml = [xml]$raw
        $nodes = $xml.SelectNodes("//node[@text='$WantedText']")
        foreach ($node in $nodes) {
            $c = Convert-BoundsToCenter ([string]$node.GetAttribute('bounds'))
            if ($c) { return $c }
        }
    } catch { }
    foreach ($chunk in ($raw -split '<node\s+')) {
        if ($chunk -match [regex]::Escape("text=`"$WantedText`"") -and
            $chunk -match 'bounds="(\[\d+,\d+\]\[\d+,\d+\])"') {
            $c = Convert-BoundsToCenter $Matches[1]
            if ($c) { return $c }
        }
    }
    return $null
}

# --- -DryRun: print the plan only, run no adb command, exit 0 --------------
if ($DryRun) {
    $apkInfo = if (Test-Path -LiteralPath $ApkPath) {
        "exists ($((Get-Item -LiteralPath $ApkPath).Length) bytes)"
    } else { 'MISSING (real run would FAIL exit 1)' }
    $adbInfo = if ($script:Adb) { $script:Adb } else {
        "NOT FOUND (real run would FAIL exit 1; candidates: $($script:AdbCandidates -join '; '); then PATH)"
    }
    $serialInfo = if ($SerialEffective) { "$SerialEffective (from $SerialSource)" } else { "<auto: single usable device> (from $SerialSource)" }
    $tapInfo = if ($TapInstall) {
        'ON  (-TapInstall): centre tap WILL be issued if rootfs is absent and the button is found'
    } else {
        'OFF (default): planned tap centre will be PRINTED only; no input tap is issued'
    }
    Write-Host "DRYRUN: ArchBox e2e plan -- no adb command will be executed, device untouched."
    Write-Host "DRYRUN: adb            : $adbInfo"
    Write-Host "DRYRUN: serial         : $serialInfo"
    Write-Host "DRYRUN: apk            : $ApkPath [$apkInfo]"
    Write-Host "DRYRUN: package        : $Package  main=$MainComponent  probe=$ProbeComponent"
    Write-Host "DRYRUN: rootfs marker  : run-as $Package ls -l $MarkerPath (FAIL-SOFT: unknown != crash)"
    Write-Host "DRYRUN: install button : text=`"$InstallText`" (uiautomator bounds centre)  tap: $tapInfo"
    Write-Host "DRYRUN: poll           : marker every ${PollSec}s up to ${TimeoutSec}s (only after a tap, or to confirm a pre-existing marker)"
    Write-Host "DRYRUN: logcat filter  : $LogPattern"
    Write-Host "DRYRUN: evidence       : $ShotDir\final-$Stamp.png ; $LogDir\logcat-$Stamp.txt (+ .raw.txt, window_dump-$Stamp.xml, probe-$Stamp.txt)"
    Write-Host 'DRYRUN: steps:'
    Write-Host 'DRYRUN:   1. adb devices -l                      -> none usable = SKIP exit 2; many w/o serial = FAIL exit 1'
    Write-Host "DRYRUN:   2. adb install -r `"$ApkPath`"        -> must print Success"
    Write-Host 'DRYRUN:   3. adb logcat -c                       (clear before launch)'
    Write-Host "DRYRUN:   4. adb shell am start -W -n $MainComponent ; wait ${LaunchWaitSec}s ; adb shell dumpsys activity top"
    Write-Host "DRYRUN:   5. adb shell run-as $Package ls -l $MarkerPath"
    Write-Host 'DRYRUN:   6. adb shell uiautomator dump /sdcard/window_dump.xml ; adb pull /sdcard/window_dump.xml <logs> ; parse bounds'
    Write-Host 'DRYRUN:   7. adb shell input tap <cx> <cy>       (ONLY with -TapInstall; default OFF prints the plan)'
    Write-Host "DRYRUN:   8. poll step 5 every ${PollSec}s up to ${TimeoutSec}s"
    Write-Host "DRYRUN:   9. adb shell am start -n $ProbeComponent -> classify DENIED/NOT_FOUND/RAN_* (exported=false may deny)"
    Write-Host 'DRYRUN:  10. adb logcat -d -v threadtime -> raw + filtered ; adb shell screencap -p /sdcard/... ; adb pull'
    Write-Host 'DRYRUN:  11. summary table: installed? launched? rootfs? probe? ; exit 0 pass / 1 fail / 2 skip-no-device'
    Write-Host 'DRYRUN: wrapper: Invoke-AdbNative forwards $args verbatim (& adb @args) -- dash-args like -r survive (v2 wrapper bug fixed).'
    exit 0
}

# --- real run ----------------------------------------------------------------
if (-not $script:Adb) {
    Write-Fail "adb not found (checked -AdbPath, `$env:ADB, ANDROID_HOME/ANDROID_SDK_ROOT, LOCALAPPDATA Android SDK, then PATH; candidates: $($script:AdbCandidates -join '; ')). Install platform-tools or set ADB."
    exit 1
}
Write-Info "adb: $script:Adb"

# 1. Device check (enumeration without -s prefix, selection after).
$dev = Invoke-AdbNative devices -l
if ($dev.ExitCode -ne 0) {
    Write-Fail "adb devices -l exited $($dev.ExitCode): $($dev.Text.Trim())"
    exit 1
}
$seen   = @()
$usable = @()
foreach ($line in $dev.Lines) {
    $t = $line.Trim()
    if (-not $t -or $t.StartsWith('*') -or $t -like 'List of devices*') { continue }
    $parts = $t -split '\s+'
    if ($parts.Count -lt 2) { continue }
    $seen += "$($parts[0]) ($($parts[1]))"
    if ($parts[1] -eq 'device') { $usable += $parts[0] }
}
if ($SerialEffective) {
    if ($usable -notcontains $SerialEffective) {
        Write-Skip "requested serial '$SerialEffective' (from $SerialSource) is not a usable device (seen: $($seen -join ', ')). Nothing attached, offline, or USB debugging not accepted. Connect the phone, accept the prompt, then rerun; no install attempted."
        exit 2
    }
    Write-Info "device: $SerialEffective (from $SerialSource)"
} elseif ($usable.Count -eq 0) {
    $detail = if ($seen.Count) { "seen but unusable: $($seen -join ', ')" } else { 'no devices listed' }
    Write-Skip "no usable Android device attached ($detail). Connect a phone with USB debugging enabled (or set ADB_SERIAL / pass -Serial), then rerun. No install attempted."
    exit 2
} elseif ($usable.Count -gt 1) {
    Write-Fail "multiple usable devices ($($usable -join ', ')); rerun with -Serial <one-of-these> (or ADB_SERIAL) so evidence is attributable to a single phone."
    exit 1
} else {
    $SerialEffective = $usable[0]
    Write-Info "device: $SerialEffective (auto-picked: only usable device)"
}
$script:AdbPrefix = @('-s', $SerialEffective)

foreach ($prop in 'ro.product.model', 'ro.hardware', 'ro.build.version.release', 'ro.build.version.sdk') {
    $pr = Invoke-AdbNative shell getprop $prop
    Write-Info "$prop = $($pr.Text.Trim())"
}

# 2. APK + install -r.
if (-not (Test-Path -LiteralPath $ApkPath)) {
    Write-Fail "APK not found: $ApkPath (build first from repo root: .\gradlew.bat assembleDebug -- this script never runs Gradle). No install attempted."
    exit 1
}
Write-Info "installing: adb install -r $ApkPath"
$inst = Invoke-AdbNative install -r $ApkPath
Write-Info ($inst.Text.Trim() -replace "`n", "`nINFO:   ")
$installed = ($inst.ExitCode -eq 0 -and $inst.Text -match 'Success')
if (-not $installed) {
    Write-Fail "adb install -r failed (exit $($inst.ExitCode), Success not printed). Not attempting launch."
    exit 1
}
Write-Pass "installed $Package -r"

New-Item -ItemType Directory -Force -Path $ShotDir, $LogDir | Out-Null
$fail = $false

# 3/4. Clear logcat, launch, verify foreground.
$clr = Invoke-AdbNative logcat -c
Write-Info "logcat cleared (exit $($clr.ExitCode))"
Write-Info "launching: am start -W -n $MainComponent"
$launch = Invoke-AdbNative shell am start -W -n $MainComponent
Write-Info ($launch.Text.Trim() -replace "`n", "`nINFO:   ")
Start-Sleep -Seconds $LaunchWaitSec

$top = Invoke-AdbNative shell dumpsys activity top
$topHit = $false
foreach ($line in $top.Lines) {
    if ($line -match [regex]::Escape($Package) -or $line -match 'MainActivity') {
        Write-Info "  $($line.Trim())"
        $topHit = $true
    }
}
$launched = $false
if ($topHit -and $top.Text -match [regex]::Escape($MainComponent)) {
    Write-Pass "dumpsys shows $MainComponent on top"; $launched = $true
} elseif ($topHit) {
    Write-Pass "dumpsys shows $Package in the top activity stack (exact component string differs; see lines above)"; $launched = $true
} else {
    Write-Fail "dumpsys activity top does not mention $Package -- app did not come to foreground (crash on start? inspect the logcat capture below)"
    $fail = $true
}

# 5/6. Rootfs state + optional "Install Linux" tap.
$root1 = Test-RootfsMarker
Write-Info "rootfs marker ($MarkerPath): state=$($root1.State) detail=$($root1.Detail)"
$tapped = $false
$tapDetail = 'not attempted (rootfs already installed)'

if ($root1.State -ne 'installed') {
    $dumpRemote = '/sdcard/window_dump.xml'
    $dumpLocal  = Join-Path $LogDir "window_dump-$Stamp.xml"
    $tapDetail = 'no tap issued'
    if ($launched) {
        $dumpRun = Invoke-AdbNative shell uiautomator dump $dumpRemote
        Write-Info "uiautomator dump (exit $($dumpRun.ExitCode)): $(($dumpRun.Text.Trim() -split "`n")[0])"
        $pull = Invoke-AdbNative pull $dumpRemote $dumpLocal
        if ($pull.ExitCode -eq 0 -and (Test-Path -LiteralPath $dumpLocal)) {
            Write-Info "UI dump pulled: $dumpLocal"
            $center = Find-TextCenter -Path $dumpLocal -WantedText $InstallText
            if ($center) {
                Write-Info "found text `"$InstallText`" bounds=$($center.Bounds) centre=($($center.Cx),$($center.Cy))"
                if ($TapInstall) {
                    $tap = Invoke-AdbNative shell input tap "$($center.Cx)" "$($center.Cy)"
                    if ($tap.ExitCode -eq 0) {
                        $tapped = $true
                        $tapDetail = "tapped centre ($($center.Cx),$($center.Cy)) bounds=$($center.Bounds)"
                        Write-Pass "tapped `"$InstallText`" at ($($center.Cx),$($center.Cy))"
                    } else {
                        $tapDetail = "input tap exit $($tap.ExitCode) at ($($center.Cx),$($center.Cy)): $($tap.Text.Trim())"
                        Write-Fail "input tap failed (exit $($tap.ExitCode)) -- polling skipped; tap manually in the UI, then rerun"
                        $fail = $true
                    }
                } else {
                    $tapDetail = "planned centre ($($center.Cx),$($center.Cy)) bounds=$($center.Bounds) -- NOT tapped (-TapInstall OFF)"
                    Write-Info "PLANNED TAP (not tapped, -TapInstall OFF): adb shell input tap $($center.Cx) $($center.Cy)  bounds=$($center.Bounds)"
                }
            } else {
                $tapDetail = "text `"$InstallText`" not found in UI dump"
                Write-Fail "UI dump has no `"$InstallText`" button -- UI not at the install screen, or the label changed. No tap issued; see $dumpLocal and the final screenshot."
                $fail = $true
            }
        } else {
            $tapDetail = "uiautomator pull failed (exit $($pull.ExitCode))"
            Write-Fail "could not pull $dumpRemote (exit $($pull.ExitCode)): $($pull.Text.Trim()) -- no tap issued"
            $fail = $true
        }
    } else {
        $tapDetail = 'skipped (app not on top, see launched FAIL above)'
        Write-Info "skipping UI dump/tap: app is not in the foreground."
    }
} else {
    Write-Info "rootfs already present -- skipping UI dump/tap."
}

# 7. Poll the marker (only when a tap was issued, or to confirm a
#    pre-existing marker; otherwise finish fast with guidance).
$rootFinal = $root1
$pollDetail = 'not run'
$shouldPoll = ($root1.State -eq 'installed') -or $tapped
if ($shouldPoll) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $iter = 0
    while ($true) {
        $iter++
        $rootFinal = Test-RootfsMarker
        Write-Info "poll #$iter state=$($rootFinal.State) elapsed=$([int]$sw.Elapsed.TotalSeconds)s detail=$($rootFinal.Detail)"
        if ($rootFinal.State -eq 'installed') {
            $pollDetail = "marker present on poll #$iter after $([int]$sw.Elapsed.TotalSeconds)s"
            Write-Pass "rootfs marker present: $pollDetail"
            break
        }
        if ($sw.Elapsed.TotalSeconds -ge $TimeoutSec) {
            $pollDetail = "timed out after ${TimeoutSec}s (last state=$($rootFinal.State)); install may still be running in the app -- watch the phone, then rerun"
            Write-Fail "rootfs poll timed out ($TimeoutSec s): $pollDetail"
            $fail = $true
            break
        }
        Start-Sleep -Seconds $PollSec
    }
    $sw.Stop()
} else {
    if ($root1.State -eq 'not-installed' -and -not $TapInstall) {
        $pollDetail = 'skipped: rootfs absent and no tap issued (-TapInstall OFF). Rerun with -TapInstall, or install in the app UI, then rerun'
    } elseif ($root1.State -eq 'unknown') {
        $pollDetail = "skipped: run-as state unknown ($($root1.Detail)) and no tap issued"
    } else {
        $pollDetail = "skipped: no tap issued ($tapDetail)"
    }
    Write-Info "poll $pollDetail"
}

# 8. LoaderProbe (capture + classify; exported=false may DENY the launch).
Write-Info "launching probe: am start -n $ProbeComponent"
$probeRun = Invoke-AdbNative shell am start -n $ProbeComponent
$probeStatus = ''
$probeDetail = ''
$probeLogText = ''
if ($probeRun.Text -match 'Permission Denial|not exported') {
    $probeStatus = 'DENIED'
    $probeDetail = "am refused the non-exported activity: $(($probeRun.Text.Trim() -split "`n")[0])"
    Write-Warn "probe $probeDetail -- flip android:exported to `"true`" ONLY in app/src/debug/AndroidManifest.xml (never src/main) and rebuild if a strict probe gate is needed."
} elseif ($probeRun.Text -match 'Error type 3|unable to resolve Intent|does not exist|Activity not started') {
    $probeStatus = 'NOT_FOUND'
    $probeDetail = "probe activity not resolvable in this APK: $(($probeRun.Text.Trim() -split "`n")[0])"
    Write-Warn "probe $probeDetail -- the debugprobe activity is not in the installed APK (release build, or probe not integrated); core install/launch/rootfs verdicts above still stand."
} else {
    $overall = $null
    $probeSw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($probeSw.Elapsed.TotalSeconds -lt $ProbeWaitSec) {
        $pl = Invoke-AdbNative logcat -d -s 'ARCHBOX_PROBE:V'
        $probeLogText = $pl.Text
        $ms = [regex]::Matches($pl.Text, 'OVERALL (PASS|FAIL|SKIP_NO_ROOTFS)[^\r\n]*')
        if ($ms.Count -gt 0) { $overall = $ms[$ms.Count - 1].Value.Trim(); break }
        Start-Sleep -Seconds 2
    }
    $probeSw.Stop()
    if ($overall -match 'OVERALL PASS') {
        $probeStatus = 'RAN_PASS'; $probeDetail = $overall
        Write-Pass "probe ran: $overall"
    } elseif ($overall -match 'OVERALL FAIL') {
        $probeStatus = 'RAN_FAIL'; $probeDetail = $overall
        Write-Fail "probe ran and FAILED: $overall"
        $fail = $true
    } elseif ($overall -match 'SKIP_NO_ROOTFS') {
        $probeStatus = 'RAN_SKIP_NO_ROOTFS'; $probeDetail = $overall
        Write-Warn "probe ran but no rootfs to probe: $overall (rootfs verdict below is authoritative)"
    } elseif ($probeRun.Text -match 'Starting: Intent') {
        $probeStatus = 'RAN_UNKNOWN'
        $probeDetail = "am reported Starting but no ARCHBOX_PROBE OVERALL line within ${ProbeWaitSec}s"
        Write-Warn "probe $probeDetail -- check logs\logcat-$Stamp.txt for ARCHBOX_PROBE lines"
    } else {
        $probeStatus = 'RAN_UNKNOWN'
        $probeDetail = "am exit $($probeRun.ExitCode): $(($probeRun.Text.Trim() -split "`n")[0])"
        Write-Warn "probe outcome unclear: $probeDetail"
    }
}
$probeFile = Join-Path $LogDir "probe-$Stamp.txt"
@(
    "# probe launch: am start -n $ProbeComponent  (device $SerialEffective, $Stamp)",
    "# classification: $probeStatus -- $probeDetail",
    '# --- am output ---',
    $probeRun.Text.Trim(),
    '# --- ARCHBOX_PROBE logcat seen during probe wait ---',
    $probeLogText.Trim()
) | Set-Content -Encoding UTF8 -LiteralPath $probeFile

# Root cause final rootfs verdict: marker, or a passing probe (loader_true
# can only pass against a real rootfs). UNKNOWN stays UNKNOWN, never PASS.
$rootfsYes = ($rootFinal.State -eq 'installed') -or ($probeStatus -eq 'RAN_PASS')
if (-not $rootfsYes) {
    $fail = $true
    Write-Fail "rootfs not confirmed at end of run (marker state=$($rootFinal.State): $($rootFinal.Detail); $pollDetail; tap: $tapDetail)"
}

# 9. Logcat dump -> raw + filtered.
$rawLog      = Join-Path $LogDir "logcat-$Stamp.raw.txt"
$filteredLog = Join-Path $LogDir "logcat-$Stamp.txt"
$lcAll = Invoke-AdbNative logcat -d -v threadtime
$lcAll.Text | Set-Content -Encoding UTF8 -LiteralPath $rawLog
if ((Test-Path -LiteralPath $rawLog) -and (Get-Item -LiteralPath $rawLog).Length -gt 0) {
    @(
        "# ArchBox e2e-install logcat capture $Stamp",
        "# device: $SerialEffective   tap: $tapDetail",
        "# probe: $probeStatus -- $probeDetail",
        "# filter: $LogPattern   raw capture: $rawLog"
    ) | Set-Content -Encoding UTF8 -LiteralPath $filteredLog
    $hits = @(Get-Content -LiteralPath $rawLog | Select-String -Pattern $LogPattern)
    $hits | ForEach-Object { $_.Line } | Add-Content -Encoding UTF8 -LiteralPath $filteredLog
    Write-Pass "logcat saved: $filteredLog ($($hits.Count) filtered lines; raw capture kept alongside)"
    if ($hits.Count -eq 0) { Write-Info "no lines matched the filter -- inspect the raw capture before concluding the app was silent" }
} else {
    Write-Fail "logcat capture empty/missing: $rawLog (logcat exit $($lcAll.ExitCode): $($lcAll.Text.Trim()))"
    $fail = $true
}

# 10. Final screenshot (device-side screencap + pull, remote cleaned up).
$shotLocal  = Join-Path $ShotDir "final-$Stamp.png"
$shotRemote = "/sdcard/archbox-final-$Stamp.png"
$cap = Invoke-AdbNative shell screencap -p $shotRemote
if ($cap.ExitCode -eq 0) {
    $pullShot = Invoke-AdbNative pull $shotRemote $shotLocal
    Write-Info $pullShot.Text.Trim()
}
Invoke-AdbNative shell rm -f $shotRemote | Out-Null
if ((Test-Path -LiteralPath $shotLocal) -and (Get-Item -LiteralPath $shotLocal).Length -gt 0) {
    Write-Pass "screenshot saved: $shotLocal ($((Get-Item -LiteralPath $shotLocal).Length) bytes)"
} else {
    Write-Fail "final screenshot missing or empty at $shotLocal (screencap/pull failed; rerun and read the pull output above)"
    $fail = $true
}

# 11. Summary table + exit code.
$installedStr = if ($installed) { 'YES' } else { 'NO' }
$launchedStr  = if ($launched) { 'YES' } else { 'NO' }
if ($rootfsYes) { $rootfsStr = 'YES' }
elseif ($rootFinal.State -eq 'unknown') { $rootfsStr = 'UNKNOWN' }
else { $rootfsStr = 'NO' }
$rootfsDetail = "marker=$($rootFinal.State) ($($rootFinal.Detail)); poll: $pollDetail; tap: $tapDetail"
if ($rootFinal.State -ne 'installed' -and $probeStatus -eq 'RAN_PASS') {
    $rootfsDetail += '; confirmed via probe OVERALL PASS (run-as marker unavailable)'
}
$evidenceStr = if (-not $fail) { 'YES' } else { 'see FAIL lines' }

$summary = @(
    [pscustomobject]@{ Check = 'installed'; Result = $installedStr; Detail = "adb install -r Success ($ApkPath)" },
    [pscustomobject]@{ Check = 'launched';  Result = $launchedStr;  Detail = "dumpsys activity top ($MainComponent); am start exit $($launch.ExitCode)" },
    [pscustomobject]@{ Check = 'rootfs';    Result = $rootfsStr;    Detail = $rootfsDetail },
    [pscustomobject]@{ Check = 'probe';     Result = $probeStatus;  Detail = $probeDetail },
    [pscustomobject]@{ Check = 'evidence';  Result = $evidenceStr;  Detail = "screenshot=$shotLocal ; logcat=$filteredLog ; probe=$probeFile" }
)
Write-Host ''
Write-Host '=== SUMMARY ==='
Write-Host (($summary | Format-Table -AutoSize | Out-String -Width 220).TrimEnd())
Write-Host "evidence: $shotLocal"
Write-Host "evidence: $filteredLog (raw: $rawLog)"
Write-Host "evidence: $probeFile"

if ($fail) {
    Write-Fail "e2e-install finished WITH FAILURES (see FAIL/WARN lines above; evidence still captured). Probe DENIED/NOT_FOUND alone does not fail a run -- see 'probe' row."
    exit 1
}
Write-Pass "e2e-install complete"
exit 0

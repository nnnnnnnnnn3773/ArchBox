<#
.SYNOPSIS
    Vendors the CronyX embedded Wayland compositor (waylandcomp + minimal adrenotools)
    into this directory. SOURCE IS READ-ONLY: this script only READS from $SourceRoot
    and only WRITES under $DestRoot (this folder). It refuses to run if the destination
    is on D: or inside the source tree.

.DESCRIPTION
    Copies:
      * app/src/main/cpp/waylandcomp/**                       -> cpp\waylandcomp
      * minimal app/src/main/cpp/adrenotools/** needed to build/link libtnwayland:
          - target `adrenotools` (CMakeLists.txt): src/driver.cpp + src/bcenabler.cpp,
            include/adrenotools/*.h, gen/bcenabler_patch.h ("gen/..." include),
            src/hook/* (add_subdirectory(src/hook) builds hook_impl/main_hook/
            file_redirect_hook/gsl_alloc_hook SHARED libs which driver.cpp dlopens
            from hookLibDir = nativeLibraryDir at runtime), lib/linkernsbypass/*
            (add_subdirectory(lib/linkernsbypass), static lib linked into adrenotools).
          - waylandcomp itself only #includes <adrenotools/driver.h> (vk_loader.c)
            and links target `adrenotools`, so nothing else from adrenotools is needed.
            Excluded: .git/**, tools/**, meson.build, README.md, build_asm.sh,
            src/bcenabler_patch.s (generator input for gen/bcenabler_patch.h).
      * Attribution: the CREDITS.md referenced by waylandcomp/CMakeLists.txt does NOT
        exist inside waylandcomp/; the only CREDITS.md in the source cpp tree is
        winlator/vulkan_render/wfg/CREDITS.md (WFG, optionally linked by waylandcomp
        when a `wfg` target exists). Its text plus the root MIT LICENSE are written
        to ATTRIBUTION.txt next to this script.

    Build outputs are excluded everywhere (build/, .cxx/, CMakeFiles/, *.o, ...);
    prebuilt/lib/*.so inside waylandcomp are INPUTS and are copied.

    After copying, the destination copies of waylandcomp/src/*.c are patched for the
    new Java package (source files are never touched):
      com/winlator/cmod/runtime/display/wayland/WaylandCompositor -> com/archbox/wayland/WaylandCompositor
      Java_com_winlator_cmod_runtime_display_wayland_WaylandCompositor_ -> Java_com_archbox_wayland_WaylandCompositor_
    Without this the JNI symbols / JNI_OnLoad FindClass would not match
    com.archbox.wayland.WaylandCompositor. Pass -NoPatch to skip (verbatim copy).

    Idempotent: re-running copies over the destination (-Clean first removes
    cpp\waylandcomp and cpp\adrenotools) and re-applies the patch.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\vendor-copy.ps1
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\vendor-copy.ps1 -Clean -NoPatch
#>
[CmdletBinding()]
param(
    [string]$SourceRoot = 'D:\procect vscode\winlator-ref4ik--bionic-ref4ik',
    [string]$DestRoot = '',
    [switch]$Clean,
    [switch]$NoPatch
)

$ErrorActionPreference = 'Stop'

# --- Guards: destination must never be on D:, never inside the read-only source. ---
if ([string]::IsNullOrWhiteSpace($DestRoot)) { $DestRoot = $PSScriptRoot }
if ([string]::IsNullOrWhiteSpace($DestRoot)) { throw 'DestRoot is empty (run from the vendor dir or pass -DestRoot).' }
$destFull = [System.IO.Path]::GetFullPath($DestRoot)
$srcFull  = [System.IO.Path]::GetFullPath($SourceRoot)
if ($destFull -match '^[dD]:') { throw "Refusing to run: destination '$destFull' is on D:. Vendor output must stay outside the source drive/tree." }
if ($destFull.Equals($srcFull, [System.StringComparison]::OrdinalIgnoreCase) -or
    $destFull.StartsWith($srcFull.TrimEnd('\') + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing to run: destination '$destFull' is inside the read-only source '$srcFull'."
}
if (-not (Test-Path -LiteralPath $srcFull)) { throw "Source root not found: $srcFull" }

$waylandSrc = Join-Path $srcFull 'app\src\main\cpp\waylandcomp'
$adrenoSrc  = Join-Path $srcFull 'app\src\main\cpp\adrenotools'
if (-not (Test-Path -LiteralPath $waylandSrc)) { throw "waylandcomp not found: $waylandSrc" }
if (-not (Test-Path -LiteralPath $adrenoSrc))  { throw "adrenotools not found: $adrenoSrc" }

$waylandDst = Join-Path $destFull 'cpp\waylandcomp'
$adrenoDst  = Join-Path $destFull 'cpp\adrenotools'

if ($Clean) {
    foreach ($d in @($waylandDst, $adrenoDst)) {
        if (Test-Path -LiteralPath $d) { Remove-Item -LiteralPath $d -Recurse -Force }
    }
}

# Build-output exclusions (path fragment / extension based). prebuilt\*.so are kept:
# they live under waylandcomp\prebuilt\lib and are build INPUTS, not outputs.
function Test-Excluded([string]$fullPath) {
    $p = $fullPath.Replace('\', '/')
    if ($p -match '/\.git(/|$)') { return $true }
    if ($p -match '/(build|\.cxx|CMakeFiles|cmake-build-[^/]*)(/|$)') { return $true }
    if ($p -match '/CMakeCache\.txt$' -or $p -match '/cmake_install\.cmake$' -or $p -match '/\.ninja(_deps|_log)?$') { return $true }
    if ($p -match '\.(o|obj|d|a\.tmp)$') { return $true }
    return $false
}

$copied = New-Object System.Collections.Generic.List[string]

function Copy-Tree([string]$fromDir, [string]$toDir) {
    Get-ChildItem -LiteralPath $fromDir -Recurse -File | ForEach-Object {
        if (Test-Excluded $_.FullName) { return }
        $rel = $_.FullName.Substring([System.IO.Path]::GetFullPath($fromDir).TrimEnd('\').Length + 1)
        $dst = Join-Path $toDir $rel
        $parent = Split-Path -Parent $dst
        if ($parent -and -not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
        Copy-Item -LiteralPath $_.FullName -Destination $dst -Force
        $copied.Add($dst)
    }
}

# 1) waylandcomp: whole tree minus build outputs.
Copy-Tree $waylandSrc $waylandDst

# 2) adrenotools: minimal explicit include list (see header for why each group is needed).
$adrenoInclude = @(
    'CMakeLists.txt',
    'LICENSE',
    'adrenotools.pc.in',
    'include\adrenotools\bcenabler.h',
    'include\adrenotools\driver.h',
    'include\adrenotools\priv.h',
    'gen\bcenabler_patch.h',
    'src\driver.cpp',
    'src\bcenabler.cpp',
    'src\hook\CMakeLists.txt',
    'src\hook\hook_impl.cpp',
    'src\hook\hook_impl.h',
    'src\hook\hook_impl_params.h',
    'src\hook\kgsl.h',
    'src\hook\main_hook.c',
    'src\hook\file_redirect_hook.c',
    'src\hook\gsl_alloc_hook.c',
    'lib\linkernsbypass\CMakeLists.txt',
    'lib\linkernsbypass\android_linker_ns.cpp',
    'lib\linkernsbypass\android_linker_ns.h',
    'lib\linkernsbypass\elf_soname_patcher.cpp',
    'lib\linkernsbypass\elf_soname_patcher.h',
    'lib\linkernsbypass\LICENSE'
)
foreach ($rel in $adrenoInclude) {
    $srcFile = Join-Path $adrenoSrc $rel
    if (-not (Test-Path -LiteralPath $srcFile)) { throw "adrenotools file missing in source: $rel" }
    $dst = Join-Path $adrenoDst $rel
    $parent = Split-Path -Parent $dst
    if ($parent -and -not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
    Copy-Item -LiteralPath $srcFile -Destination $dst -Force
    $copied.Add($dst)
}

# 3) JNI package patch on DESTINATION copies only (source untouched).
$patApplied = 0
if (-not $NoPatch) {
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    Get-ChildItem -LiteralPath $waylandDst -Recurse -File -Include *.c,*.h | ForEach-Object {
        $text = [System.IO.File]::ReadAllText($_.FullName)
        $new = $text.Replace('com/winlator/cmod/runtime/display/wayland/WaylandCompositor', 'com/archbox/wayland/WaylandCompositor')
        $new = $new.Replace('Java_com_winlator_cmod_runtime_display_wayland_WaylandCompositor_', 'Java_com_archbox_wayland_WaylandCompositor_')
        if ($new -ne $text) {
            [System.IO.File]::WriteAllText($_.FullName, $new, $utf8NoBom)
            $script:patApplied++
            Write-Host ("patched JNI package: " + $_.FullName.Substring($destFull.Length + 1))
        }
    }
    # Fail loudly if the old FQCN survives anywhere in the vendored native sources.
    $leftover = Get-ChildItem -LiteralPath $waylandDst -Recurse -File -Include *.c,*.h |
        Select-String -SimpleMatch 'com_winlator_cmod_runtime_display_wayland' -List
    if ($leftover) { throw "Old JNI package still present after patch: $($leftover.Path -join ', ')" }
}

# 4) ATTRIBUTION.txt: verbatim CREDITS.md (wfg) if present + root MIT LICENSE.
$attrPath = Join-Path $destFull 'ATTRIBUTION.txt'
$attr = New-Object System.Text.StringBuilder
[void]$attr.AppendLine('Wayland compositor vendor attribution')
[void]$attr.AppendLine('=====================================')
[void]$attr.AppendLine('')
[void]$attr.AppendLine('Vendored from the CronyX / Winlator (ref4ik bionic) source tree:')
[void]$attr.AppendLine("  $srcFull")
[void]$attr.AppendLine('  app/src/main/cpp/waylandcomp + minimal app/src/main/cpp/adrenotools')
[void]$attr.AppendLine('')
[void]$attr.AppendLine('Note: waylandcomp/CMakeLists.txt refers to a CREDITS.md, but no such file')
[void]$attr.AppendLine('exists inside waylandcomp/. The only CREDITS.md in the source native tree')
[void]$attr.AppendLine('is the WFG one below (waylandcomp links a `wfg` target when present).')
[void]$attr.AppendLine('')
$credits = Join-Path $srcFull 'app\src\main\cpp\winlator\vulkan_render\wfg\CREDITS.md'
if (Test-Path -LiteralPath $credits) {
    [void]$attr.AppendLine('----- app/src/main/cpp/winlator/vulkan_render/wfg/CREDITS.md (verbatim) -----')
    [void]$attr.AppendLine([System.IO.File]::ReadAllText($credits).TrimEnd())
    [void]$attr.AppendLine('')
}
$rootLicense = Join-Path $srcFull 'LICENSE'
if (Test-Path -LiteralPath $rootLicense) {
    [void]$attr.AppendLine('----- LICENSE (repo root, verbatim) -----')
    [void]$attr.AppendLine([System.IO.File]::ReadAllText($rootLicense).TrimEnd())
    [void]$attr.AppendLine('')
}
[void]$attr.AppendLine('adrenotools (Billy Laws, BSD-2-Clause) keeps its own LICENSE file inside')
[void]$attr.AppendLine('cpp/adrenotools/LICENSE. lib/linkernsbypass keeps cpp/adrenotools/lib/linkernsbypass/LICENSE.')
$utf8NoBom2 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($attrPath, $attr.ToString(), $utf8NoBom2)

# --- Report: file list + totals. ---
Write-Host ''
Write-Host 'Copied files (relative to vendor dir):'
$total = 0L
foreach ($f in ($copied | Sort-Object)) {
    $len = (Get-Item -LiteralPath $f).Length
    $total += $len
    Write-Host ("  {0}  ({1} bytes)" -f $f.Substring($destFull.Length + 1), $len)
}
Write-Host ''
Write-Host ("waylandcomp files : {0}" -f (Get-ChildItem -LiteralPath $waylandDst -Recurse -File).Count)
Write-Host ("adrenotools files : {0}" -f (Get-ChildItem -LiteralPath $adrenoDst -Recurse -File).Count)
Write-Host ("JNI-patched files : {0}{1}" -f $patApplied, $(if ($NoPatch) { ' (disabled: -NoPatch)' } else { '' }))
Write-Host ("Total copied      : {0} files, {1} bytes ({2:N2} MiB)" -f $copied.Count, $total, ($total / 1MB))
Write-Host ("Attribution       : {0}" -f $attrPath.Replace($destFull, '.'))
Write-Host 'Done. Source tree was only read.'

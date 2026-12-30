<#
.SYNOPSIS
  Downloads the pinned Arch Linux ARM aarch64 rootfs (or reuses a previous
  download of the right size) and verifies its size and SHA-256 against the
  pin documented in PINNED_ROOTFS.md.

.DESCRIPTION
  Defaults below are the same values as PINNED_ROOTFS.md / the
  DEFAULT_ROOTFS_URL, PINNED_ROOTFS_SHA256_HEX and PINNED_ROOTFS_SIZE_BYTES
  constants intended for RootfsInstaller.kt. Override with -Url,
  -ExpectedSha256 or -ExpectedSize when re-pinning a new asset, then update
  the defaults here, PINNED_ROOTFS.md and RootfsInstaller.kt together.

  Prints PASS and exits 0 on match; prints FAIL and exits 1 on any mismatch
  or download error. The asset is 163,892,644 bytes; do not run this against
  an asset over ~400 MB without intending a large download.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\verify-pin.ps1
#>
[CmdletBinding()]
param(
    [string]$Url = 'https://github.com/termux/proot-distro/releases/download/v4.34.2/archlinux-aarch64-pd-v4.34.2.tar.xz',
    [string]$ExpectedSha256 = 'dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81',
    [long]$ExpectedSize = 163892644,
    # Empty = <script dir>\dl, resolved after the param block ($PSScriptRoot
    # is not populated inside a param default value).
    [string]$OutDir = '',
    [string]$FileName = 'archlinux-aarch64-pd-v4.34.2.tar.xz'
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $PSScriptRoot 'dl'
}

function Fail([string]$Message) {
    Write-Host "FAIL: $Message" -ForegroundColor Red
    exit 1
}

if (-not (Test-Path -LiteralPath $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
}
$assetPath = Join-Path $OutDir $FileName

if ((Test-Path -LiteralPath $assetPath) -and ((Get-Item -LiteralPath $assetPath).Length -eq $ExpectedSize)) {
    Write-Host "Existing file has expected size ($ExpectedSize bytes); skipping download: $assetPath"
}
else {
    if (Test-Path -LiteralPath $assetPath) {
        Write-Host "Existing file size differs from pin; re-downloading."
        Remove-Item -LiteralPath $assetPath -Force
    }
    Write-Host "Downloading $Url"
    Write-Host "  -> $assetPath"
    try {
        if (Get-Command curl.exe -ErrorAction SilentlyContinue) {
            & curl.exe --fail --location --output $assetPath $Url
            if ($LASTEXITCODE -ne 0) { throw "curl.exe exited with code $LASTEXITCODE" }
        }
        else {
            Invoke-WebRequest -Uri $Url -OutFile $assetPath
        }
    }
    catch {
        Fail "download failed: $_"
    }
}

$actualSize = (Get-Item -LiteralPath $assetPath).Length
Write-Host "Size:   actual=$actualSize expected=$ExpectedSize"
if ($actualSize -ne $ExpectedSize) {
    Fail "size mismatch (actual $actualSize != expected $ExpectedSize)"
}

Write-Host 'Computing SHA-256 (Get-FileHash)...'
$actualSha256 = (Get-FileHash -LiteralPath $assetPath -Algorithm SHA256).Hash.ToLowerInvariant()
$expectedSha256 = $ExpectedSha256.Trim().ToLowerInvariant()
Write-Host "SHA256: actual=$actualSha256"
Write-Host "        expected=$expectedSha256"

if ($actualSha256 -ne $expectedSha256) {
    Fail 'SHA-256 mismatch'
}

Write-Host 'PASS: size and SHA-256 match the pin.' -ForegroundColor Green
exit 0

# Pinned Arch Linux ARM aarch64 rootfs

Primary pin as of 2026-12-31: the ArchBox-built kde rootfs (lite + KDE
Plasma) published by ArchBox-rootfs CI (release
`rootfs-202612310759-kde-arm24`), wired into
`app/src/main/java/com/archbox/installer/RootfsInstaller.kt`.
Superseded pins (lite edition `rootfs-202612310749-lite-arm24` and the
proot-distro v4.34.2 pin before it) are preserved below as history; the
ThothTerm / official-tarball notes stay as alternatives record.

## Primary pin (chosen)

| Field | Value |
|---|---|
| Asset name | `rootfs-kde.tar.xz` |
| Download URL (`browser_download_url`) | `https://github.com/nnnnnnnnnn3773/ArchBox-rootfs/releases/download/rootfs-202612310759-kde-arm24/rootfs-kde.tar.xz` |
| Size (bytes) | `686014428` (686.0 MB decimal / 654.3 MiB) |
| SHA-256 (lowercase hex) | `89b19322c62a6f837ddb109abbe0868febb23318191f3447f8739fd1eb3cfbbe` |

### Exact source of the hash and size

- SHA-256 (two independent sources, required to agree):
  1. GitHub's release-asset `digest` field (REST API) for this asset on
     release `rootfs-202612310759-kde-arm24`:
     `sha256:89b19322c62a6f837ddb109abbe0868febb23318191f3447f8739fd1eb3cfbbe`.
  2. The release's own `SHA256SUMS.txt` asset (CI `sha256sum` output):
     `89b19322c62a6f837ddb109abbe0868febb23318191f3447f8739fd1eb3cfbbe  rootfs-kde.tar.xz`.
     Fetched and compared 2026-12-31 — identical.
- Size: REST API asset `size` = `686014428`, cross-checked the same day
  with a live `HEAD` on the download URL (following the 302 to GitHub's
  asset CDN): `Content-Length: 686014428`.
- Build provenance: ArchBox-rootfs GitHub Actions run `52927031055`
  (native `ubuntu-24.04-arm`, pacstrap + provision; archive verified in
  CI to contain `usr/bin/labwc`, `usr/bin/foot`, `usr/bin/weston`).
  `packages-kde.txt` on the same release lists every installed package
  (585 packages; includes `kwin 6.8.4-3`, `plasma-workspace 6.8.4-1`,
  `plasma-desktop 6.8.4-1`, `mesa 1:26.3.3-1`).
- Live re-verification: `verify-pin.ps1` in this directory downloads the
  asset and compares `Get-FileHash -Algorithm SHA256` against the pin
  above (defaults updated to this pin on 2026-12-31).

### Previous pins (superseded)

- Lite edition (superseded the same day by the kde edition above):
  `rootfs-202612310749-lite-arm24` / `rootfs-lite.tar.xz`, size
  `273283896`, SHA-256
  `2a91adfcd130b324c6dae1d500d9b3aba1614f11ac0ecb535673eaaadc5df1f7`
  (ArchBox-rootfs run `52926044127`). Superseded because the primary
  image is now the desktop (KDE Plasma) edition; lite remains
  buildable on demand.
- Asset: `archlinux-aarch64-pd-v4.34.2.tar.xz` from
  `termux/proot-distro` release `v4.34.2` (last asset-bearing release;
  v4.35+ and v5.x publish no tarballs), size `163892644`,
  SHA-256 `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`.
  It served as the device-proven bootstrap while the manual-map loader
  was developed.
- Superseded because ArchBox now builds its own image: the lite edition
  ships the exact `packages.txt` set (base + labwc/foot/weston/mesa/
  pipewire stack) that the proot-distro bootstrap lacks, from a
  versioned, immutable tag URL in our own ArchBox-rootfs repo.
- Format fit (unchanged): `RootfsInstaller.extractTarXz` only handles
  XZ-compressed tar (`XZCompressorInputStream`); both the old and the
  current pin are `.tar.xz`. The installer strips the single top-level
  directory (`rootfs-lite/` here, `archlinux-aarch64/` there).

## Kotlin snippet (drop into RootfsInstaller.kt, replacing lines 32–39)

```kotlin
const val DEFAULT_ROOTFS_URL: String =
    "https://github.com/nnnnnnnnnn3773/ArchBox-rootfs/releases/download/rootfs-202612310759-kde-arm24/rootfs-kde.tar.xz"

const val PINNED_ROOTFS_SHA256_HEX: String =
    "89b19322c62a6f837ddb109abbe0868febb23318191f3447f8739fd1eb3cfbbe"

const val PINNED_ROOTFS_SIZE_BYTES: Long = 686_014_428L
```

## Fallback URL (documented, not drop-in yet)

ThothTerm (Lord1Egypt/AndroidThothTerm) pinned rootfs — immutable release
`arch-rootfs-aarch64-03a4c669ed6f`:

| Field | Value |
|---|---|
| URL | `https://github.com/Lord1Egypt/AndroidThothTerm/releases/download/arch-rootfs-aarch64-03a4c669ed6f/thothterm-arch-aarch64-rootfs-03a4c669ed6f.tar.gz` |
| Size (bytes) | `199826020` |
| SHA-256 | `03a4c669ed6f89d044a9e83dce54c554f04885fd1bb7d1793f5b95b7cc0f48d1` |

Hash source, quoted verbatim from the release asset
`thothterm-arch-aarch64-rootfs-03a4c669ed6f.tar.gz.sha256`:

```
03a4c669ed6f89d044a9e83dce54c554f04885fd1bb7d1793f5b95b7cc0f48d1  thothterm-arch-aarch64-rootfs-03a4c669ed6f.tar.gz
```

The same values are pinned in that repo's
`garden-arch`/`garden-security` `distro.properties` (`sha256=03a4c669…`,
`compressedSize=199826020`) and its `docs/garden/security/ROOTFS_PROVENANCE.md`
(138 unmodified Arch Linux ARM packages: `base archlinuxarm-keyring sudo
ca-certificates curl`, package state as of 2026-09-30, built reproducibly).
Caveat: it is `.tar.gz`, so it is **not** a drop-in fallback until
`RootfsInstaller` gains a gzip (or format-sniffing) extractor path. Note
there is no `SHA256SUMS.txt` on the `arch-rootfs-aarch64-…` release itself —
the `.tar.gz.sha256` sibling file above is its checksum record (the APK
releases such as `arch-v0.1.6` do ship a `SHA256SUMS.txt`, but it covers
only the APKs, not the rootfs).

## Alternative considered: official Arch Linux ARM tarball

`http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz` —
`829367415` bytes, `Last-Modified: Wed, 05 Aug 2026 12:41:36 GMT`, with
`.md5` sibling containing `23eec86365b24f7913c403e8f4e8719b  ArchLinuxARM-aarch64-latest.tar.gz`.
It is a moving `latest` target (the hash rots on every upstream rebuild and
cannot be pinned to a versioned URL), it is a full bare-metal system
(kernel/boot files for real devices, ~5× the size) rather than the minimal
proot bootstrap, and it is also `.tar.gz`.

### Recommendation

1. Pin the ArchBox-built kde `.tar.xz` asset as primary (current pin above): versioned immutable tag, exact `packages.txt` package set including the KDE Plasma desktop stack, XZ format consumable by the existing extractor unchanged.
2. Keep ThothTerm's reproducible `.tar.gz` rootfs as the documented fallback, and switch only together with adding a gzip extractor path to the installer.
3. Do not pin the official ArchLinuxARM `latest.tar.gz`: unversioned, 829 MB, bare-metal-oriented, and its checksum cannot stay valid.

## Update procedure

1. Publish a new ArchBox-rootfs release (GitHub Actions
   `Build ArchBox rootfs`, native `ubuntu-24.04-arm`); each run creates a
   new timestamped tag — never reuse or replace a published tag.
2. For the new asset, record `browser_download_url`, exact size
   (REST API asset `size`, cross-checked with a live `HEAD`
   `Content-Length`), and the GitHub `digest` (`sha256:…`), and confirm
   it equals the release's `SHA256SUMS.txt` line — all from the same
   release asset, never from a `latest` URL.
3. Update `DEFAULT_ROOTFS_URL`, `PINNED_ROOTFS_SHA256_HEX` and
   `PINNED_ROOTFS_SIZE_BYTES` in `RootfsInstaller.kt` together, in one commit.
4. Update the same three hardcoded values (and this file's table) here and
   in `verify-pin.ps1`, then run `verify-pin.ps1` once to prove the pin
   against a live download before shipping.
5. Re-run the installer unit tests (they use in-memory fakes; no network).
6. Never edit only the hash or only the URL — a mismatched pair fails
   closed at install time by design (`UnpinnedChecksumException` /
   `ChecksumMismatchException`).

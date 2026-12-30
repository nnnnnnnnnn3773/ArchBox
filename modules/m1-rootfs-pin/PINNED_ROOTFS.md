# Pinned Arch Linux ARM aarch64 rootfs

Researched 2026-12-30. Staging only — nothing here is wired into `app/` yet.
The three constants below replace the `TODO-PIN.invalid` / empty / `-1`
placeholders in
`app/src/main/java/com/archbox/installer/RootfsInstaller.kt` (lines 32–39).

## Primary pin (chosen)

| Field | Value |
|---|---|
| Asset name | `archlinux-aarch64-pd-v4.34.2.tar.xz` |
| Download URL (`browser_download_url`) | `https://github.com/termux/proot-distro/releases/download/v4.34.2/archlinux-aarch64-pd-v4.34.2.tar.xz` |
| Size (bytes) | `163892644` (163.9 MB decimal / 156.3 MiB) |
| SHA-256 (lowercase hex) | `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81` |

### Exact source of the hash and size

- SHA-256: GitHub's release-asset digest for this asset, as shown on the
  asset listing `https://github.com/termux/proot-distro/releases/expanded_assets/v4.34.2`,
  which renders the same `sha256:<digest>` value the REST API returns in each
  asset's `digest` field. Verbatim excerpt for this asset:

  ```
  archlinux-aarch64-pd-v4.34.2.tar.xz
  sha256:dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81
  156 MB
  2025-12-21T23:45:22Z
  ```

  The direct API call was attempted first and is rate-limited from this
  network, quoted verbatim: `GET https://api.github.com/repos/termux/proot-distro/releases/latest`
  → `{"message":"API rate limit exceeded for 5.230.5.15. ..."` (HTTP 403).
  The `expanded_assets` listing above is the fallback source for the digest.
- Size: `HEAD` on the download URL (following the 302 to GitHub's asset CDN)
  returned `Content-Length: 163892644`.
- Live re-verification: `verify-pin.ps1` in this directory downloads the
  asset and compares `Get-FileHash -Algorithm SHA256` against the pin above.
  Run live on 2026-12-30: downloaded 163,892,644 bytes to `dl\`, printed
  `PASS: size and SHA-256 match the pin.` (exit 0), actual hash
  `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`.
  The downloaded copy was deleted after verification; the script
  re-downloads into `dl\` on each run (skipping the download only when a
  same-size file is already there).

### Why v4.34.2 and not "latest"

- `termux/proot-distro` latest release is `v5.12.0` (2026-12-21), but
  `releases/expanded_assets/v5.12.0` contains only the auto-generated
  "Source code (zip/tar.gz)" — no bootstrap `.tar.xz` assets. The same is
  true for `v4.35.0`, `v4.36.0`, `v4.37.0` and `v4.38.0` (all checked).
  v4.34.2 is the last asset-bearing release; v5 moved distribution images
  to OCI/Docker-style images instead of tarball bootstraps.
- The URL is versioned and immutable (never a `latest` redirect), which is
  what makes the pinned checksum meaningful — the installer fails closed on
  any mismatch.
- Format fit: `RootfsInstaller.extractTarXz` only handles XZ-compressed tar
  (`XZCompressorInputStream`). This asset is `.tar.xz`; both alternatives
  below are `.tar.gz` and would need extractor changes first.
- Provenance: proot-distro's own build script at this tag
  (`distro-build/archlinux.sh`, `dist_version="2025.09.01"`) builds it from
  the official `ArchLinuxARM-aarch64-latest.tar.gz`, removes the
  `linux-aarch64` kernel package (useless under proot), runs
  `pacman-key --init` / `--populate archlinuxarm`, `pacman -Syu`, and
  uncomments `DisableSandbox` in `pacman.conf` — i.e. a minimal,
  proot-oriented Arch Linux ARM userspace, not a bare-metal system image.

## Kotlin snippet (drop into RootfsInstaller.kt, replacing lines 32–39)

```kotlin
const val DEFAULT_ROOTFS_URL: String =
    "https://github.com/termux/proot-distro/releases/download/v4.34.2/archlinux-aarch64-pd-v4.34.2.tar.xz"

const val PINNED_ROOTFS_SHA256_HEX: String =
    "dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81"

const val PINNED_ROOTFS_SIZE_BYTES: Long = 163_892_644L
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

1. Pin the proot-distro v4.34.2 `.tar.xz` asset as primary: versioned, immutable, and the only candidate the installer's existing XZ extractor can consume unchanged.
2. Its proot-oriented build (kernel package removed, keyring populated, fully upgraded) minimises first-run provisioning work on the phone.
3. At 163,892,644 bytes it is the smallest download of the three, which matters on mobile data.
4. Keep ThothTerm's reproducible `.tar.gz` rootfs as the documented fallback, and switch only together with adding a gzip extractor path to the installer.
5. Do not pin the official ArchLinuxARM `latest.tar.gz`: unversioned, 829 MB, bare-metal-oriented, and its checksum cannot stay valid.

## Update procedure

1. Check for a newer asset-bearing proot-distro release:
   `https://github.com/termux/proot-distro/releases/expanded_assets/<tag>`
   (or the REST API `.../repos/termux/proot-distro/releases/latest` when not
   rate-limited). Note v4.35+ and all v5.x checked so far publish no
   bootstrap assets — if none appear, either stay on v4.34.2 or evaluate
   the ThothTerm fallback / a v5 OCI-image migration as a deliberate
   installer change, not a constant bump.
2. For the new asset, record `browser_download_url`, exact size
   (`HEAD` `Content-Length`), and the GitHub `digest` (`sha256:…`) — all
   three from the same release asset, never from a `latest` URL.
3. Update `DEFAULT_ROOTFS_URL`, `PINNED_ROOTFS_SHA256_HEX` and
   `PINNED_ROOTFS_SIZE_BYTES` in `RootfsInstaller.kt` together, in one commit.
4. Update the same three hardcoded values (and this file's table) here and
   in `verify-pin.ps1`, then run `verify-pin.ps1` once to prove the pin
   against a live download before shipping.
5. Re-run the installer unit tests (they use in-memory fakes; no network).
6. Never edit only the hash or only the URL — a mismatched pair fails
   closed at install time by design (`UnpinnedChecksumException` /
   `ChecksumMismatchException`).

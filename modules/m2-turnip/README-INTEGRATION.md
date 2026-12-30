# m2-turnip — integration contract

Staging sources for host Turnip selection + staging. Package
`com.archbox.desktop.turnip`. **No `.so` binaries in staging** — the
integrator supplies the driver builds (see §4).

| File | Contents |
|---|---|
| `src/main/java/com/archbox/desktop/turnip/TurnipDriverSelector.kt` | Pure `selectTurnip(gpuRenderer, socModel): TurnipChoice` + `parseAdrenoModel`. No Android APIs, no I/O. |
| `src/main/java/com/archbox/desktop/turnip/DriverStager.kt` | `DriverStager.stage(choice, source, filesDir)`: copies the chosen `.so` into `filesDir/turnip/`, verifies ELF64 AArch64, returns `StageResult` (`Success(StagedDriver)` / `Failure(reasonRu)`). Source seam: `fun interface DriverSource { fun open(name): InputStream? }`, plus `DriverSources.fromDirectory(...)`. |
| this file | Packaging, wiring and failure contract. |

These files are staging-only (no `build.gradle.kts` here). Integration
copies them into the app module under `com/archbox/desktop/turnip/`
(next to the already-integrated `com.archbox.desktop.DesktopHost`).
Both files are pure JVM (`java.io`/`java.nio` only), so they compile
into the app as-is and are unit-testable without Android. This module
was not compile-checked with Gradle at staging time — first integration
build is the check.

## 1. Two Turnips — host vs guest

| | Host Turnip (this module) | Guest Turnip (Arch rootfs Mesa) |
|---|---|---|
| Runs in | app process, loaded by `libwnwayland` via adrenotools (`vk_loader.c`) | guest processes inside the rootfs |
| Purpose | compositor imports guest dmabufs and blits them to the Android surface | guest apps render (labwc/weston, games) |
| Selected by | `driverPath` + `libraryName` → `DesktopHost` → `WaylandSession.Config` → `nativeStartWithSurface(...)` | default ICD discovery in the rootfs (§5) |
| File location | `filesDir/turnip/<libraryName>` (staged by `DriverStager`) | rootfs Mesa install, e.g. `/usr/lib/libvulkan_freedreno.so` behind `/usr/share/vulkan/icd.d/freedreno_icd.json` |

Neither `.so` substitutes for the other: the host build is an
Android (Bionic) binary for the app process; the guest build is a
glibc/Linux binary for guest processes. Copying either across breaks
loading. `DriverStager`'s ELF check (§3) rejects guest builds staged
host-side, but only by header — provenance is the integrator's job (§4.1).

## 2. Variant selection (`selectTurnip`)

Pure function of two strings. `gpuRenderer` wins (e.g. `GL_RENDERER` or
Vulkan `deviceName`, typically `"Adreno (TM) 750"`); `socModel` is
parsed only when the renderer contains no Adreno information at all.
Parsing (`parseAdrenoModel`) tolerates `"Adreno (TM) 750"`,
`"Adreno(TM)722"`, `"ADRENO750"`, `"Adreno-660"` — anything non-digit
between `Adreno` and the number, case-insensitive. SoC codenames
without the word "Adreno" (`"SM8650"`, `"Kalama"`, `Build.SOC_MODEL`
values in general) intentionally do **not** decode — no SoC table is
guessed here (TODO §9).

| Renderer | Kind | `driverFileName` = `libraryName` |
|---|---|---|
| `Adreno (TM) 710` / `720` / `722` | `A7XX` | `turnip_a7xx.so` |
| `Adreno (TM) 830`, `Adreno 835` (any 3-digit 8xx) | `A8XX` | `turnip_a8xx.so` |
| `Adreno (TM) 750`, `Adreno 650`, bare `Adreno` (no number) | `PLAIN_ADRENO` | `turnip_plain.so` |
| `Mali-G710 …`, PowerVR, `unknown`, `""`/`""` | `SOFTWARE_FALLBACK` | `""` (no driver) |

This mirrors CronyX `WaylandGameDriver.variantForRenderer` (read
read-only for this module): only 710/720/722 select the `a7xx` variant,
3-digit 8xx select `a8xx`, everything else Adreno selects plain. The
one deliberate difference: CronyX returns plain for unknown/non-Adreno
renderers because its caller is gated on `isAdrenoDevice`; here there
is no such gate, so unknown/Mali → `SOFTWARE_FALLBACK` with empty file
names (`driverPath = ""`, `libraryName = ""` downstream).

**Load-bearing quirk:** Adreno 750 (and 730/735/740/744…) maps to
`PLAIN_ADRENO`, not `A7XX` — that is CronyX's guest-side rule copied
verbatim. Host file names here are new (`turnip_a7xx.so` etc.), *not*
CronyX's guest names (`libvulkan_freedreno_wayland{,_a7xx,_a8xx}.so`
are Proton guest WSI builds; do not reuse them host-side without
proving they load in the app process). The integrator must package
host builds under these exact basenames, and the `turnip_plain.so`
build must actually support 750-class devices — verify on hardware.
If the packaged builds follow a different variant split, change the
three `TURNIP_FILE_*` constants in one place; `DriverStager` needs no
change.

## 3. Staging (`DriverStager.stage`)

```kotlin
val result: StageResult = DriverStager.stage(choice, source, filesDir)
when (result) {
    is StageResult.Success -> { /* .driver = StagedDriver(path, libraryName, file, sizeBytes) */ }
    is StageResult.Failure -> Log.w(TAG, "turnip: ${result.reasonRu}")
}
// Both halves, verbatim ("" / "" on failure — see §7):
DesktopHost(driverPath = result.driverPath, libraryName = result.libraryName)
```

Contract:

- **Destination:** `File(filesDir, "turnip")/<libraryName>`. The returned
  `StagedDriver.path` is the compositor `driverPath`: that directory's
  absolute path **with a trailing `/`** (forward slashes). The slash is
  load-bearing — `vk_loader.c` builds `"%stemp"` from `driverPath`,
  and adrenotools opens `customDriverDir + customDriverName` by string
  concatenation (`stat()` in `driver.cpp`). A slashless path loads
  nothing. `StagedDriver.file` is the staged file itself.
- **Source:** `DriverSource.open(driverFileName)` must return a stream
  at the first byte of the `.so` itself (already decompressed if the
  packaged form is `.xz`), or `null` if absent. Stager closes it.
- **Verification before use:** copied bytes must be `> 0` and an ELF64
  AArch64 image (magic, `ELFCLASS64`, sane `EI_DATA`, `e_machine == 183`).
  Text files, truncated copies and 32-bit/x86/guest builds are rejected
  with `StageFailure.NOT_ELF_AARCH64`.
- **Atomicity:** copy goes to a `.<libraryName>.part` sibling, is
  verified, then moved over the destination (atomic move where
  supported). Failures delete the temp file; a previously staged valid
  driver is never clobbered by a failed copy.
- **Reuse:** an already-staged file that still verifies is reused
  without reopening the source ("decompress on first use"). After a
  packaging update ships a new driver build under the same basename,
  call `stage(..., forceRestage = true)` once or delete
  `filesDir/turnip/` — otherwise the old staged file keeps being used.
- **Failures never throw** for ordinary problems (missing/empty source,
  bad ELF, I/O): they return `StageResult.Failure(StageFailure, reasonRu)`.
  `NO_DRIVER_REQUIRED` = choice was `SOFTWARE_FALLBACK` (don't stage).
  Name validation rejects path separators/traversal in both file names.
- **Threading:** blocking I/O under a lock; call off the main thread,
  *before* the first `DesktopHost` attach. Driver config is captured at
  attach time (`WaylandSession.attach`); restaging while a session runs
  has no effect until the session is ended and recreated.
- No logging inside the stager (pure JVM): the caller logs `reasonRu`.

`nativeLibraryDir` is **not** the integrator's concern here:
`WaylandSession` reads `activity.applicationInfo.nativeLibraryDir`
itself and passes it to native as the adrenotools hook dir. The
integrator supplies only `driverPath` + `libraryName`.

## 4. Where the `.so` files come from

### 4.1 Provenance requirements (any option)

The packaged file must be a **host-loadable Android arm64 Turnip
build**: built for `arm64-v8a` Android, exports `vkGetInstanceProcAddr`
(the compositor checks this and fails the device otherwise), and
depends only on Android system libraries available inside the
adrenotools namespace. Specifically it must **not** be:

- the guest rootfs Mesa `.so` (glibc/Linux build — wrong libc/linker
  for the app process), or
- a CronyX Proton guest build (`libvulkan_freedreno_wayland*.so`)
  copied host-side unproven — those target guest WSI presentation,
  not in-process adrenotools loading.

Variant split (`a7xx`/`a8xx`/`plain`) only earns its keep if the
integrator builds generation-patched Mesa variants. With a single
vanilla upstream build that supports all Adreno generations, packaging
the same bytes under three basenames (or simplifying the constants to
one file) is equivalent — but the plain build's device support must
then be verified per §2.

### 4.2 Recommended: APK assets, xz-compressed, decompress on first use

```
app/src/main/assets/turnip/turnip_a7xx.so.xz
app/src/main/assets/turnip/turnip_a8xx.so.xz
app/src/main/assets/turnip/turnip_plain.so.xz
```

Only the chosen variant is ever decompressed, and only on first use
(stager reuse, §3). The `DriverSource` wrapper is integrator code —
the app already depends on commons-compress + xz
(`app/build.gradle.kts`, `libs.commons.compress` / `libs.xz`), so no
new dependency is needed:

```kotlin
import org.apache.commons.compress.compressors.xz.XZInputStream

val source = DriverSource { name ->
    try {
        XZInputStream(context.assets.open("turnip/$name.xz"))
    } catch (e: java.io.FileNotFoundException) {
        null
    }
}
// then: DriverStager.stage(choice, source, context.filesDir)
```

Notes: `assets.open(...)` on a `.xz` entry returns raw packed bytes —
decompression must happen in the wrapper (stager verifies the
*decompressed* result, so a packed/garbage stream fails loudly as
`NOT_ELF_AARCH64`). Optionally add `"xz"` to `android.noCompress` so
AAPT stores the already-compressed entries instead of deflating them
again; `AssetManager` transparency is unaffected either way. This is
the same "compressed content in the APK, extracted to `filesDir` on
demand" shape Winlator uses for its contents, minus its tar/meta.json
machinery (deliberately not replicated: file names are compile-time
constants here, no `meta.json` discovery).

For a plain read-only directory instead of assets, use
`DriverSources.fromDirectory(dir)` (e.g. a downloaded driver folder
later) — same stager, no `.xz` wrapper.

### 4.3 Alternative: `jniLibs` — possible, not recommended

Dropping the `.so` files into `src/main/jniLibs/arm64-v8a/` also works
mechanically: the app already sets `packaging.jniLibs.useLegacyPackaging
= true` (`app/build.gradle.kts`), which is mandatory for a different
reason — libwnwayland/adrenotools needs its *hook* libs present as real
files in `nativeLibraryDir`. **Do not confuse the two:** hook libs must
live in `nativeLibraryDir`; the Turnip driver must live in an
app-writable internal dir (`filesDir/turnip/` per `driver.h`:
custom driver dir must not be sdcard/storage, permission-denied).

A Turnip in `jniLibs` would be extracted to `nativeLibraryDir/`
alongside the hooks, and could be staged from there via
`DriverSources.fromDirectory(File(context.applicationInfo.nativeLibraryDir))`
(still copying into `filesDir/turnip/`), or passed directly as
`driverPath = nativeLibraryDir + "/"` bypassing the stager. Not
recommended because: every jniLib ends up extracted on every install
(all three variants, uncompressed in the APK under legacy packaging —
APK size and install time for bytes most devices never load); AGP
packaging transforms (stripping etc.) apply outside our control; and
the driver's lifetime becomes the installer's, with no first-use
verification step. Assets+xz keeps exactly one decompressed variant
on disk, under our control, verified before use.

### 4.4 Not adopted: Winlator-style downloadable driver packs

Winlator/CronyX host drivers arrive as `.zip`/`.tzst` packs with
`meta.json` (`libraryName` parsed at runtime by `AdrenotoolsManager`).
Not replicated: no network/download code, no meta.json parsing — names
are the constants in §2. If downloadable packs are wanted later,
`DriverSources.fromDirectory` is the seam (download+unpack in the
integrator, stage from the unpacked dir); the selector/stager
contracts stay unchanged.

## 5. Guest-side Mesa: no host action

The Arch rootfs ships Mesa; guest Vulkan uses the default ICD
discovery, i.e. `/usr/share/vulkan/icd.d/freedreno_icd.json` →
the rootfs's own `libvulkan_freedreno.so`. `selectTurnip`/`DriverStager`
change **nothing** in the guest environment. In particular:

- Do **not** set guest `VK_ICD_FILENAMES`/`VK_DRIVER_FILES` to the
  staged host file (`filesDir/turnip/...`): that is an Android build
  the guest loader cannot load, and host paths must not be
  rootfs-prefixed or leaked into guest env generally.
- Do not copy the host `.so` into the rootfs (or vice versa).
- CronyX's guest-side variant machinery (`WaylandGameDriver` env +
  `WineWaylandSupport.writeManifests`) exists because Proton bundles
  several guest builds; Arch Mesa needs no equivalent here. If a
  rootfs build lacks the freedreno ICD, guests fall back to llvmpipe
  (software) — host Turnip staging does not fix guest rendering, it
  only fixes compositor dmabuf import. Distinguish the two when
  debugging a black/slow screen (guest logs vs §7 warnings).

## 6. Wiring sketch (host)

```kotlin
// Before DesktopHost is composed (driver config is captured at attach):
// 1. gpuRenderer: GL_RENDERER / Vulkan deviceName probe on the host,
//    e.g. from a throwaway EGL context. (Native vkp_gpu_name() exists
//    only after the compositor's own device is up — too late to pick
//    the driver.) No probe helper is provided by this module.
// 2. socModel: if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
//    (values like "SM8650" contain no "Adreno" and land in fallback —
//    acceptable, renderer string above is the real source).
val choice = selectTurnip(gpuRenderer, socModel)
// 3. Off the main thread, once:
val staged = withContext(Dispatchers.IO) { DriverStager.stage(choice, source, filesDir) }
if (staged is StageResult.Failure) Log.w(TAG, "turnip staging: ${staged.reasonRu}")
else if (choice.kind == TurnipChoice.Kind.SOFTWARE_FALLBACK) Log.w(TAG, "turnip: ${choice.notesRu}")
// 4. Hand the pair to the host ("" / "" unless Success):
DesktopHost(driverPath = staged.driverPath, libraryName = staged.libraryName)
```

Keep the `StageResult` in remembered state; do not restage on every
recomposition (stager reuse makes it cheap, but `DesktopHost` params
are attach-time values anyway).

## 7. Fallback when staging fails (or no driver applies)

Pass `driverPath = ""`, `libraryName = ""` — `StageResult` already
yields exactly that pair on failure, and `DesktopHost` defaults to it.
This is a deliberate degradation, not an error path:

- Native side (`vk_loader_open`) only tries adrenotools when
  driver path, library name *and* native lib dir are all present;
  otherwise it `dlopen`s the system `libvulkan.so` and logs (tag
  `WNWayland`, also `filesDir/wayland-logs`):
  `no adrenotools driver -> system libvulkan handle=… (dmabuf import likely unsupported)`.
- The system Adreno driver lacks the dmabuf format-modifier support
  the compositor needs (`VK_EXT_image_drm_format_modifier`; see
  `vk_present.h`), so **GPU/dmabuf clients (guest compositor GPU
  rendering, Vulkan games) will likely show a black screen**, while
  `wl_shm` software clients can still copy-present — a visible desktop
  does not prove dmabuf import works.
- The host **must** log the failure: `Log.w` with
  `StageResult.Failure.reasonRu` (or `choice.notesRu` for
  `SOFTWARE_FALLBACK`, which is not a staging failure). Without that
  line, "black screen" bug reports are indistinguishable from guest
  or rootfs failures.
- Retry is safe: failed copies leave no `.part` and never clobber a
  previously valid staged driver; fix the packaging/source and stage
  again (next session picks it up — ended + recreated session, §3).

## 8. Suggested unit tests (integrator; none delivered in staging)

Selector, pure table cases from §2/KDoc, including:
`"Adreno (TM) 750"`→plain, `"Adreno(TM)722"`→a7xx,
`"ADRENO830"`→a8xx, `""`+`"Adreno (TM) 710"`→a7xx,
`""`+`"SM8650"`→fallback, `"Mali-G710 MC10"`→fallback,
`"Adreno"`→plain, `parseAdrenoModel` shapes.

Stager, with fake `DriverSource` + temp `filesDir` (fabricate a
minimal 20-byte ELF64-AArch64 header + padding — passes the stager's
header check; it is **not** a loadable `.so`, so tests must not claim
dlopen-ability):
missing source→`SOURCE_MISSING` and `""`/`""`; empty stream→
`SOURCE_EMPTY`; text bytes→`NOT_ELF_AARCH64`; ELF64 header with
`e_machine=62`→`NOT_ELF_AARCH64`; valid header→`Success`, `path` ends
with `/`, file at `filesDir/turnip/<libraryName>` with matching size;
second `stage` reuses without reopening source; `forceRestage`
reopens; fallback choice→`NO_DRIVER_REQUIRED`; hand-built choice with
`driverFileName="../evil.so"`→`INVALID_NAME`.

## 9. Limitations / integrator TODO

- **Renderer probe before Vulkan is up** is integrator work (§6);
  no Android probe helper is included (staging stays Android-free).
- **SoC codename mapping** (`SM8650` → Adreno 750, …) is not included;
  extend `selectTurnip` if devices without a usable renderer string
  must be classified from `Build.SOC_MODEL`.
- **Variant builds must match the §2 contract on real hardware** —
  especially `turnip_plain.so` on 750-class devices and
  `turnip_a7xx.so` on 710/720/722 (§4.1 provenance).
- **Driver update invalidation:** packaged build changes under the
  same basename need `forceRestage = true` once (or deleting
  `filesDir/turnip/`); consider tying this to `versionCode`.
- xz decompression lives in the integrator's `DriverSource` wrapper
  (§4.2), not in the stager.

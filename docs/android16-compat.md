# M2 Compat Audit — 16 KB pages, targetSdk 34 on Android 16, upgrade to 35

Read-only audit. No code in `app/` modified, no Gradle run, nothing on `D:\` modified.
Device context (given by main session, not re-verified here): connected vivo V2352A,
Android 16 (API 36), Snapdragon SM8635, kernel 6.1.145, `PAGE_SIZE 4096`.
Integrated tree audited: `E:\linux arm\app\build.gradle.kts`,
`E:\linux arm\app\src\main\AndroidManifest.xml`, `E:\linux arm\app\src\main\cpp\CMakeLists.txt`
(+ `waylandcomp` / `adrenotools` CMake), `E:\linux arm\gradle\libs.versions.toml`,
`E:\linux arm\gradle\wrapper\gradle-wrapper.properties` (Gradle 8.10.2 already),
`E:\linux arm\modules\gradle-scaffold\README-INTEGRATION.md`, and the existing build
outputs under `E:\linux arm\app\build` (APK zip inventory + stripped `.so` ELF headers).
Python 3.15.2 was available; ELF program headers were parsed read-only (see §1.2).

## 0. Verdict in one paragraph

On the current 4 KB device the present APK is fine for page-size purposes, and staying at
`targetSdk 34` shields the app from most Android 15/16 target-gated behaviour changes.
The 16 KB story is **not** "our libs already done": the two vendored CronyX prebuilts are
verified 16384-aligned, and 4 of our own libs carry the link flag, but `libwnwayland.so`,
the four adrenotools hook libs and the `archbox` stub in the current APK are still
4096-aligned — those must be fixed before any target-35 / 16 KB-device claim. Separately,
the vendored libs and `libc++_shared.so` that `libwnwayland.so`/the hooks need are not in
the current APK at all (ancillary finding, §1.4). The target-35 upgrade is blocked only by
AGP 8.1.1, not by Gradle (8.10.2 already) — but the FGS type decision (`dataSync` quota vs
`specialUse`) must be made *before* the bump, and the scaffold's Kotlin/Compose downgrade
should be treated as the fallback option, not the default (§3).

## 0.1 Severity table

Severity = impact if unaddressed. "Now" = current device/build (Android 16 OS, 4 KB,
target 34). "At 35" = after a naive targetSdk 35 bump with no other changes.

| ID | Finding | Now | At 35 / future 16 KB | Evidence |
|----|---------|-----|----------------------|----------|
| S1 | `libwnwayland.so`, `libhook_impl.so`, `libmain_hook.so`, `libfile_redirect_hook.so`, `libgsl_alloc_hook.so`, `libarchbox.so` are 4096-aligned (no `max-page-size` flag) | None (4 KB device) | **High** — will not load / fails 16 KB requirement on 16 KB devices; blocks Play 16 KB compliance for target 35+ | §1.3 table; `cpp/CMakeLists.txt:20`, `waylandcomp/CMakeLists.txt:5`, `adrenotools/src/hook/CMakeLists.txt:1-27` |
| S2 | Vendored `libwayland-server.so` + `libffi.so` | Pass | Pass (source files) | §1.2 — all LOAD `p_align = 16384` |
| S3 | Vendored libs + `libc++_shared.so` absent from current APK despite `DT_NEEDED`; POST_BUILD copy lands where AGP does not package it | **High (inferred, verify on device)** — fresh install expected `UnsatisfiedLinkError` when loading wnwayland/hooks | High | §1.4; APK zip listing; `waylandcomp/CMakeLists.txt:71-79`, `cpp/CMakeLists.txt:7-14` |
| S4 | `dataSync` FGS 6 h/24 h quota + `onTimeout` (Android 15, target 35+) | Not enforced at target 34 | **High if staying `dataSync`** — guest host process loses FGS protection after quota; unhandled `onTimeout` = crash | §2.1; `GuestForegroundService.kt:40-42` already notes this |
| S5 | Latent FGS type mismatch: service defaults to `specialUse` on API 34+, manifest declares only `dataSync`; only `GuestServiceController`'s explicit extra saves it | **Medium** — direct `GuestForegroundService.start()` on API 34+ would throw `InvalidForegroundServiceTypeException` | Medium | `GuestForegroundService.kt:90-94,188-195`; `AndroidManifest.xml:6,32`; `GuestServiceController.kt:40-52,117-122` |
| S6 | Guest exec is `execve(<filesDir>/archroot/lib/ld-linux-aarch64.so.1, …)` — W^X/SELinux `execute_no_trans` on `app_data_file` is denied for target ≥ 29 | **High inherent, Low incremental** — already true at target 34; works today only by debuggable-domain/OEM variance (unverified here) | Unchanged by 34→35 | `loader/loader.c:278,363`; `pty_guest.c:206` |
| S7 | `POST_NOTIFICATIONS` declared but no runtime request found in `app/src/main` (brief said "already" — not corroborated) | Low — FGS runs, notification hidden until granted | Low (unchanged) | `AndroidManifest.xml:7`; grep: no `POST_NOTIFICATIONS` request site |
| S8 | Exact alarms | Info — no `AlarmManager`/`setExact` usage found | Info | §2.4 |
| S9 | Edge-to-edge enforcement (target 35+) | Low — already `enableEdgeToEdge()` + `Scaffold` insets | Low | `MainActivity.kt:20`; `ArchBoxApp.kt:114-141` |
| S10 | Guest rootfs ELF alignment on a future 16 KB kernel unknown (Arch ELFs are not APK libs) | None now | Medium-unknown — cannot claim 16 KB support until sampled/tested | §1.5 |
| S11 | Scaffold option downgrades Kotlin 2.2.21→2.0.21, BOM 2025.02→2024.10.01 | — | Medium build risk (Kotlin metadata compat), Low UI-API risk | §3.2–3.3 |
| S12 | AGP 8.1.1 caps `compileSdk` at 34 | Medium (blocks upgrade only) | — | `gradle/libs.versions.toml:2`; scaffold README:33,41 |

## 1. 16 KB page size

### 1.1 Current device: fine

The vivo is 4 KB (`PAGE_SIZE 4096`, given). 4096-aligned and 16384-aligned ELFs both load
on a 4 KB kernel, so nothing in this section affects today's device. Everything below is
about future 16 KB devices and about target-35+ submissions: per Android's 16 KB guide,
apps targeting Android 15 (API 35)+ with native code must ship 16 KB-aligned `.so`s
(Google Play 16 KB requirement for target-35+ submissions), and a 4096-aligned LOAD segment
fails to load on a 16 KB kernel. With `targetSdk 34` the Play 16 KB requirement does not
apply, but that is a reason to sequence the fixes before the bump, not a reason to skip them.

### 1.2 Vendored prebuilts: VERIFIED PASS (not "unknown")

Method (read-only, reproducible by main session): Python `struct` parse of ELF64 program
headers, `p_type == PT_LOAD (1)`, field `p_align`. Files:
`E:\linux arm\app\src\main\cpp\waylandcomp\prebuilt\lib\libffi.so` and
`\libwayland-server.so`.

| Library | LOAD `p_align` values | Verdict |
|---------|----------------------|---------|
| `libffi.so` | 16384, 16384, 16384, 16384 | PASS |
| `libwayland-server.so` | 16384, 16384, 16384, 16384 | PASS |

Congruence also spot-checked: e.g. wayland-server LOAD2 `p_offset=33620, p_vaddr=50004`
(both ≡ 852 mod 16384). These two files need **no** relinking — provided they actually get
packaged (see S3/§1.4; alignment of a file that is not in the APK protects nothing).

### 1.3 Our own libs: premise corrected — only 4 of 9 targets carry the flag

The brief said "our libs already link `max-page-size=16384`". Verified against
`E:\linux arm\app\src\main\cpp\CMakeLists.txt`: the flag is present only on
`archpty` (:29), `archloader` (:36), `archshim` (:42), `archaudio` (:48). It is absent on:

- `archbox` stub — `cpp/CMakeLists.txt:20`, no `target_link_options`.
- `wnwayland` — `waylandcomp/CMakeLists.txt:5-79`, no `target_link_options` at all.
- `adrenotools` and its hooks — `adrenotools/CMakeLists.txt:17,26` (only `-Wl,-s,--exclude-libs,…`)
  and `adrenotools/src/hook/CMakeLists.txt:1-27` (only `-z global` on the three hook wrappers;
  `hook_impl` has none). `linkernsbypass` is STATIC and folds into those, so fixing the
  shared-lib targets covers it.

Empirical confirmation from the **existing** build outputs (no Gradle run by me):
`E:\linux arm\app\build\intermediates\stripped_native_libs\debug\out\lib\arm64-v8a\*.so`,
same ELF parse:

| Library | LOAD `p_align` | Flag in CMake? | Verdict |
|---------|---------------|----------------|---------|
| `libarchpty.so` | 16384 ×3 | yes (:29) | PASS |
| `libarchloader.so` | 16384 ×3 | yes (:36) | PASS |
| `libarchshim.so` | 16384 ×3 | yes (:42) | PASS |
| `libarchaudio.so` | 16384 ×3 | yes (:48) | PASS |
| `libandroidx.graphics.path.so` | 16384 ×3 | upstream AAR | PASS |
| `libarchbox.so` | 4096 ×2 | no | **FAIL** |
| `libwnwayland.so` | 4096 ×3 | no | **FAIL** |
| `libhook_impl.so` | 4096 ×3 | no | **FAIL** |
| `libmain_hook.so` | 4096 ×2 | no | **FAIL** |
| `libfile_redirect_hook.so` | 4096 ×2 | no | **FAIL** |
| `libgsl_alloc_hook.so` | 4096 ×2 | no | **FAIL** |

Notes: (a) NDK 27's default alignment is 4 KB (16 KB became the NDK default in r28), which is
exactly why the un-flagged targets come out 4096 — this is expected, not a linker bug.
(b) The existing flag is only `-z,max-page-size=16384` (no `common-page-size`); empirically
sufficient for the 4 flagged libs. Adding `common-page-size=16384` during the fix is harmless
belt-and-braces on NDK 27. (c) `libadrenotools.so` does not appear as a separate `.so`
(hook/wnwayland link it statically in this build) — re-check after any packaging change.

### 1.4 Ancillary packaging gap (observed during this audit, needs device confirmation)

The current `app\build\outputs\apk\debug\app-debug.apk` zip inventory contains 11 `.so`
entries — the 10 in the §1.3 table plus none else. **Absent:** `libwayland-server.so`,
`libffi.so`, `libc++_shared.so`. Yet parsed `DT_NEEDED` shows: `libwnwayland.so` needs
`libwayland-server.so` + `libc++_shared.so`; all four hook libs need `libc++_shared.so`;
vendored `libwayland-server.so` needs `libffi.so`. The copies intended to fix this
(`waylandcomp/CMakeLists.txt:71-79` POST_BUILD copy, `cpp/CMakeLists.txt:7-14` libc++
// pre-copy) target `${CMAKE_LIBRARY_OUTPUT_DIRECTORY}`, which AGP's external-native-build
packaging evidently does not pick up (the `cxx\…\obj\arm64-v8a\` dir likewise contains no
copied prebuilts). Inference: `System.loadLibrary("wnwayland")` / hook loading on a fresh
install should fail with `UnsatisfiedLinkError` unless something else supplies these.
**Action for main session (device, read-only):** `adb shell run-as com.archbox.app ls -l $MP` /
check `nativeLibraryDir` contents and actually load the Wayland compositor once.
Fix direction (main session's call): package via `app/src/main/jniLibs/arm64-v8a/` (simplest,
and the §1.2 alignment then carries into the APK) or correct the CMake output plumbing —
then re-audit `libc++_shared.so` alignment: the NDK 27 copy is expected 4 KB-aligned, so
either relink it with the flag, take it from a 16 KB-aligned source, or move to NDK r28
(not currently installed; only 27.0.12077973 / 27.2.12479018 are under the SDK `ndk\` dir).

### 1.5 Guest binaries and hardcoded page size

- No hardcoded `PAGE_SIZE`/`4096`-as-page-size in `cpp/loader` or the terminal JNI
  (grep: only `TermSession.kt:383 READ_BUFFER_BYTES = 4096`, unrelated). Good.
- The Arch rootfs ELFs (guest `ld-linux`, `/bin/bash`, guest `.so`s) are loaded by the guest
  dynamic linker on the host kernel. Their LOAD alignment is **UNVERIFIED** here (rootfs is
  data on device, not in this tree). On a 16 KB kernel, 4 KB-aligned guest ELFs are expected
  to fail `mmap` in the guest loader regardless of how aligned the APK libs are.
  Main-session check on a 16 KB device/emulator or against the rootfs contents:
  sample `<rootfs>/lib/ld-linux-aarch64.so.1` and `<rootfs>/bin/bash` `p_align` with the §1.2
  script. Do not claim 16 KB support until this passes.

### 1.6 Re-verification commands for main session

```powershell
# ELF p_align audit (run on stripped_native_libs\...\arm64-v8a\*.so and on prebuilt\lib\*.so)
python -c "import struct,glob,os
def a(p):
 d=open(p,'rb').read(); e='<' if d[5]==1 else '>'
 h=struct.unpack_from(e+'Q',d,0x20)[0]; s=struct.unpack_from(e+'H',d,0x36)[0]; n=struct.unpack_from(e+'H',d,0x38)[0]
 return [struct.unpack_from(e+'IIQQQQQQ',d,h+i*s)[7] for i in range(n) if struct.unpack_from(e+'IIQQQQQQ',d,h+i*s)[0]==1]
for p in sorted(glob.glob(r'E:\linux arm\app\build\intermediates\stripped_native_libs\debug\out\lib\arm64-v8a\*.so')): print(os.path.basename(p), a(p))"
# Equivalent with NDK LLVM tools / zip alignment (build-tools 35):
llvm-readelf -Wl <lib>.so            # every LOAD must show align 2**14
zipalign -c -P 16 -v 4 app-debug.apk # must end "Verification successful" for Play-bound builds
```
(`useLegacyPackaging = true` in `app/build.gradle.kts:65` means libs are extracted to
`nativeLibraryDir` at install, so ELF `p_align` is the operative check for sideloading;
zipalign matters for bundle/Play distribution.)

## 2. targetSdk 34 running on Android 16 (API 36 OS)

Governing principle: almost all Android 15/16 behaviour changes are **gated on
`targetSdk`**, not on the OS version. Staying at 34 therefore opts out of the target-35
changes below; the risks marked "now" are ones already live at 34 (or not target-gated).
Only items relevant to guest exec / the loader / the foreground service are listed.

### 2.1 `dataSync` FGS quota (Android 15, target 35+) — not live now, High at upgrade (S4)

For apps targeting API 35+, all of an app's `dataSync` services share 6 hours per 24 h
(rolling; timer resets when the user brings the app to the foreground). At the limit the
system calls the new `Service.onTimeout(startId, fgsType)`; the service must `stopSelf()`
within a few seconds or the system crashes it (`RemoteServiceException … did not stop within
its timeout`); further `dataSync` starts then throw `ForegroundServiceStartNotAllowedException`.
For ArchBox this is existential in slow motion: the FGS exists to pin the host process so the
guest survives (`GuestForegroundService.kt:16-20`); after 6 h away from foreground the pin
is withdrawn and the guest is exposed to cached-process/phantom killing.
Mitigations (pick one, §3 step 1): **(a)** switch fully to `specialUse` — no quota, but needs
`FOREGROUND_SERVICE_SPECIAL_USE` + `android:foregroundServiceType="specialUse"` +
`PROPERTY_SPECIAL_USE_FGS_SUBTYPE` in the manifest, the controller/resolver sending
`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, and (for Play) a subtype declaration justifying a
long-running Linux session; **(b)** stay `dataSync`, implement `onTimeout` → graceful
guest-preserving shutdown, and accept the 6 h ceiling. Sideloaded builds favour (a);
Play-bound builds must weigh declaration friction. Test hook (docs): shorten the budget with
`adb shell device_config put activity_manager data_sync_fgs_timeout_duration 60000` and/or
`adb shell am compat enable FGS_INTRODUCE_TIME_LIMITS com.archbox.app` to rehearse pre-bump.

### 2.2 Latent FGS type mismatch (live now at target 34) (S5)

Manifest declares only `dataSync` (`AndroidManifest.xml:6,32`). `GuestForegroundService`
defaults to `specialUse` on API 34+ (`…kt:90-94`), so its own companion `start()` (:188-195,
no type extra) would request an undeclared type and throw on API 34+. The integrated
`GuestServiceController` already works around this by forcing
`EXTRA_FGS_TYPE = FOREGROUND_SERVICE_TYPE_DATA_SYNC` (:117-122, documented :39-52).
This is correct but fragile: any future direct `GuestForegroundService.start()` call site
reintroduces the crash. Whichever type §3 chooses, make resolver default, controller extra,
manifest `foregroundServiceType` and permission all say the same thing, and delete the
"switching point" ambiguity in `GuestForegroundService.kt:29-42`.

### 2.3 Background FGS starts (Android 12+, target 31+) — live now, unchanged at 35

`startForegroundService()` from background throws
`ForegroundServiceStartNotAllowedException`. Already handled: controller catches
`IllegalStateException` → `StartResult.Blocked` (`GuestServiceController.kt:54-66,135-139`).
Keep the rule "start the FGS only from a foreground UI path"; a background provisioning/
receiver path will return `Blocked` and leave the guest at cached importance. Related
target-35 additions are **not applicable**: no `BOOT_COMPLETED` receiver exists in the app
(grep: none), and no `SYSTEM_ALERT_WINDOW` permission (whose "visible overlay" exemption
Android 15 narrows) is declared.

### 2.4 Exact alarms (target 33+, denied by default) — N/A today (S8)

`SCHEDULE_EXACT_ALARM` is denied by default for fresh installs targeting 33+; `setExact*`
without it (or battery-exemption) throws `SecurityException`. Grep of `app/src/main` finds
no `AlarmManager`/`setExact` usage at all, so nothing breaks. If a future watchdog/resume
feature wants exact timing: declare `SCHEDULE_EXACT_ALARM`, check
`canScheduleExactAlarms()`, deep-link `ACTION_REQUEST_SCHEDULE_EXACT_ALARM`; do **not** reach
for `USE_EXACT_ALARM` (alarm-clock/calendar-only, Play-restricted). Prefer inexact alarms /
WorkManager for anything that is not truly user-facing-precise.

### 2.5 `POST_NOTIFICATIONS` (Android 13+, target 33+) — declared, runtime request not found (S7)

Manifest declares it (`AndroidManifest.xml:7`). Grep finds **no** runtime request for it in
`app/src/main` (the only `requestPermissions` is `RECORD_AUDIO` in
`com/archbox/audio/AudioBridge.kt:214`, whose permission is not even in the manifest — a
documented phase-2 helper). Consequence on Android 13+: if never requested, notifications
are off by default; the FGS still runs but its notification is not shown (user cannot see/
stop the session from the shade; the service itself is unaffected). The brief's "runtime
already" is not corroborated by the tree — main session should double-check for a request
injected via a module not under `app/src/main/java` search path, else add a first-foreground
request alongside session start. Unchanged by 34→35.

### 2.6 Edge-to-edge (enforced target 35+) — Low (S9)

At target 35 on Android 15+ the system draws edge-to-edge by default; content that does not
apply insets can be obscured. Already mitigated by construction: `enableEdgeToEdge()` in
`MainActivity.kt:20`, Material3 `Scaffold` consuming `innerPadding`, and
`navigationBarsPadding()` on the bottom bar (`ArchBoxApp.kt:114-141`). Residual checks at
upgrade time: terminal/desktop slots that intentionally fill the screen (verify IME/keyboard
insets for the terminal text field and that desktop surface controls are not under the
gesture bar). Do not plan on `windowOptOutEdgeToEdgeEnforcement`: available at 35, deprecated
and disabled for target 36 on Android 16 — fixing insets now is the durable path, and the
codebase is already most of the way there.

### 2.7 Photo picker / scoped storage — N/A

No media permissions, no image picking, no shared-storage access in the audited tree;
installer/rootfs live in app-private `filesDir` (`RootfsInstaller.kt`, `MainActivityHost.kt:148`).
Android 14's partial-media-access (`READ_MEDIA_VISUAL_USER_SELECTED`) and the photo-picker
guidance only become relevant if a media feature is added. Legacy `READ/WRITE_EXTERNAL_STORAGE`
already capped (`maxSdkVersion 32/28`, manifest :8-11); no `MANAGE_EXTERNAL_STORAGE` (the
scaffold carried it — the integrated manifest correctly does not).

### 2.8 Exec from `filesDir` / W^X hardening — already live at 34, unchanged at 35 (S6)

Since Android 10 (target ≥ 29) SELinux denies `execute_no_trans` on `app_data_file`:
`execve()` on anything the app wrote into its own data dir is a W^X violation
(`neverallow … app_data_file … execute_no_trans`, exemptions only for target ≤ 28 domains).
`dlopen`/`mmap(PROT_EXEC)` (`execute`) remains allowed; `execve` of files in `nativeLibraryDir`
(`apk_data_file`, e.g. APK-shipped binaries with `extractNativeLibs`) remains allowed.
Our loader does exactly the denied thing: `execve(ld_path)` where
`ld_path = <filesDir>/archroot/lib/ld-linux-aarch64.so.1` (`loader/loader.c:278,363`, same
pattern `pty_guest.c:206`); there is no Java `ProcessBuilder`/`Runtime.exec` anywhere in
`app/src/main` (grep: none), so JNI native exec is the only path. That this works on the vivo
today (per main session) presumably relies on the debuggable build's domain and/or OEM
policy variance — **unverified by this read-only audit** and not guaranteed for a release
(non-debuggable) build or a stricter OEM/Android-16 SELinux policy. The 34→35 bump does not
change this gate (threshold is 29), so it is not a reason to fear/delay the bump; it is a
standing High inherent risk to be retired separately. Candidate mitigations to evaluate
on-device (none verified here): (i) exec a copy of the guest interpreter shipped in the APK
(`nativeLibraryDir`, `apk_data_file`) while `--library-path` still points at the rootfs glibc
— the interpreter inode is then executable, and guest DSOs are only `mmap`ed (`execute`
allowed); (ii) load guest `ld.so` via `dlopen` from `filesDir` (allowed) and enter it
in-process — large redesign, conflicts with the fork/exec + seccomp-trap model
(`loader.c:360-363`); (iii) accept and document the debuggable/sideload-only constraint.
Also note Play policy independently prohibits executing downloaded code — relevant only if
Play distribution is ever intended.

## 3. Upgrade path: compile/target 35

### 3.1 Why, and what already matches

AGP 8.1.1 (`gradle/libs.versions.toml:2`) officially caps at `compileSdk 34`; the scaffold
README (:33-41) correctly states 8.7.x is the first line officially supporting SDK 35.
Everything else already aligns: Gradle wrapper is 8.10.2 (AGP 8.7.3 needs ≥ 8.9) —
`gradle/wrapper/gradle-wrapper.properties:4`; JDK 17 (`app/build.gradle.kts:40-46`); NDK pin
27.0.12077973 and CMake 3.22.1 already match the scaffold (`app/build.gradle.kts:52-70`);
build-tools 35.0.0 is installed per scaffold README:102-105. `android.useAndroidX` /
`nonTransitiveRClass` already set (`gradle.properties:5-7`). Note the integrated
`gradle.properties` lacks the scaffold's `android.overridePathCheck=true` (space-in-path) —
integrated builds evidently work without it; do not churn it as part of this upgrade.

### 3.2 Scaffold-proposed matrix vs integrated matrix

| Component | Integrated today | Scaffold proposes | Delta risk |
|-----------|-----------------|-------------------|------------|
| AGP | 8.1.1 | 8.7.3 | Required for compileSdk 35 |
| Gradle | 8.10.2 | 8.10.2 | none |
| Kotlin (+ compose plugin) | 2.2.21 | 2.0.21 | **Downgrade** — §3.3 |
| Compose BOM | 2025.02.00 | 2024.10.01 | **Downgrade** — §3.3 |
| activity-compose | 1.9.2 | 1.9.3 | trivial |
| core-ktx | 1.13.1 | 1.13.1 | none |
| commons-compress | 1.21 | 1.27.1 | same `TarArchiveInputStream` API (README:38); retest installer |
| lifecycle / coroutines / xz | 2.8.4 / 1.10.2 / 1.7 (catalog) | — (absent in scaffold) | **Keep integrated entries** — host uses `collectAsStateWithLifecycle` (`MainActivityHost.kt:88-90`), installer uses xz |
| compile/target SDK | 34 / 34 | 35 / 35 (+ buildTools 35.0.0) | §2 items |
| NDK / CMake / minSdk | 27.0.12077973 / 3.22.1 / 26 | same | none |

### 3.3 Downgrade risk assessment (Kotlin 2.2.21→2.0.21, BOM 2025.02→2024.10.01)

- **Compose APIs: Low risk.** The shell's full Compose import surface was enumerated
  (117 distinct imports across `app/src/main/java`): `Scaffold`, `AnimatedContent`,
  `navigationBarsPadding`, `rememberTextMeasurer`, `BasicTextField`, `Slider`/`SliderDefaults`,
  icons, `collectAsState`, `AndroidView`, semantics — all present well before BOM 2024.10.01
  (Compose UI 1.7.5 / Material3 1.3.0). No post-1.7 APIs (no `ModalBottomSheet`,
  pull-to-refresh, `TopAppBar` variants, etc.) are used, so the BOM downgrade should compile
  clean. Expect possible minor visual deltas (Material3 1.3.1→1.3.0 fixes) in sliders/nav —
  eyeball Start/Settings/Desktop screens after the bump.
- **Kotlin language: Low risk.** Grep found no Kotlin 2.1/2.2-only constructs (no guard
  `when`, context parameters, `data object`); `Map.entries` usages are the long-standing
  stdlib property. The compose compiler plugin (`org.jetbrains.kotlin.plugin.compose`,
  already aliased in `app/build.gradle.kts:4`) exists since Kotlin 2.0, so 2.0.21 satisfies
  the build file as-is.
- **Library metadata compat: Medium risk (the real one).** If any integrated dependency was
  compiled with Kotlin 2.2 metadata (candidates: kotlinx-coroutines 1.10.2), Kotlin 2.0.21
  will reject it ("binary version of its metadata is 2.2.0, expected 2.0.0"). This only
  surfaces at build time; it is the main reason to try Option B first (§3.4) or to be ready
  to pin coroutines/lifecycle to 2.0-metadata builds if Option A is used.
- **AGP 8.1.1→8.7.3 itself: Low.** `packaging.jniLibs.useLegacyPackaging` still supported,
  `kotlinOptions` DSL still accepted (deprecation warnings only), no `BuildConfig` usage in
  `app/src/main` (one comment mention), namespace already in Gradle. Lint will gain new
  SDK-35 checks (e.g. FGS type, edge-to-edge) — treat lint output as the checklist's friend.

### 3.4 Ordered upgrade checklist (for main session; nothing here was executed)

Two version options, tried in this order inside one isolated change-set:

- **Option B (try first): keep Kotlin 2.2.21 + BOM 2025.02.00**, bump only AGP to a
  SDK-35-supporting line paired with its minimum Gradle (e.g. AGP 8.11.x → Gradle 8.11+,
  or 8.13.x → Gradle 8.13), `compileSdk/targetSdk 35`, `buildToolsVersion 35.0.0`.
  Avoids all downgrade/metadata risk; costs a wrapper bump and possible KGP/AGP pairing
  warnings (the scaffold agent's caution — README:34 — was about CronyX's mismatched pair,
  and integrated Kotlin 2.2.21 + a current AGP is the coherent modern pairing).
- **Option A (scaffold-prescribed fallback): AGP 8.7.3 + Kotlin 2.0.21 + BOM 2024.10.01**
  exactly as `modules/gradle-scaffold/gradle/libs.versions.toml`, keeping integrated-only
  catalog entries (`lifecycle`, `coroutines`, `xz`, junit) and pins (NDK 27, CMake 3.22.1,
  `useLegacyPackaging`). Use if Option B's AGP/KGP pairing fights back.

Steps:

1. **Decide FGS type first** (§2.1/§2.2): `specialUse` (manifest permission+type+subtype
   property, controller/resolver → `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, drop the
   `DATA_SYNC` extra-forcing) **or** `dataSync` + implement `Service.onTimeout` →
   `stopSelf()` (available once `compileSdk 35`) with graceful guest teardown.
   Do not bump target while staying `dataSync` without `onTimeout`.
2. **Fix 16 KB for every native target** (§1.3): add
   `LINKER:-z,max-page-size=16384` (optionally `common-page-size=16384`) to `archbox`,
   `wnwayland`, `adrenotools`, `hook_impl`, `main_hook`, `file_redirect_hook`,
   `gsl_alloc_hook`; keep the existing four. Vendored prebuilts need nothing (verified).
3. **Fix native packaging closure** (§1.4): make `libwayland-server.so`, `libffi.so`,
   `libc++_shared.so` actually land in the APK (jniLibs route is simplest); audit the
   packaged `libc++_shared.so` alignment and relink/replace if 4096; verify `DT_NEEDED`
   closure from the APK listing.
4. **Freeze a before-picture**: ELF `p_align` table for all APK `.so`s, APK zip listing,
   on-device smoke (guest `/bin/true` + shell via LoaderProbe, FGS start, Wayland load).
5. **Version bump** per Option B, falling back to A: catalog pins, wrapper (if B),
   `compileSdk = 35`, `targetSdk = 35`, `buildToolsVersion = "35.0.0"` in
   `app/build.gradle.kts`; keep `minSdk 26`, NDK/CMake pins, `useLegacyPackaging`.
6. **Build + lint** (`:app:assembleDebug`, `:app:lintDebug`): resolve KGP/compose-plugin/
   metadata errors (if Option A hits Kotlin-metadata errors, downgrade the offending
   library's Kotlin metadata or revert to B); address new SDK-35 lint (FGS, insets).
7. **Re-audit alignment on the new APK**: §1.6 script must show every LOAD `p_align ≥ 16384`
   for every `.so` in the APK; `zipalign -c -P 16 -v 4` clean for distribution builds.
8. **On-device regression (vivo, Android 16 / 4 KB)**: FGS starts from foreground UI and
   notification shows (add the missing `POST_NOTIFICATIONS` runtime request if §2.5
   confirms its absence); edge-to-edge visuals incl. IME on the terminal; guest exec
   (true/bash/interactive) and Wayland compositor load; installer re-extract smoke
   (commons-compress bump in Option A).
9. **Quota rehearsal if staying `dataSync`**: `device_config put activity_manager
   data_sync_fgs_timeout_duration 60000` → confirm `onTimeout` stops the service cleanly
   (no `RemoteServiceException`), controller surfaces `Blocked`, guest state is consistent;
   reset the config afterwards.
10. **16 KB-device validation before claiming support**: 16 KB emulator/device run of the
    full path (APK libs *and* guest ELFs per §1.5), or Play pre-launch report. Until then,
    describe 16 KB as "APK-aligned, guest unverified".
11. **Sequence the next bump separately**: Play's target-API policy is already moving to
    API 36 for phone updates (2026), and target 36 removes the edge-to-edge opt-out —
    plan 35→36 as its own change after 35 is stable, not in the same step.

## 4. Explicit non-findings / unverified items

- Vendored alignment: **verified**, not unverified (§1.2). `libc++_shared.so` alignment and
  guest-rootfs ELF alignment: **UNVERIFIED** (file not packaged / not in tree) — exact
  commands in §1.6 and §1.5.
- Whether guest exec currently works *because of* debuggable domain on the vivo: **UNVERIFIED**
  (no device run in this audit; main session owns device state).
- Whether `libwnwayland` load actually fails on a fresh install (S3): inferred from APK
  inventory + `DT_NEEDED`; needs the one `nativeLibraryDir` listing / load test in §1.4.
- No Gradle was run, per instructions; all build-risk items in §3.3 are static analysis
  and must be confirmed by the main session's first post-bump build.

# ArchBox glass upgrade (m1) — adapter integration guide

Staging folder: `modules/m1-glass-upgrade/`. Nothing in the app build points
here yet. The main session drops the two Kotlin files into the app and makes
the small file-by-file replacements below, progressively:

- **Start / Settings (+ nav bar): real backdrop blur** on API 31+.
- **Terminal / Desktop: tint-only** (`ArchGlassTier.Fallback` per surface).
- Everywhere else (API < 31, previews, no provider): identical to today's
  shell glass.

```
modules/m1-glass-upgrade/
  README-INTEGRATION.md                          this file
  src/main/java/com/archbox/ui/glass/adapter/
    GlassBackdropProvider.kt                     holder + tiers + GlassBackdropBox
    ArchGlass.kt                                 Modifier.archGlass + fallback drawing
        │
        └─ copy to ──► app/src/main/java/com/archbox/ui/glass/adapter/ (same paths)
```

Package: `com.archbox.ui.glass.adapter`. No Gradle change, no new dependency:
the app module already has the Compose BOM platform
(`app/build.gradle.kts` → `implementation(platform(libs.androidx.compose.bom))`).

## What this is (and is not)

An **adapter**, not a rewrite of either glass implementation:

| Source | What was taken | What was NOT taken |
| --- | --- | --- |
| `modules/liquid-glass-ui/.../theme/Glass.kt` + `LiquidGlassBackground.kt` | The GraphicsLayer recording/replay mechanism: `rememberGraphicsLayer()`, `record { drawContent() }`, `drawLayer()` replay translated by `positionInRoot()` origin, platform blur via `RenderEffect.createBlurEffect(...).asComposeRenderEffect()`, saturation via `ColorFilter.colorMatrix(...)`; tier logic (`glassQualityFor`, blur radii 20/10/0dp, saturation 1.45/1.25/1.0), `saturationColorMatrix`. Attribution comments are in both adapter files. | Its theme/tokens (`LocalGlassColors`, `ArchBoxLiquidGlassTheme`), its components (`GlassCard`/`GlassButton`/`FloatingGlassNavBar`/`StartScreenMock` — the shell already has equivalents), its animated blob backdrop, its `shadow()` elevation and `glassPressable`. |
| `app/.../shell/theme/Glass.kt` (`liquidGlass`) | Behaviour: translucent fill → content → 1dp border stroke → horizontal-gradient specular top line. Reimplemented locally in `archGlass` (shell `RoundedCornerShape` inset math preserved). | Its palette: `GlassPalette`/`LocalGlassPalette` are **public** in the shell, but the adapter deliberately does not import them. The shell stays owner of light/dark tokens and forwards colours into `archGlass` at one delegation point (step 3). This keeps the adapter compilable/copyable before any shell change, and avoids a second source of truth. |

Renames to avoid collisions with both modules: `ArchGlassTier` (≠
`GlassQuality`), `LocalArchGlassBackdrop` + `ArchGlassBackdropHolder`
(≠ `LocalGlassBackdropLayer`/`LocalGlassBackdropOrigin`), `archGlass`
(≠ both modules' `liquidGlass` — note the shell and candidate-module
`liquidGlass` signatures already differ, `corner` vs `shape`), and
`archboxGlass*` for copied helpers.

## BOM reality check: 2024.10 vs installed 2025.02

Installed: `gradle/libs.versions.toml` → `composeBom = "2025.02.00"`
(ui 1.8.x). Candidate module was written against BOM 2024.10.01 (ui 1.7.5).
The adapter compiles against **2025.02** because it only uses APIs stable in
both:

| API | BOM 2024.10.01 (ui 1.7.5) | BOM 2025.02.00 (ui 1.8.x) | Used here? |
| --- | --- | --- | --- |
| `Modifier.backdropBlur(...)`, `BackdropBlurScope`, `BlurredEdgeTreatment` | ❌ does not exist | ❌ still does not exist | **No — never use it.** Added only in ui **1.14.0-alpha03** |
| `GraphicsLayerScope.backdropRenderEffect` | ❌ | ❌ | No (same 1.14 alpha) |
| `colorControls(brightness, contrast, saturation)` backdrop DSL | ❌ not AndroidX at any version (Kyant/Miuix library API) | ❌ | No — saturation is a colour matrix on the replayed layer instead |
| `rememberGraphicsLayer()`, `GraphicsLayer.record { }`, `drawLayer(layer)`, `layer.renderEffect` / `layer.colorFilter`, `asComposeRenderEffect()` | ✅ stable | ✅ stable | ✅ Yes |
| `Path.addOutline(shape.createOutline(...))`, `onGloballyPositioned { positionInRoot() }`, `drawWithContent { drawContent() }` | ✅ stable | ✅ stable | ✅ Yes |

Consequences:

- **Do not** write `Modifier.backdropBlur(...)` in the app until the BOM maps
  to ui ≥ 1.14.0-alpha03 (and `compileSdk` ≥ 35). When that upgrade happens,
  only the replay block in `ArchGlass.kt` changes; tiers, provider and
  all call sites stay. (`modules/liquid-glass-ui/experimental-backdropBlur/`
  has a reference snippet.)
- The app's `compileSdk = 34` is sufficient: the only API-31+ symbols
  (`android.graphics.RenderEffect`, `Build.VERSION_CODES.S`) are runtime-guarded.
- API < 31 devices get the tint fallback by design (platform `RenderEffect`
  blur is API 31+), exactly like the candidate module's `Fallback` tier.

## How it works

```
GlassBackdropBox(contentBackdrop = { ShellBackground() },
                 foreground     = { Scaffold { … screens … navBar … } })
   │  backdrop subtree records itself every draw into one GraphicsLayer
   │  holder (layer + root origin) provided via LocalArchGlassBackdrop
   ▼
Modifier.archGlass(shape, tier, containerColor, borderColor, specularColor)
   ├─ provider present + tier != Fallback + API 31+
   │     replay layer (blur RenderEffect + saturation colour matrix,
   │     translated by positionInRoot − backdropOrigin, clipped to shape)
   │     → tint fill → content → border → specular line
   └─ otherwise
         tint fill → content → border → specular line     (shell fallback)
```

Tiers (`ArchGlassTier`, resolved by `rememberArchGlassTier`):

| Tier | Device / forcing | Blur | Saturation | Recording |
| --- | --- | --- | --- | --- |
| `Auto` (default) | API 31+ not low-RAM → `Full` | 20dp | ×1.45 | Yes |
| `Medium` | API 31+ low-RAM | 10dp | ×1.25 | Yes |
| `Fallback` | API < 31, or forced | — | — | **Skipped if set on the box**; skipped per-surface if set on `archGlass` |

Two forcing levels, deliberately distinct:

- `GlassBackdropBox(tier = Fallback)` — global kill switch: no recording at
  all, every descendant is tint-only. Use for QA screenshots / battery saver.
- `Modifier.archGlass(tier = Fallback)` (via the shell `liquidGlass(tier=…)`
  pass-through, step 3) — per-surface kill switch. **This is how
  Terminal/Desktop stay tint-only while Start/Settings blur.**

## Migration (file by file)

Copy the two adapter files first. Then, in order:

### 1. `app/src/main/java/com/archbox/shell/theme/ArchBoxTheme.kt` — no change

`LocalGlassPalette` stays the light/dark source of truth. The adapter never
reads it; the shell forwards its values (step 3).

### 2. `app/src/main/java/com/archbox/shell/ArchBoxApp.kt` — hoist the provider above the Scaffold

This is the one structural change. `ShellBackground()` (currently a sibling
of `AnimatedContent` inside the Scaffold content) becomes the
`contentBackdrop`; the whole `Scaffold` becomes `foreground`, so the
provider also reaches the `bottomBar` slot (`GlassNavBar`) — composition
locals cross Scaffold slots.

```kotlin
// import to add (dp / fillMaxSize are already imported in this file)
import com.archbox.ui.glass.adapter.GlassBackdropBox

// inside ArchBoxApp(...), replace the Scaffold(...) block with:
GlassBackdropBox(
    modifier = modifier,               // ArchBoxApp's own modifier param
    contentBackdrop = { ShellBackground() },
    foreground = {
        Scaffold(
            containerColor = Color.Transparent,
            bottomBar = { /* unchanged GlassNavBar block */ },
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize()) {
                // ShellBackground() removed from here — it is the backdrop now.
                AnimatedContent(/* unchanged */) { tab -> /* unchanged */ }
            }
        }
    },
)
```

Notes:

- `modifier` moves from `Scaffold` to `GlassBackdropBox` (today `Scaffold`
  receives `ArchBoxApp`'s `modifier`). The host's modifier (e.g.
  `fillMaxSize()`) then sizes the wrapper `Box`. Do not change sizing
  semantics beyond this move in the same commit.
- `ShellBackground()` is `private` in this same file, so referencing it in
  the lambda above needs no visibility change.
- Optional perf gate (phase 3, below): drive the box tier from the tab,
  e.g. `tier = if (selectedTab == ShellTab.Start || selectedTab == ShellTab.Settings)
  ArchGlassTier.Auto else ArchGlassTier.Fallback` to stop recording on the
  Linux/Desktop tabs. Trade-off: the nav bar is then tint-only on those tabs.

**Alternative if you don't want to move the Scaffold** into a lambda: keep
`ShellBackground()` where it is, hoist a holder above the Scaffold, and
record in place. Add a `modifier` param to `ShellBackground()` forwarded to
its root `Box`, then:

```kotlin
val holder = rememberArchGlassBackdropHolder()
CompositionLocalProvider(LocalArchGlassBackdrop provides holder) {
    Scaffold(/* … */) { /* … */ ShellBackground(Modifier.archGlassRecordBackdrop(holder)) /* … */ }
}
```

### 3. `app/src/main/java/com/archbox/shell/theme/Glass.kt` — central delegation (the key step)

Replace only the **body** of `Modifier.liquidGlass` and add a `tier`
pass-through. `GlassPalette`, `LocalGlassPalette`, `GlassCard`,
`GlassButton`, `GlassToolbarButton`, `GlassSegmentedControl` signatures are
unchanged except for the optional `tier` params noted below — so **every
existing call site inherits blur-or-fallback with no edit**.

```kotlin
// imports to add
import com.archbox.ui.glass.adapter.ArchGlassTier
import com.archbox.ui.glass.adapter.archGlass

@Composable
fun Modifier.liquidGlass(
    corner: Dp = 28.dp,
    containerColor: Color = LocalGlassPalette.current.container,
    borderColor: Color = LocalGlassPalette.current.border,
    specularColor: Color = LocalGlassPalette.current.specular,
    tier: ArchGlassTier = ArchGlassTier.Auto,
): Modifier = archGlass(
    shape = RoundedCornerShape(corner),
    tier = tier,
    containerColor = containerColor,
    borderColor = borderColor,
    specularColor = specularColor,
)
```

(`RoundedCornerShape` is already imported. `clip`/`drawWithContent`/
`CornerRadius`/`Brush`/`Stroke`/`StrokeCap`/`Offset` imports may become
unused in this file — warning only, clean up optionally.)

Thread `tier` through the two surfaces that wrap a foreign surface, so
steps 5–6 can force tint-only:

```kotlin
// GlassCard: add param + forward
fun GlassCard(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    contentPadding: Dp = 20.dp,
    containerColor: Color? = null,
    tier: ArchGlassTier = ArchGlassTier.Auto,          // NEW
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    // …
    var surfaceModifier = modifier.liquidGlass(
        corner = corner,
        containerColor = containerColor ?: palette.container,
        tier = tier,                                    // NEW
    )
    // …
}
```

Optional, for symmetry: add the same `tier` param to `GlassButton` and
forward it to its `liquidGlass(corner = 28.dp, …)` call. Not required for
the rollout (the primary button lives on Start and should keep `Auto`).

Segmented control: **no change needed.** Its inner segments animate
`containerColor` from `Color.Transparent`; `archGlass` skips the backdrop
replay entirely while the fill alpha is 0, so unselected segments cost
nothing and cannot seam against the (blurred) track. Only the outer track
blurs. (Corollary: a deliberately *clear* glass with alpha-0 tint but
visible border gets no blur in v1 of the adapter — see Troubleshooting.)

### 4. `app/src/main/java/com/archbox/shell/theme/GlassNavBar.kt` — no change required

Both `liquidGlass` calls (track + sliding indicator) pick up the provider
once step 2 hoists it above the Scaffold, and pick up `Auto` tier by
default. Optional: add a `tier: ArchGlassTier = ArchGlassTier.Auto` param
to `GlassNavBar` and forward it to both calls if you ever want the nav
pinned to `Medium`/`Fallback` independent of the screen.

Cost note: track + indicator = two backdrop replays; the indicator replays
the *gradient* layer (not the track), aligned by root offset, under its
`strongContainer` fill — visually correct frosted layering.

### 5. `app/src/main/java/com/archbox/shell/TerminalScreen.kt` — force tint-only

```kotlin
import com.archbox.ui.glass.adapter.ArchGlassTier

GlassCard(
    modifier = Modifier.fillMaxWidth().weight(1f),
    contentPadding = 12.dp,
    tier = ArchGlassTier.Fallback,   // NEW: terminal surface is never blurred
) { /* unchanged */ }
```

### 6. `app/src/main/java/com/archbox/shell/DesktopScreen.kt` — force tint-only

Two places: the outer card wrapping the desktop surface, and the floating
toolbar's `liquidGlass` call (the toolbar floats over the desktop surface,
which is precisely the content the backdrop cannot see — it must be a
readable tint plate, not see-through blur):

```kotlin
import com.archbox.ui.glass.adapter.ArchGlassTier

GlassCard(
    modifier = Modifier.fillMaxWidth().weight(1f),
    contentPadding = 0.dp,
    tier = ArchGlassTier.Fallback,   // NEW
) { /* unchanged */ }

// DesktopGlassToolbar:
.liquidGlass(
    corner = 999.dp,
    containerColor = palette.strongContainer,
    tier = ArchGlassTier.Fallback,   // NEW
)
```

### 7. No-change files (verify, don't edit)

| File | Why no change |
| --- | --- |
| `StartScreen.kt` | `GlassCard`/`GlassButton` inherit `Auto` via step 3; provider from step 2 supplies the backdrop. |
| `SettingsScreen.kt` | Same; segmented control per step 3 note. |
| `InstallerScreen.kt` | Cards/button inherit `Auto`. Its chrome sits over the gradient, so blur is meaningful. Optionally pin `Fallback` later if profiling says so. |
| `theme/ArchBoxTheme.kt`, `MainActivity.kt` | Palette and hosting unchanged. Previews of individual screens stay tint-only (no provider in preview) — expected. |

### Per-screen alternative (only if step 2 is rejected)

Wrap `StartScreen`/`SettingsScreen` bodies individually:
`GlassBackdropBox(contentBackdrop = { ShellBackgroundLikeGradient() }, foreground = { /* screen Column */ })`.
Downsides: backdrop drawn twice (once by the shell-wide `ShellBackground`,
once per screen), nav bar never blurs, more code. Prefer step 2.

## SurfaceView limitation (read before enabling anything over Terminal/Desktop)

The recorded layer contains **only what Compose draws inside
`contentBackdrop`, in the same host view**. It never contains:

- the terminal `SurfaceView`/`TerminalView` surface, the desktop
  (VNC/Wayland) surface, a `TextureView`/`GLSurfaceView`/`AndroidView`
  subtree rendered by another mechanism,
- dialogs, popups, menus, bottom sheets (own windows),
- the wallpaper or anything behind the host view.

So glass floating over the terminal would blur the *gradient behind the
card*, not the terminal text — do not expect frosted-terminal effects, and
beware z-order: a `SurfaceView` can punch its own layer above Compose
siblings. Mitigations already in the migration: Terminal/Desktop cards and
the desktop toolbar are pinned to tint-only `Fallback` with the shell's
normal translucent fills. The same same-host limitation applies to
AndroidX's future `Modifier.backdropBlur`, so a BOM upgrade does not remove
this caveat. Visually verify any control overlapping those surfaces on a
real device, with your darkest/lightest terminal themes.

## Performance notes

- **Recording cost:** `GlassBackdropBox` re-records the backdrop subtree
  whenever it is drawn. The shell backdrop is a *static* gradient + two
  translucent blobs (unlike the candidate module's animated blobs), so
  re-recording is just re-executing a few draw commands into the layer —
  cheap, and skipped entirely when the box tier resolves to `Fallback`.
  If you ever animate the backdrop, recording becomes per-frame; keep the
  `Fallback` box tier (or a static backdrop) for battery saver.
- **Replay cost:** every blurred surface replays the full-screen layer
  through a `RenderEffect` blur clipped to its shape. Blur cost scales
  with radius² × area × density² (20dp at xxxhdpi is a large kernel).
  Typical counts: Start ≈ 2 cards + button; Settings ≈ 5 cards + segmented
  track; nav adds 2 (track + indicator). Fine on Full devices; the
  `Medium` tier (10dp, ×1.25 saturation) exists for low-RAM devices and is
  auto-picked.
- **Shared-layer discipline:** `archGlass` sets `renderEffect`/`colorFilter`
  on the shared layer immediately before `drawLayer` and resets both in a
  `finally`. Do not draw the holder's layer anywhere else without the same
  reset, or surfaces will inherit each other's blur/saturation.
- **Free wins already in:** alpha-0 fills skip replay (segmented control);
  `Fallback` surfaces skip replay; box-level `Fallback` skips recording.
- **Screenshots/QA:** previews show tint-only glass (no provider). Judge
  real blur on an API 31+ emulator/device. Force `Fallback` at the box for
  deterministic golden screenshots.

## Progressive rollout checklist

1. **Phase 1 — mechanism (no visual change expected):** copy adapter files,
   do step 3 (delegation) *without* step 2. Everything still tint-only
   (no provider) — proves fallback parity. `git diff` should be visually
   a no-op on Start.
2. **Phase 2 — enable blur where it belongs:** step 2 (hoist provider) +
   steps 5–6 (Terminal/Desktop `Fallback`). Verify on API 31+ device:
   Start/Settings cards blur the gradient; nav bar blurs; Terminal/Desktop
   unchanged. Verify API < 31 (or box `Fallback`): everything tint-only.
3. **Phase 3 — tune:** optional tab-gated box tier (step 2 note); pin
   Installer to `Fallback` if profiling demands; check low-RAM device
   lands on `Medium`; check dark mode (palette forwarding is in step 3 —
   if card fills look light-mode white in dark mode, a call site is using
   `archGlass` defaults instead of the delegated `liquidGlass`).

Rollback at any point: remove the `GlassBackdropBox` wrapper (one place,
step 2) → provider `null` → pure shell fallback. Or set the box tier to
`Fallback`. No call site changes needed to roll back.

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| Flat translucent plastic everywhere | No provider ancestor (step 2 missing/misplaced), API < 31, box/surface forced `Fallback`, or preview renderer |
| Blur shows gradient, not terminal/desktop under the glass | Expected — `SurfaceView` content is never in the recorded layer (see limitation above) |
| Blurred patch offset from the glass shape | Surface is not a descendant of `foreground`, or the recording holder ≠ the provided holder (escape-hatch path: check step 2 alternative wiring) |
| Everything including text is blurry | Content placed *before* `archGlass`/`liquidGlass` in the same modifier chain — content belongs in the content lambda, after the modifier |
| Segment/indicator seam or double-blur | Per-surface radii differ, or nav indicator + track both blur (by design — same radius/offset keeps them seamless); don't give segments a different `blurRadius` |
| Clear glass (alpha-0 tint) shows no blur | v1 adapter guard: alpha-0 `containerColor` skips replay. Use a small alpha (e.g. `0.01f`) tint if you truly need blur-only glass |
| Dark-mode fills look like light palette | Caller used bare `archGlass()` defaults instead of the shell `liquidGlass` delegation (step 3) — defaults mirror the shell *light* palette |
| `backdropBlur` unresolved import | BOM too old — it needs ui ≥ 1.14.0-alpha03. The adapter intentionally never references it; remove any such call |

## File / API map (adapter)

```
com.archbox.ui.glass.adapter
  GlassBackdropProvider.kt
    enum ArchGlassTier { Auto, Full, Medium, Fallback }
    archboxGlassTierFor(sdkInt, isLowRamDevice)        copied tier decision
    ArchGlassTier.archboxGlassBlurRadiusDp()           copied (20/10/0dp)
    ArchGlassTier.archboxGlassSaturationBoost()        copied (1.45/1.25/1.0)
    rememberArchGlassTier(forced)                      copied rememberGlassQuality
    class ArchGlassBackdropHolder(layer, origin)       consolidated locals
    LocalArchGlassBackdrop                             holder local, null = absent
    rememberArchGlassBackdropHolder()
    GlassBackdropBox(modifier, tier, contentBackdrop, foreground)
    Modifier.archGlassRecordBackdrop(holder, record)  escape hatch (step 2 alt)
  ArchGlass.kt
    archboxGlassSaturationColorMatrix(s)               copied saturation matrix
    Modifier.archGlass(shape, tier, containerColor, borderColor,
                       specularColor, blurRadius, saturation, specular)
```

Status: written against the BOM 2025.02.00 (ui 1.8.x) API surface only;
**not compiled in the staging environment** (by instruction: no Gradle run,
`app/` untouched). First main-session step after drop-in:
`./gradlew :app:assembleDebug`, then run Start/Settings on an API 31+
emulator/device (blur) and confirm the Fallback path with the box tier
forced to `Fallback`.

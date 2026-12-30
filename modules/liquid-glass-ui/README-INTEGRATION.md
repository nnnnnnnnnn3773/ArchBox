# ArchBox Liquid Glass UI — integration guide

Pure Jetpack Compose liquid-glass theme for the ArchBox shell (start screen,
installer, settings, floating controls). **No external glass library**: only
AndroidX (Apache-2.0) — `androidx.compose.ui`, `material3`, `animation`. The
backdrop capture/blur/saturation machinery is implemented in this module on stock
APIs, so there is nothing extra to license, vendor, or keep in sync.

Package: `com.archbox.ui.glass` (theme tokens in `com.archbox.ui.glass.theme`).

## Version reality check (read this first)

The design brief asked for `Modifier.backdropBlur` from
`androidx.compose.ui.draw` plus a `colorControls(...)` saturation boost, compiling
against Compose BOM **2024.10.01**. Those two APIs are not what that BOM contains:

| API | Compose BOM 2024.10.01 (ui 1.7.5) | Later |
| --- | --- | --- |
| `Modifier.backdropBlur(...)` / `BackdropBlurScope` | **does not exist** | Added in ui **1.14.0-alpha03** (uniform radii need API 31+, spatial radii/grain API 33+; ignored below) |
| `colorControls(brightness, contrast, saturation)` in a backdrop scope | **not an AndroidX API at any version checked** — it is the Kyant/Miuix `backdrop` library's own DSL | Still not AndroidX on ui 1.14 (scope has blur radius/grain only). Backdrop saturation there needs `GraphicsLayerScope.backdropRenderEffect` |
| `rememberGraphicsLayer()`, `GraphicsLayer.record/drawLayer/renderEffect/colorFilter`, `Modifier.blur` | Stable in 1.7.5 ✅ | — |

So this module targets BOM 2024.10.01 with the equivalent 1.7.5-stable mechanism:

1. `LiquidGlassBackground` records its Compose-drawn gradient subtree into a
   `GraphicsLayer` each frame (`record { drawContent() }`) and provides the layer
   + its root-space origin via composition locals.
2. `Modifier.liquidGlass(shape)` replays that layer behind the surface,
   translated to the surface's position, clipped to the shape, with a platform
   blur (`android.graphics.RenderEffect.createBlurEffect(...).asComposeRenderEffect()`)
   and a saturation boost (`layer.colorFilter = ColorFilter.colorMatrix(...)`,
   our local equivalent of `colorControls(saturation = …)`) applied to the layer.
3. Translucent tint + specular gradient rim + soft shadow are drawn on top.

When ArchBox moves to ui ≥ 1.14.0-alpha03, swap step 1–2 for the real
`Modifier.backdropBlur(radius, BlurredEdgeTreatment(shape))` — a ready-to-adapt
file is in `experimental-backdropBlur/GlassBackdropBlur.kt.txt` (deliberately
`.txt`, not compiled by the default build). Tiers, tokens and all composables stay
unchanged.

### Minimum versions

| Item | Minimum | Notes |
| --- | --- | --- |
| Compose BOM | 2024.10.01 (ui 1.7.5, material3 1.3.0) | Newer BOMs work; `backdropBlur` additionally needs ui ≥ 1.14.0-alpha03 |
| compileSdk | 34 (35 recommended) | Blur code is `Build.VERSION`-guarded; the *symbols* need a modern compile SDK |
| minSdk | 26 in the template module | Glass blur itself needs **API 31**; below that you get the Fallback translucent fill |
| Kotlin | 2.0.20 (compose compiler plugin) | Kotlin < 2.0: drop the plugin, use `composeOptions.kotlinCompilerExtensionVersion` (1.5.x for Kotlin 1.9.x) |
| AGP / JDK | AGP 8.5+, JDK 17 | Template module's pins; align with the app's if it already declares them |

## Quality tiers (auto-picked)

Resolved in `rememberGlassQuality()` / `glassQualityFor(sdkInt, isLowRamDevice)`:

| Tier | Device | Blur | Saturation | Backdrop recording |
| --- | --- | --- | --- | --- |
| `Full` | API 31+, not low-RAM | 20dp | ×1.45 | Yes |
| `Medium` | API 31+, low-RAM | 10dp | ×1.25 | Yes |
| `Fallback` | API < 31 (or forced) | — | — | **Skipped** (tint-only glass) |

Force a tier for every surface below the theme (QA screenshots, battery saver,
low-end targets): `ArchBoxLiquidGlassTheme(qualityOverride = GlassQuality.Fallback) { … }`,
or per surface: `Modifier.liquidGlass(qualityOverride = GlassQuality.Medium)`.

## Wire it into the app

### 1. Add the module

```kotlin
// settings.gradle.kts
include(":liquid-glass-ui")
```

Move/copy `modules/liquid-glass-ui/` into the ArchBox repo, then either keep its
`build.gradle.kts` (strip plugin versions if your root build/catalog declares
them) or lift its `dependencies` block into the app module. The template pins
`androidx.compose:compose-bom:2024.10.01` via `platform(...)`; keep the BOM so
`ui`/`material3`/`animation` versions stay aligned. That is the only dependency
you need — no icons artifact, no glass library.

### 2. MainActivity

```kotlin
package com.archbox.shell

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.archbox.ui.glass.LiquidGlassBackground
import com.archbox.ui.glass.StartScreenMock
import com.archbox.ui.glass.theme.ArchBoxLiquidGlassTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge() // glass sits under the system bars; content pads itself

        setContent {
            ArchBoxLiquidGlassTheme {
                LiquidGlassBackground {
                    // Production screens go here. StartScreenMock is a demo/
                    // preview screen and installs its own theme, so call it
                    // standalone instead of nesting it like this:
                    StartScreen()
                }
            }
        }
    }
}
```

Quickest smoke test (no shell screens yet): `setContent { StartScreenMock() }` —
it installs the theme + background itself and is `@Preview`-able light & dark.

Rules that make the blur real:

- `ArchBoxLiquidGlassTheme` wraps everything; `LiquidGlassBackground` wraps every
  glass surface you want to blur (start screen, installer chrome, settings,
  floating controls). A `liquidGlass` surface outside it still renders — tint,
  rim and shadow — but has no backdrop to blur.
- Keep `LiquidGlassBackground` at/near the root. It compensates for its own
  root-space offset, but glass must still be its descendant.
- If you pass `darkTheme` explicitly, pass the same value to the theme and the
  background (background defaults to following the theme tokens).

### 3. Use the components

```kotlin
// Start screen / installer cards and settings rows
GlassCard(Modifier.fillMaxWidth()) {
    Text("Install Arch Linux", style = MaterialTheme.typography.titleLarge)
    Text("Guided graphical installer…", style = MaterialTheme.typography.bodyMedium)
}
GlassCard(onClick = { openInstaller() }) { Text("Install Arch Linux") }

// Buttons (Primary = accent glass, Secondary = neutral glass)
GlassButton("Get started", onClick = { startInstaller() }, modifier = Modifier.fillMaxWidth())
GlassButton("Settings", onClick = { openSettings() },
    variant = GlassButtonVariant.Secondary)

// Floating navigation
var tab by remember { mutableIntStateOf(0) }
FloatingGlassNavBar(items = items, selectedIndex = tab, onSelected = { tab = it },
    modifier = Modifier.fillMaxWidth())
// items: GlassNavItem("home", "Home") { tint -> Icon(Icons.Default.Home, null, tint = tint) }

// Bare surface on your own layout
Box(Modifier.fillMaxWidth().liquidGlass().padding(20.dp)) { Text("…") }

// Press feedback anywhere (spring to 0.96, no ripple)
Modifier.glassPressable(onClick = { … })            // owns its interaction source
Modifier.glassPressable(myInteractionSource)        // scale only; you add the click
```

## API notes & limitations

### SurfaceView (and other non-Compose surfaces) are never in the backdrop

This is the big one for ArchBox. The recorded backdrop contains **only what
Compose draws inside `LiquidGlassBackground`'s gradient subtree**, in the same
host view. Content that is not Compose-drawn there is invisible to the glass:

- a `SurfaceView` (the terminal/installer surface), `GLSurfaceView`, or a
  `TextureView`/`AndroidView` subtree rendered by another mechanism,
- a dialog, popup menu, tooltip or bottom sheet in its own window,
- anything behind the host view (wallpaper, other apps, the window behind).

Consequences: glass floating **over the terminal** will blur the animated
gradient behind it, not the terminal text — do not expect frosted-terminal
legibility tricks, and beware z-order: a `SurfaceView` can punch its own layer
above/beside Compose siblings, so visually verify any control that overlaps it
on a real device. Practical guidance: put controls over the gradient chrome
(top/bottom bars, side panels), not over the terminal surface; where a control
must overlay the terminal, rely on the tint — use a `GlassCard` with the default
tint, or `liquidGlass(tint = LocalGlassColors.current.tintStrong)` for a more
opaque, readable plate — and test contrast with your darkest/lightest terminal
themes. The same same-host limitation applies to AndroidX's newer
`Modifier.backdropBlur` (its docs state it captures only content drawn earlier
in the same host view hierarchy), so upgrading does not remove this caveat.

### Other notes

- **API < 31**: no blur anywhere (platform `RenderEffect` is API 31+); surfaces
  render as translucent fills with rim + shadow. This is by design, not a bug.
- **Previews**: Android Studio previews may show Fallback-style glass (no real
  platform blur in preview rendering). Judge blur on an emulator/device, API 31+.
- **Performance**: while the backdrop animates, the layer is re-recorded every
  frame and every glass surface replays it with a blur. On `Fallback` devices
  recording is skipped. Freeze motion with `LiquidGlassBackground(animate = false)`
  for reduced-motion settings or battery; static backdrops still blur.
- **Press feedback vs ripple**: glass pressables use `indication = null` on
  purpose (Apple-style scale spring). Buttons/nav items still expose Button/Tab
  semantics; keep your labels meaningful for TalkBack.
- **Shape**: default is `RoundedCornerShape(28.dp)` (`GlassPillShape`);
  `FloatingGlassNavBar`/`GlassButton(fallback)` use a percent-50 capsule where
  height varies. Every surface accepts any `Shape`.
- **Dark/light**: tokens live in `theme/Color.kt` (`GlassColorTokens`,
  `ArchBoxLight/DarkGlassColors`); typography (large titles) in `theme/Type.kt`.
  Edit those two files to re-skin; everything else follows.

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| Glass looks like flat translucent plastic | API < 31, forced Fallback, preview renderer, or the surface is not inside `LiquidGlassBackground` |
| Blur shows the gradient but not the content under the glass | That content is a `SurfaceView`/`AndroidView`/separate window — see SurfaceView notes above |
| Background doesn't match dark/light glass | `darkTheme` passed to theme and background disagree |
| Blurred area is offset from the glass shape | `LiquidGlassBackground` is not an ancestor of the surface (offset compensation needs the provided origin) |
| Everything is blurry including text | Content was placed *before* `liquidGlass` in the same element's modifier chain — put text in the content lambda, after the modifier |

## File map

```
liquid-glass-ui/
  build.gradle.kts                 library module template (BOM 2024.10.01)
  README-INTEGRATION.md            this file
  experimental-backdropBlur/
    GlassBackdropBlur.kt.txt       ui ≥1.14 `Modifier.backdropBlur` drop-in (not compiled)
  src/main/java/com/archbox/ui/glass/
    LiquidGlassBackground.kt       animated gradient + backdrop recording/provider
    GlassCard.kt                   glass card (Column content, optional click)
    GlassButton.kt                 pill primary/secondary glass button
    FloatingGlassNavBar.kt         floating pill bar, sliding selected capsule
    StartScreenMock.kt             preview-able light/dark start-screen mock
    theme/
      Glass.kt                     Modifier.liquidGlass, glassPressable, tiers,
                                   saturationColorMatrix, backdrop locals
      Color.kt                     GlassColorTokens light/dark + Material schemes
      Type.kt                      ArchBoxTypography (large titles)
      ArchBoxTheme.kt              ArchBoxLiquidGlassTheme
```

Verification status: written against the BOM 2024.10.01 (ui 1.7.5) API surface
only, but **not compiled in the authoring environment** (no JDK/Android SDK
there). First step in the ArchBox build is `./gradlew :liquid-glass-ui:assembleDebug`
plus a run of `StartScreenMock` previews on an API 31+ emulator and one
API < 31 device/emulator to confirm the Fallback path.

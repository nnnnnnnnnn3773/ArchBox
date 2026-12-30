# m2-glass-fix — compile-risk checklist (ArchGlass.kt + GlassBackdropProvider.kt)

Staging only: `E:\linux arm\modules\m2-glass-fix\`. Drop-in replacements for
`modules/m1-glass-upgrade/src/main/java/com/archbox/ui/glass/adapter/{ArchGlass,GlassBackdropProvider}.kt`.
Package and public API unchanged (`Modifier.archGlass`, `GlassBackdropBox`,
`ArchGlassTier`, `LocalArchGlassBackdrop`, `rememberArchGlassTier`, …).
No `Modifier.backdropBlur` anywhere.

## Cache actually inspected (read-only, D: untouched)

Ran `Get-ChildItem` + JDK `jar.exe tf` / `javap.exe`
(`D:\procect vscode\sdkkkk\jdk-17.0.2\bin\`) against
`D:\procect vscode\sdkkkk\.gradle-local\caches\modules-2\files-2.1\`:

| Artifact | Version found |
| --- | --- |
| `androidx.compose.foundation:foundation-android` | **1.7.8 only** (`foundation-release.aar`) |
| `androidx.compose.ui:ui-android` | **1.7.8 only** (`ui-release.aar`) |
| `androidx.compose.ui:ui-graphics-android` | **1.7.8 only** (`ui-graphics-release.aar`) |
| any `1.8*` foundation/ui AAR (glob `**/1.8*/**/*.aar`) | **none** |

Discrepancy vs the task premise: `gradle/libs.versions.toml` has
`composeBom = "2025.02.00"`, and that BOM resolves in this cache to the
**1.7.8** artifacts above, not 1.8.x. So "REAL … from the cache" below means
1.7.8 jar evidence. The three fixes deliberately use only long-stable public
APIs (present in 1.7.8, not alpha/internal), so they are the safest possible
bet for a true 1.8.x build too — but a true-1.8 compile is **not** proven here
(no 1.8 jar on this PC, no Gradle run per instructions). Main session must
confirm with a real `:app:assembleDebug` on its target BOM.

## Changed lines → verified jar API

### 1. CornerSize (ArchGlass.kt) — `AbsoluteCornerSize` / `PercentCornerSize` removed

| Change | Jar evidence (quoted) |
| --- | --- |
| Deleted `import …shape.AbsoluteCornerSize` | `jar tf foundation/classes.jar` lists `androidx/compose/foundation/shape/{DpCornerSize,PercentCornerSize,PxCornerSize,CornerSize,CornerSizeKt,…}.class` — **no `AbsoluteCornerSize.class` exists**. That name was never a class; unresolved import confirmed. |
| Deleted `import …shape.PercentCornerSize` / `is PercentCornerSize` branch | `javap PercentCornerSize`: `final class androidx.compose.foundation.shape.PercentCornerSize` with `flags: (0x0030) ACC_FINAL, ACC_SUPER` (no `ACC_PUBLIC`) = package-private/internal in bytecode → Kotlin cross-module "cannot access" error confirmed. Same flags/shape for `DpCornerSize`. Neither is named any more. |
| Added `import androidx.compose.foundation.shape.CornerSize`; `val corner: CornerSize? = (shape as? RoundedCornerShape)?.topStart` | `javap CornerSize`: `public interface androidx.compose.foundation.shape.CornerSize` (`flags 0x0601 ACC_PUBLIC, ACC_INTERFACE, ACC_ABSTRACT`); metadata `d2=[…, "toPx", "shapeSize", "Landroidx/compose/ui/geometry/Size;", "density", "Landroidx/compose/ui/unit/Density;", …]`. `javap CornerBasedShape`: `public final androidx.compose.foundation.shape.CornerSize getTopStart()` (plus TopEnd/BottomEnd/BottomStart) and `RoundedCornerShape extends CornerBasedShape` (`javap RoundedCornerShape`: `public final class …RoundedCornerShape extends …CornerBasedShape`). `topStart` is therefore a public property of public type `CornerSize`. |
| `corner?.toPx(size, this)` replaces both old branches | `javap CornerSize`: `public abstract float toPx-TmRCtEA(long, androidx.compose.ui.unit.Density)` — public interface method; Kotlin name `toPx(shapeSize: Size, density: Density): Float` (mangled suffix encodes the `Size` value class). Inside `DrawScope` (`javap DrawScope`: `public interface …DrawScope extends androidx.compose.ui.unit.Density`) `this` is the `Density` and `size` is the `Size`. Semantics preserved: `PercentCornerSize.toPx` bytecode uses `Size.getMinDimension-impl` (percent of min dimension, as before); Dp/Px-backed corners likewise resolve inside `toPx`. No fixed-28dp fallback was needed, so none is used for rounded shapes. |
| Non-`RoundedCornerShape` fallback kept: `?: size.minDimension / 2f`, then the original three clamps | Unchanged behaviour for non-rounded shapes (original `else` branch). No new API. |

### 2. Position (both files) — `positionInRoot()` → `positionInWindow()`

| Change | Jar evidence (quoted) |
| --- | --- |
| Deleted all `coordinates.positionInRoot()` calls (1 in ArchGlass.kt:onGloballyPositioned; 2 in GlassBackdropProvider.kt: GlassBackdropBox backdrop Box + `archGlassRecordBackdrop`) | Old code had **no import** for the extension (only `onGloballyPositioned` was imported), which alone makes it unresolved. In the cached jar it does exist as `javap LayoutCoordinatesKt`: `public static final long positionInRoot(androidx.compose.ui.layout.LayoutCoordinates)` — i.e. a public *extension*, not a member of `LayoutCoordinates` (interface javap lists `localToRoot-MK-Hz9U` but no `positionInRoot` member). The task premise (target reports it unresolved) is honoured by not using it at all. |
| Added `import androidx.compose.ui.layout.positionInWindow`; all three sites now `coordinates.positionInWindow()` | `javap LayoutCoordinatesKt` (ui-android 1.7.8 `classes.jar`): `public static final long positionInWindow(androidx.compose.ui.layout.LayoutCoordinates);` — public static extension in package `androidx.compose.ui.layout`, no `@Deprecated` found in `javap -v` output. Kotlin call from `onGloballyPositioned { coordinates: LayoutCoordinates -> … }` (`javap OnGloballyPositionedModifierKt`: `onGloballyPositioned(Modifier, Function1<? super LayoutCoordinates, Unit>)`) resolves to it. |
| No manual `positionInParent()` accumulation | Not needed: `positionInWindow()` is verified public (above). (`positionInParent` / `boundsIn*` also exist in the same Kt.) |
| Coordinate-space invariant | Backdrop origin (provider, both entry points) **and** glass offset (ArchGlass) now both use `positionInWindow()`. Replay translation is `glassOffset - backdropOrigin`; the common window origin cancels, so alignment is identical to the old root-space intent for same-window descendants (the only supported wiring). Documented in both files' headers/KDoc ("window coordinates" wording updated; no other logic touched). |

### 3. Unchanged lines re-verified against the jars (no change, listed so the main session need not re-check)

| API used | Jar evidence |
| --- | --- |
| `RoundedCornerShape(28.dp)` default `shape` | `javap RoundedCornerShapeKt`: `public static final …RoundedCornerShape RoundedCornerShape-0680j_4(float)` (+ `RoundedCornerShape(CornerSize)`, percent/int overloads). |
| `shape.createOutline(size, layoutDirection, density)` + `Path.addOutline(…)` | `javap Shape`: `Outline createOutline-Pq9zytI(long Size, LayoutDirection, Density)`; `javap OutlineKt`: `public static final void addOutline(Path, Outline)`. |
| `rememberGraphicsLayer()` | `javap GraphicsLayerScopeKt` (ui jar): `public static final …layer.GraphicsLayer rememberGraphicsLayer(Composer, int)` with `@Composable`; import stays `androidx.compose.ui.graphics.rememberGraphicsLayer`. No experimental annotation seen in `javap -v`. |
| `holder.layer.record { drawContent() }` in `drawWithContent` | ui-graphics jar: `javap GraphicsLayer` shows `record-mL-hObY(Density, LayoutDirection, long, Function1)`; `javap DrawScope` shows default method `record-JVtK1S4(GraphicsLayer, long, Function1)` with `record-JVtK1S4$default(…)` (size has a default) in `androidx.compose.ui.graphics.drawscope.DrawScope`. Call syntax unchanged from the candidate module (written for 1.7.5); if the target BOM ever changes this overload, that is the first line to re-check — it is not one of the three reported failures. |
| `drawLayer(layer)`, `layer.renderEffect = …`, `layer.colorFilter = …` | `javap GraphicsLayerKt` (ui-graphics, `…graphics.layer`): `public static final void drawLayer(DrawScope, …layer.GraphicsLayer)`; `javap GraphicsLayer`: `get/setColorFilter`, `get/setRenderEffect` (public final). |
| `RenderEffect.createBlurEffect(…).asComposeRenderEffect()` (API 31+, runtime-guarded) | `javap AndroidRenderEffect_androidKt`: `public static final …RenderEffect asComposeRenderEffect(android.graphics.RenderEffect)`; import `androidx.compose.ui.graphics.asComposeRenderEffect` unchanged. Platform `android.graphics.RenderEffect` needs compileSdk ≥ 31 (already true per m1 README). |
| `onGloballyPositioned`, `clip`, `drawWithContent`, `mutableStateOf`, `staticCompositionLocalOf`, `LocalContext` | All unchanged imports; `OnGloballyPositionedModifierKt.onGloballyPositioned(Modifier, Function1<LayoutCoordinates,Unit>)` verified above. |
| `Modifier.backdropBlur` | **Absent** from both files (grep-verifiable). Not in 1.7.8/1.8 stable. |

## Residual compile risks (for the main session's first real build)

1. **True 1.8.x not on this PC.** If the app BOM is bumped to a 1.8.x-mapping
   BOM, re-run `jar tf`/`javap` on that new cache: the two APIs relied on
   (`CornerSize.toPx`, `positionInWindow`) are public/stable in 1.7.8 and are
   not expected to move, but do not take this staging copy as proof.
2. `GraphicsLayer.record { }` overload resolution (see table) — unchanged from
   candidate; reported failures did not include it.
3. `layer.renderEffect`/`colorFilter` assignment on the shared layer and the
   `finally` reset — unchanged logic, verified setters exist.
4. Behaviour (not compile): window- vs root-space offsets are equivalent only
   because both sides use `positionInWindow()` and both live in the same
   window. Do not mix one side back to `positionInRoot()`/`positionInParent()`
   without converting the other side.

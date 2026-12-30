# m1-resolver — integration notes

Pure-JVM Kotlin module (package `com.archbox.resolver`, `java.io.File` only,
no Android APIs, no dependencies beyond the Kotlin standard library) that
resolves a **guest-absolute program path** inside an Arch rootfs to the
**host file** the launcher must exec — before any `execve` happens.

| File | Role |
|---|---|
| `src/main/kotlin/com/archbox/resolver/GuestProgramResolver.kt` | `GuestProgramResolver.resolve(rootfs, guestPath): Resolution`, `Resolution` + `ResolverError` sealed hierarchies (all error messages in Russian, `ResolverError.messageRu`) |
| `src/main/kotlin/com/archbox/resolver/GuestPathNormalizer.kt` | Lexical `//` / `.` / `..` normalization; `null` on escape. Explicitly NOT a security boundary — see below |
| `src/test/kotlin/com/archbox/resolver/GuestProgramResolverTestMain.kt` | JUnit5-style tests + self-contained `main()` runner (no Gradle/JUnit needed to read or run them) |

Staging location: `modules/m1-resolver/`. Integration = copy the two `src/main`
files into the app (e.g. `app/src/main/java/com/archbox/resolver/` or a
`:modules:m1-resolver` pure-JVM module — either works, nothing Android-specific):

```kotlin
// app/build.gradle.kts — no new dependencies are required by this module.
// If module-ized as a pure-JVM module, plugins { kotlin("jvm") } suffices;
// the app then adds: implementation(project(":modules:m1-resolver"))
```

## What the resolver guarantees

`GuestProgramResolver.resolve(rootfs: File, guestPath: String)` never throws
for guest-controlled input; every outcome is a `Resolution`:

1. `guestPath` must be guest-absolute (`/bin/bash`). Relative/blank →
   `ResolverError.NotAbsolutePath`. Lexical normalization
   (`GuestPathNormalizer`) collapses `//`, `.`, `..`; `..` above the guest
   root → `ResolverError.EscapesRootfs`.
2. The candidate `File(rootfs, normalized)` is canonicalized and **must stay
   under the rootfs canonical path**. Usr-merged symlinks (`/bin -> usr/bin`)
   are followed naturally by canonicalization; any symlink (relative or
   absolute, primary or overlay) whose canonical target leaves the rootfs →
   `ResolverError.EscapesRootfs`. *Consequence:* rootfs extraction must keep
   the usual **relative** usrmerge links — a `bin -> /usr/bin` absolute link
   looks like a host escape and is rejected by design.
3. If the primary candidate does not exist, the NixBox-style pkg overlay
   `<rootfs>/home/archbox/.local/pkg` + guest path is tried (same canonical
   confinement). A hit is wrapped in `Resolution.FoundInOverlay`. Absent in
   both places → `ResolverError.NotFound` (both tried host paths included).
4. Directory → `ResolverError.IsDirectory`. Not executable
   (`File.canExecute()`, i.e. real `X_OK` for the app uid on Android) →
   `ResolverError.NotExecutable` with the `rwx` triplet synthesized from
   `java.io.File` predicates (`java.io.File` exposes no Unix mode bits —
   no owner/group/other split — and the resolver stays File-only on purpose).
5. **Shebang:** a leading `#!` is parsed with kernel semantics — interpreter
   token, then the rest of the line as ONE optional argument (spaces kept,
   e.g. `#!/bin/bash -e -x` → arg `"-e -x"`). Non-absolute interpreters
   (`#!python3`, `#!.bin/x`) → `ResolverError.BadShebang`. The interpreter
   is resolved recursively in the same rootfs (overlay included), max 3
   script levels (`ResolverError.InterpreterTooDeep`), with loop detection
   (`ResolverError.InterpreterLoop`, full chain included). Result:
   `Resolution.ScriptWithInterpreter` with the chain already flattened to
   the ultimate ELF interpreter (see argv rules below).
6. **ELF check:** magic `0x7F 'E' 'L' 'F'` + `e_machine` (offset 18,
   endianness per `EI_DATA`). `183` (AARCH64) → `Resolution.ElfAarch64`;
   other machine → `ResolverError.ElfWrongArch(machine)`; no magic/short
   file → `ResolverError.NotElf`. Only `e_machine` is checked — whether the
   ELF's `PT_INTERP`/libraries exist is the loader/ld.so's problem at exec
   time, exactly as today.

Errors are values, not exceptions: match on `Resolution.Error` and show
`error.messageRu` (complete Russian sentence) to the user or log it.

## How the launcher uses it: resolver → `execGuest`

`NativeLoader.execGuest(rootfsPath, programAbsPathInGuest, args, envPairs,
stdinFd, stdoutFd, stderrFd)` (see `modules/native-loader`) runs
`<rootfs>/lib/ld-linux-aarch64.so.1 --library-path <rootfs>/usr/lib:<rootfs>/lib
<rootfs><programAbsPathInGuest> <args…>`. Two consequences drive the mapping:

* `execGuest` rebuilds the host path itself as `<rootfs> + programAbsPathInGuest`,
  so the resolver hands it **`execGuestPath`** — the canonical file
  re-expressed as a guest path (`/bin/bash` → `/usr/bin/bash`;
  overlay hit → `/home/archbox/.local/pkg/usr/bin/<name>`). Passing the
  originally requested guest path for an overlay hit would point the loader
  at a non-existent primary file.
* The loader only execs ELF (via ld.so). A shebang script must therefore be
  exec'd as **its interpreter ELF**, with the script's **host** path as an
  argument (the guest runs without chroot — the interpreter opens the host
  path directly; a guest path would only survive behind the shim's partial
  prefix rewriting, which does not cover e.g. `/bin`).

Exact wiring (call `resolve` on a background dispatcher — it does blocking
file I/O; the object is stateless/thread-safe):

```kotlin
import com.archbox.resolver.GuestProgramResolver
import com.archbox.resolver.Resolution

// userArgs: the program's own arguments, WITHOUT argv[0] — execGuest's
// `args` parameter is argv[1..] (the loader supplies argv[0] itself).
fun launchGuestProgram(rootfs: File, guestPath: String, userArgs: List<String>, envPairs: Array<String>, fds: IntArray): Long {
    return when (val resolution = GuestProgramResolver.resolve(rootfs, guestPath).unwrapped()) {

        is Resolution.ElfAarch64 -> NativeLoader.execGuest(
            rootfsPath = rootfs.absolutePath,
            programAbsPathInGuest = resolution.execGuestPath, // NOT resolution.guestPath
            args = userArgs.toTypedArray(),
            envPairs = envPairs,
            stdinFd = fds[0], stdoutFd = fds[1], stderrFd = fds[2],
        )

        is Resolution.ScriptWithInterpreter -> NativeLoader.execGuest(
            rootfsPath = rootfs.absolutePath,
            programAbsPathInGuest = resolution.interpreterExecGuestPath,
            // Interpreter argv after argv[0], in exact order:
            //   interpGuestArgs… , scriptHost.absolutePath , userArgs…
            args = (resolution.interpGuestArgs + resolution.scriptHost.absolutePath + userArgs).toTypedArray(),
            envPairs = envPairs,
            stdinFd = fds[0], stdoutFd = fds[1], stderrFd = fds[2],
        )

        is Resolution.Error -> {
            // Do NOT call execGuest. resolution.error.messageRu is the RU text for UI/logs.
            onResolveError(resolution.error) // app-defined handler: log/show messageRu
            -1L
        }

        is Resolution.FoundInOverlay ->
            error("unwrapped() must have removed FoundInOverlay") // unreachable
    }
}
```

Mapping summary:

| `Resolution` (after `unwrapped()`) | `programAbsPathInGuest` | `args` passed to `execGuest` |
|---|---|---|
| `ElfAarch64` | `execGuestPath` | `userArgs` |
| `ScriptWithInterpreter` | `interpreterExecGuestPath` | `interpGuestArgs + scriptHost.absolutePath + userArgs` |
| `Error` | — (never call `execGuest`) | — |

Notes for the integrator:

* **Never match on `FoundInOverlay` directly** — call `.unwrapped()` first
  (above). The wrapper only records provenance; `ElfAarch64.fromOverlay` /
  `ScriptWithInterpreter.fromOverlay` carry the same flag on the inner value,
  and `execGuestPath` already contains the overlay spelling, so no special
  overlay branch is needed at exec time. A script in the primary rootfs whose
  interpreter lives in the overlay works unchanged:
  `interpreterExecGuestPath` is the overlay guest path.
* **Nested shebangs** (script → script → ELF) are flattened kernel-style:
  for `S0` (`#!/…/S1 -x`) → `S1` (`#!/bin/sh -e`) → ELF, `interpGuestArgs` is
  `["-e", "<host path of S1>", "-x"]`, so the ELF receives
  `[-e, S1-host-path, -x, S0-host-path, userArgs…]` — the same argv repeated
  Linux `binfmt_script` rewriting would produce. Single-level scripts (the
  normal case) get `interpGuestArgs == listOfNotNull(shebangArg)`.
* **`#!/usr/bin/env …` caveat:** resolves to the `env` ELF with
  `interpGuestArgs == ["python3"]` (etc.). `env` then has to exec the real
  interpreter itself — that nested guest `execve` is the loader's known
  limitation (the guest `PT_INTERP` host path does not exist on Android),
  not something the resolver can fix. The resolver's job — validate the
  interpreter exists, is confined, executable and AARCH64 — is done.
* **PATH lookups are the caller's job:** `resolve` takes guest-absolute
  paths only (by design). A bare `bash` must be searched by the launcher
  (`/usr/local/bin`, `/usr/bin`, `/bin`, overlay) before calling `resolve`.
* **Threading:** `resolve` blocks on file I/O — call it from
  `Dispatchers.IO` / a background thread, never the main thread. It holds no
  mutable state.

## Security invariants (do not weaken when integrating)

* `GuestPathNormalizer` is lexical only and **must not replace** the canonical
  confinement check: it cannot see symlinks. Both checks run, in that order,
  for the primary rootfs AND the overlay candidate.
* A dangling symlink whose canonical target is inside the rootfs falls
  through to the overlay/`NotFound`; one whose target escapes is
  `EscapesRootfs` immediately — no overlay probing of escaping links.
* Interpreter recursion re-runs the full pipeline (normalize → confine →
  exists/overlay → directory → executable → classify) at every level.
  Loop detection uses normalized guest paths, so `//a/../b` aliases of the
  same script are caught; depth is capped at 3 script levels regardless.

## Tests

`GuestProgramResolverTestMain` (in `src/test`) builds a simulated rootfs in a
temp dir (ELF header fixtures, usrmerge symlink `bin -> usr/bin`, overlay-only
tool, escape symlink, shebang loop `loop-a <-> loop-b`, over-deep chain,
wrong-arch / not-ELF / noexec fixtures) and prints `PASS`/`FAIL` per test.
No Gradle needed:

```powershell
kotlinc src/main/kotlin/com/archbox/resolver/*.kt src/test/kotlin/com/archbox/resolver/*.kt `
  -include-runtime -main-class com.archbox.resolver.GuestProgramResolverTestMain -d resolver-test.jar
java -jar resolver-test.jar
```

Symlink fixtures need a POSIX host (or Windows developer mode/admin);
the runner prints `SKIP` for those two tests instead of failing falsely.
Pseudo-fixtures note: only header bytes are fabricated — the resolver reads
nothing beyond the ELF header and the shebang line, by design.

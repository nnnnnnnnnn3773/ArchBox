# Terminal module (`com.archbox.terminal`) — integration

Minimal but real PTY terminal for the guest shell (M0/M3 level): a native
PTY/fork/exec bridge, a Kotlin session owning the master fd + child pid,
and a Compose view good enough for driving a shell. **No VT100 emulator**
(see Limitations) — full-screen apps are degraded until one lands.

## Files

| File | What |
|---|---|
| `native/pty.c` | JNI bridge → `libarchpty.so` |
| `native/CMakeLists.txt` | Self-contained CMake target `archpty` (`add_subdirectory` it) |
| `kotlin/com/archbox/terminal/NativePty.kt` | `external fun`s + `System.loadLibrary("archpty")` |
| `kotlin/com/archbox/terminal/TermSession.kt` | Master fd + pid owner, reader/waiter threads, `StateFlow`s |
| `kotlin/com/archbox/terminal/TerminalView.kt` | Compose UI, ANSI stripper, hidden-field input, extra-keys row |

Nothing here touches other modules or `D:\`; GuestSession keeps owning the
guest rootfs, loader/proot/chroot setup and process lifetime policy.

## Build integration

**CMake** (in the app module's `CMakeLists.txt`, or a wrapper one it points to):

```cmake
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../modules/terminal/native
                 ${CMAKE_CURRENT_BINARY_DIR}/archpty)
```

(Adjust the relative path to wherever `modules/terminal` sits in the repo;
`native/CMakeLists.txt` builds the `pty.c` next to it as target `archpty`.)

**Gradle** (app module):

```gradle
android {
    ndkVersion = "27.x"            // NDK 27
    defaultConfig {
        ndk { abiFilters "aarch64-v8a" }
        externalNativeBuild {
            cmake {
                arguments "-DANDROID_STL=c++_static"   // optional; C-only lib
            }
        }
    }
    externalNativeBuild {
        cmake {
            path "src/main/cpp/CMakeLists.txt"         // wrapper that add_subdirectory()s the above
            version "3.22.1+"
        }
    }
    sourceSets {                                        // pick ONE approach
        main { kotlin.srcDir("$rootDir/modules/terminal/kotlin") }
    }
    // ...or simply copy kotlin/com/archbox/terminal/*.kt into src/main/java.
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    // StateFlow/SharedFlow in TermSession (already pulled in transitively
    // by Compose UI, but declare it so this module's needs are explicit):
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
```

The Kotlin targets Compose BOM **2024.10.01+** (Compose 1.7.x). Only
`foundation` + `ui` are required — no Material3 dependency. No Android
permissions are needed for PTY use.

## JNI surface (`libarchpty.so`, class `com.archbox.terminal.NativePty`)

| Kotlin `external fun` | JNI symbol | Returns |
|---|---|---|
| `createPty(): Array<Any>?` | `Java_com_archbox_terminal_NativePty_createPty` | `[masterFd: Int, slaveName: String]` or null |
| `forkExecOnPty(masterFd, slaveName, argv, env, cwd): Int` | `…_forkExecOnPty` | pid > 0 once exec succeeded, else -1 (child reaped) |
| `writeMaster(fd, bytes): Int` | `…_writeMaster` | bytes written, -1 on error (EINTR retried in C) |
| `readMaster(fd, buffer): Int` | `…_readMaster` | >0 read; 0 EOF; -1 error (EIO-on-hangup counts as EOF for callers); -2 EINTR (retry) |
| `setWinsize(fd, rows, cols): Int` | `…_setWinsize` | 0 ok / -1 (`TIOCSWINSZ`; kernel sends SIGWINCH to fg group) |
| `getWinsize(fd): IntArray?` | `…_getWinsize` | `[rows, cols]` (`TIOCGWINSZ`) or null |
| `closeFd(fd): Int` | `…_closeFd` | 0 ok / -1 |
| `kill(pid, sig): Int` | `…_kill` | 0 ok / -1 |
| `waitPid(pid): Int` | `…_waitPid` | exit code, or `128+signo` if signalled, -1 on error — **blocking** |

`forkExecOnPty` in the child: close master copy → `setsid()` → open slave →
`ioctl(TIOCSCTTY)` → `dup2` slave to 0/1/2 → close all other fds → `chdir(cwd)`
→ `execvp(argv[0], argv)` with `env` (`"KEY=value"` entries) as the
environment. A CLOEXEC error pipe lets the parent return -1 (with the child
already reaped) instead of a pid for a process that is about to `_exit(126)`
because exec failed. `kill`/`waitPid` go slightly beyond the minimal list
above because `TermSession.close()`/`onExit` cannot be implemented without
them.

Call `NativePty.createPty()` → `setWinsize(master, rows, cols)` *before*
`forkExecOnPty(...)` if the shell's very first size query matters —
`TermSession` already does this for you.

## How GuestSession drives it

```kotlin
// Construct OFF the main thread: the constructor blocks until exec succeeds
// (normally ~instant, but it does syscall+exec work and starts threads).
val session = withContext(Dispatchers.IO) {
    TermSession(
        command = listOf("/bin/sh", "-l"),          // absolute path recommended
        cwd = guestRootfsDir.absolutePath,          // GuestSession's rootfs path
        rows = 24, cols = 80,
        onExit = { code ->                          // ← runs on the WAITER thread
            scope.launch(Dispatchers.Main) { onGuestExited(code) }
        },
    )
}

// UI: just drop the view in; it collects session.lines, auto-resizes the
// PTY from its measured size, and owns the soft keyboard.
@Composable fun GuestTerminal() {
    TerminalView(session = session, modifier = Modifier.fillMaxSize())
}

// Input from anywhere (key handling, buttons, paste helpers…):
session.sendInput("ls -la\r")     // exact bytes, no newline added for you
session.sendInput("\u0003")        // Ctrl-C
session.resize(rows = 40, cols = 120)
session.signal(TermSession.SIGINT)

// Teardown (idempotent; SIGHUP → SIGTERM → SIGKILL escalation):
withContext(Dispatchers.IO) { session.close() }
```

Lifecycle notes:

- `TermSession` construction throws `IllegalStateException` if PTY creation
  or exec fails (details in logcat under tag `archpty`); the master fd is
  closed on that path, nothing leaks.
- Keep exactly one `TermSession` per guest shell process. On guest exit,
  `onExit` fires once; a new shell = a new `TermSession`.
- This module does **not** set up namespaces, chroot or proot: the child is
  exec'd in the app's namespaces with `setsid` + controlling tty only. If
  the guest needs mount-namespace isolation, GuestSession must wrap the
  command (e.g. argv becomes the proot/loader invocation) — the PTY layer
  is agnostic to that.
- Default TERM is `xterm`, PATH `/usr/local/bin:/usr/bin:/bin`,
  HOME = `cwd`; caller-supplied `env` overrides per key. The app process's
  own environment is never inherited.

## Thread rules

| API | Thread |
|---|---|
| `TermSession(...)` constructor, `close()` | Any thread; blocks briefly (constructor: until exec; `close()`: ≤ ~1.6 s worst case). Prefer `Dispatchers.IO`. |
| Collect `lines` / `transcript` / `exitCode` | Main/UI thread — they are `StateFlow`s. |
| `sendInput` / `sendBytes` / `resize` / `signal` | Any thread. Writes are serialized in `TermSession`, so one call's bytes never interleave with another's. |
| `onExit` callback | **Internal waiter thread.** Never touch UI/ViewModel state directly; hop to `Dispatchers.Main` yourself. |
| `NativePty.readMaster` / `waitPid` | Reader / waiter threads only (they block). `TermSession` already runs both; don't call these from UI code. |
| `masterFd` | Owned by `TermSession`; closed exactly once internally (reader EOF or `close()`). Don't `closeFd` it externally. |

Internal threads are daemons named `archpty-reader-<pid>` /
`archpty-waiter-<pid>`. If a background grandchild keeps the slave open
after the shell exits, the reader thread may linger until that grandchild
closes it — the session object can still be dropped.

## Limitations (M0) and roadmap

- **No VT100/VT emulator.** `TerminalView` strips escape sequences
  (`AnsiStripper`: CSI/SGR/cursor/erase, OSC, DCS, charset switches) and
  renders the remaining text as plain lines. Colours, cursor addressing,
  alternate screen and scroll regions are discarded, so line-oriented
  shells work well but **vim/less/top/htop are degraded to a flat text
  stream** (text appears, layout does not). Roadmap: replace `TerminalView`
  rendering with a real VT emulator (e.g. an embedded parser feeding a text
  grid, keeping `TermSession` as the byte source) — `TermSession.lines`
  stays the fallback/M0 surface in the meantime. `TERM=xterm` is set, so
  guest apps *will* emit escapes; that is intentional and harmless.
- **Bounded scrollback:** transcript capped at 262,144 chars, oldest whole
  lines dropped. Heavy output (`seq`, `cat` of a big file) is lossy beyond
  the cap and line-splitting is O(transcript) per chunk — fine for a shell,
  not a log viewer.
- **Line discipline quirks:** `\r` restarts the current line, `\b`/DEL erase
  one char. Progress bars mostly work; anything relying on cursor-up or
  erase-in-line to redraw will leave stale text.
- **View:** always auto-scrolls to the newest line (no scroll-up
  stickiness), no text selection/copy/paste/search, no mouse reporting, no
  bracketed paste. Soft-keyboard input goes through a hidden field whose
  diffing approximates IME composition/selection edits; backspace right
  after Enter (buffer reset) is the known rough edge. Resize is estimated
  from measured pixels (13sp font, 0.6em advance) so cols/rows may be off
  by a cell or two on unusual densities — call `session.resize()` manually
  if GuestSession knows better.
- **Extra keys** cover Esc/Ctrl/Alt/Tab/Home/End/PgUp/PgDn/arrows with
  sticky Ctrl (`byte & 0x1f` for letters/`@`-`_`, `?`→DEL, space→NUL) and
  Alt (ESC prefix) modifiers applying to the next key. Function keys and
  keypad sequences are not sent.
- Invalid UTF-8 from the guest becomes U+FFFD. Multi-byte characters split
  across reads are handled by an incremental decoder.

## Quick sanity check

On device/emulator (aarch64): start the app, open a screen hosting
`TerminalView(session)`, and run `echo hello`, `ls`, `stty size` (after a
rotation/resize the reported size should change), Ctrl-C a `sleep 1000`,
then leave/close the screen and confirm `onExit` fired exactly once with
`129`/`130`/`143`-style codes on forced kills per the escalation in
`close()`.

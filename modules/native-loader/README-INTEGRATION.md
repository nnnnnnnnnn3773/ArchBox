# archloader — integration notes

Native JNI library (`libarchloader.so`) + LD_PRELOAD-style shim
(`libarchshim.so`) that run Arch Linux aarch64 programs PocketNT-style:
no `chroot`, the guest `ld-linux-aarch64.so.1` is invoked directly with
`--library-path <rootfs>/usr/lib:<rootfs>/lib`, and path/syscall friction
with Android is papered over by the shim and the seccomp trap skeleton.

| File | Role |
|---|---|
| `loader.c/.h` | JNI: `execGuest`, `killGuest`, `waitGuest`, `lastError` |
| `trap.c/.h` | seccomp `SECCOMP_RET_TRAP` filter + `SIGSYS` handler skeleton |
| `pathshim.c` | `open`/`openat`/`stat`/`access` path-prefix rewriter |
| `CMakeLists.txt` | `libarchloader.so` + `libarchshim.so`, `-O2`, arm64-v8a |

## Build (NDK r27)

```powershell
$ndk = "$env:LOCALAPPDATA\Android\Sdk\ndk\<your-ndk-27-dir>"
cmake -S . -B build/arm64-v8a `
  -DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake `
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 `
  -DCMAKE_BUILD_TYPE=Release
cmake --build build/arm64-v8a
```

Or via Gradle `externalNativeBuild { cmake { path "src/main/cpp/CMakeLists.txt";
version "3.22.1"; arguments "-DANDROID_STL=none" } }` with
`abiFilters "arm64-v8a"`. Pick `android-<minSdk>`; 26+ is recommended
(seccomp headers/policy).

Ship both `.so` files in the APK (`jniLibs/arm64-v8a/`). Only
`libarchloader.so` is `loadLibrary()`'d; `libarchshim.so` is loaded by the
guest dynamic linker via `LD_PRELOAD` (below) — **but** it must be linked
against the *guest* glibc for that to work: the file the NDK build above
produces is bionic-linked and the guest ld.so will refuse it (its
`libc.so`/`libdl.so` dependencies resolve to bionic sonames that do not
exist in the rootfs). Keep the NDK build as the compile check, and rebuild
`pathshim.c`+`trap.c` with an aarch64-linux-gnu (Arch/glibc sysroot)
toolchain for deployment. The sources use only POSIX + `dlsym` on purpose
so both builds work from the same files.

## Java API

The JNI class is `com.archbox.NativeLoader`. If your app package differs,
rename the class **and** the `Java_com_archbox_NativeLoader_*` symbols in
`loader.c` (or register your own via `RegisterNatives`); `JNI_OnLoad`
already registers methods reflectively for the documented class and falls
back to the named exports.

```java
package com.archbox;

public final class NativeLoader {
    static { System.loadLibrary("archloader"); }

    /** Returns guest pid > 0, or -1 (see lastError()). */
    public static native long execGuest(String rootfsPath,
            String programAbsPathInGuest, String[] args, String[] envPairs,
            int stdinFd, int stdoutFd, int stderrFd);

    /** 0 on success, -1 on error. Signals: android.system.OsConstants.SIGTERM etc. */
    public static native int killGuest(long pid, int sig);

    /** Decoded status: exit code, or 128+signal; -1 on error (e.g. ECHILD). */
    public static native int waitGuest(long pid);

    /** errno of the last failed call on this thread. */
    public static native int lastError();

    private NativeLoader() {}
}
```

Semantics:

* `rootfsPath` — absolute host path, e.g. `context.getFilesDir() + "/rootfs"`.
  Trailing slashes are normalised away.
* `programAbsPathInGuest` — absolute *guest* path, e.g. `"/usr/bin/myapp"`.
  It is executed as `<rootfs><program>` through the guest ld.so above, so
  the file must be an ELF aarch64 executable; a shebang script will not work.
* `args` — argv[1..] for the program (may be `null`). `null` elements are skipped.
* `envPairs` — `"KEY=value"` strings (may be `null`); later entries win.
  The loader then applies, in order: a minimal inherited whitelist
  (`LANG`, `LC_ALL`, `TZ`, `TERM`, `ARCHBOX_TRAP_LOG_FD`), your pairs, and
  defaults if still unset — `ARCHBOX_ROOT=<rootfs>` (always overwritten from
  `rootfsPath`), `PATH=<rootfs>/usr/bin:<rootfs>/bin:/usr/bin:/bin`,
  `LD_LIBRARY_PATH=<rootfs>/usr/lib:<rootfs>/lib`, `HOME=<rootfs>/root`.
  Everything else from the app environment is dropped deliberately.
* fds — pass `ParcelFileDescriptor.detachFd()` values or raw pipe fds.
  `-1` means `/dev/null` (stdin read-only, stdout/stderr write-only).
  Ownership stays with the caller: the loader `dup()`s them, so close your
  ends after `execGuest` returns. `execGuest` returns only after `execve`
  has succeeded **or** failed (error pipe), so `-1` means "guest never
  started"; a guest that starts and exits 127 is a `waitGuest` result.
* Threading: the fork child uses only async-signal-safe calls — all
  argv/envp/fd preparation happens pre-`fork()` in the parent. Safe to
  call under Android's malloc locks.

```java
String rootfs = getFilesDir() + "/rootfs";
ParcelFileDescriptor in  = ParcelFileDescriptor.open(new File("/dev/null"), MODE_READ_ONLY);
ParcelFileDescriptor out = ParcelFileDescriptor.open(logFile, MODE_READ_WRITE | MODE_CREATE);
String[] env = {
    "HOME=" + rootfs + "/root",
    "TERM=xterm-256color",
    // Only with a guest-glibc-linked shim build (see Build note):
    "LD_PRELOAD=" + getApplicationInfo().nativeLibraryDir + "/libarchshim.so",
    // Host socket dirs the guest must reach un-rewritten (colon-separated):
    "ARCHBOX_EXEMPT_PREFIX=/data/data/<pkg>/files/.wayland-rt:/tmp/.wayland-rt",
};
long pid = NativeLoader.execGuest(rootfs, "/usr/bin/myapp",
        new String[]{"--flag"}, env,
        in.detachFd(), out.detachFd(), out.detachFd());
if (pid < 0) { int e = NativeLoader.lastError(); /* errno */ }
else {
    int status = NativeLoader.waitGuest(pid); // blocks; call off the UI thread
}
```

## Shim behaviour (`libarchshim.so`)

For `open`/`openat`/`stat`/`access` with absolute paths, prefixes
`/etc /usr /var /home /tmp` are rewritten to `$ARCHBOX_ROOT` + path
(`/etc/hosts` → `<rootfs>/etc/hosts`). Relative paths and exact-boundary
matches only (`/etcetera` is untouched). Exempt, never rewritten:
anything under `$ARCHBOX_ROOT`, and anything starting with an entry of
`ARCHBOX_EXEMPT_PREFIX` (colon-separated, host paths — e.g. the Wayland
socket directory, which lives on the Android side). Its constructor also
reinstalls the seccomp trap (next section) when `ARCHBOX_ROOT` is set.

## Trap syscall table (`trap.c`)

Filter: `SECCOMP_RET_TRAP` for the starter set, `ALLOW` otherwise,
`KILL_PROCESS` for a non-aarch64 syscall arch. Handler logs
`nr + a0..a5 + ret` to `ARCHBOX_TRAP_LOG_FD` (default guest stderr) and
plants the fake return value in `x0`, skipping the `svc`.

| Syscall | Now (skeleton) | Intended final answer (TODO in `trap.c`) |
|---|---|---|
| `mount` | `-ENOSYS` | `0` fake success for guest-local tmpfs/proc/shmem under rootfs, `-EPERM` for host targets; never real |
| `umount2` | `-ENOSYS` | `0` if previously faked, else `-EINVAL` |
| `unshare` | `-ENOSYS` | `0` fake success for probed `NEWNS/NEWUSER/...` subsets, `-EINVAL` unsupported bits (note: fake ≠ isolation) |
| `pivot_root` | `-ENOSYS` | `-EINVAL/-EPERM` so tools fall back to path translation |
| `delete_module` | `-ENOSYS` | `-EPERM` |
| `init_module`, `finit_module` | `-ENOSYS` | `-EPERM`, never load |
| `kexec_load`, `kexec_file_load` | `-ENOSYS` | `-EPERM`, never kexec |
| `clone3` | `-ENOSYS` | stays `-ENOSYS` (known-safe: glibc/musl fall back to `clone()`); long-term emulate via `clone()` |
| `mknod`, `mknodat` | `-ENOSYS` | `-EPERM` for device nodes; placeholder file for FIFO/regular under rootfs/tmp |

Handler-survival caveat: **signal dispositions reset on `execve()`**, so
the loader's pre-exec handler dies when the guest ld.so starts; the filter
survives. The shim constructor reinstalls both inside the guest — that
only works when the shim is actually preloaded. Without it, the first
trapped syscall in the guest hits default `SIGSYS` and kills the guest.
Long-term, syscalls whose answer is a pure errno (clone3, module ops,
kexec) are better served by `SECCOMP_RET_ERRNO`, which needs no handler
and survives exec by itself.

## Risks

* **Android seccomp inheritance (the big one).** The zygote/platform
  policy is already stacked under ours in the app child. Filters compose
  by restrictiveness — `KILL_PROCESS > KILL_THREAD > TRAP > ERRNO >
  ALLOW` — so a syscall the platform policy *kills* on cannot be rescued
  by our `TRAP`, and one it traps reaches our handler only because the
  child copy's SIGSYS disposition is ours. Our handler replaces the
  platform crash handler **in the fork child only**; the app process is
  unaffected. Expect some starter syscalls to still die on a given
  Android build — test on device, per OEM/SELinux policy.
* **API 31+ (Android 12+).** Tighter app seccomp policy and W^X
  enforcement: code (including the guest ld.so and program files) must
  not sit in writable/noexec storage. App-private storage on some
  builds/OEMs is mounted `noexec` or SELinux-denied for `exec` of data
  files, and `targetSdk ≥ 29` blocks exec'ing writable files — the
  rootfs placement (and any extraction/`mprotect` dance) is the app's
  problem and the most likely field failure. The trap filter also only
  becomes reliable from about API 26; on older devices `arch_trap_install`
  degrades to a no-op (returns 1) and the guest runs untrapped.
* **No privileges, ever.** `mount`/`unshare`/`pivot_root`/module/kexec
  have no real implementation under `untrusted_app` SELinux and without
  `CAP_SYS_ADMIN`; the table above fakes or refuses them. Programs that
  *require* real namespaces will not work — that needs a supervisor
  design, not this skeleton.
* **Nested guest `execve` is broken.** A guest program that execs another
  guest binary uses the ELF `PT_INTERP` host path `/lib/ld-linux-...`,
  which does not exist on Android. The shim does not interpose `execve`
  (out of skeleton scope); guests must be single-program or self-exec via
  the rootfs ld.so explicitly.
* **Host leakage.** Without `chroot`, `/proc/self/*`, `/sys`, device nodes
  and `stat` on unrewritten prefixes expose the Android host filesystem.
  The shim rewrites only the five prefixes and four calls; `statx`,
  `fstatat*`, `openat2`, `accessx` etc. are not covered yet.
* **glibc vs bionic shim.** See Build note: an NDK-built (bionic)
  `libarchshim.so` will not load in the guest. Verify with
  `LD_DEBUG=libs` in `envPairs` while developing.

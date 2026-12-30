package com.archbox

/**
 * CONTRACT STUB -- staging only (modules/m3-probe2/ManualLoader.kt).
 *
 * This is the Kotlin-side JNI contract LoaderProbeManualActivity is
 * written against. It is EXPECTED, not final: when this probe was
 * staged, modules/m3-manualmap did not yet exist in the tree, so the
 * real ManualLoader signature is whatever the main session finalizes
 * together with the m3-manualmap native library. Full contract,
 * assumptions and the reconciliation checklist live in
 * README-RUNBOOK.md ("JNI contract") in this directory.
 *
 * Integrator rule:
 *  - If a real ManualLoader lands in app/src/main (com.archbox) with
 *    these exact signatures, DELETE this stub and copy only the probe
 *    activity -- do not let two ManualLoader definitions coexist.
 *  - If the finalized signature differs (parameter order/names, extra
 *    params such as cwd/groups, different wait/kill ownership, another
 *    library name), adjust THIS stub and the single execMapped call
 *    site in LoaderProbeManualActivity.runMapped() together, and
 *    update the README contract section to match.
 *
 * The shape mirrors NativeLoader (app/src/main/java/com/archbox/
 * NativeLoader.kt) method-for-method, plus fakeUid/fakeGid on the exec
 * entry -- manual mapping does not execve() the guest, so the fake
 * credentials are presented by the mapper instead of a setuid dance.
 */
object ManualLoader {
    init {
        // PLACEHOLDER library name -- must match the .so the m3-manualmap
        // build actually produces (e.g. libarchmanual.so -> "archmanual").
        // A mismatch surfaces as UnsatisfiedLinkError, which the probe
        // catches and logs as FAIL (never a crash loop).
        System.loadLibrary("archmanual")
    }

    /**
     * Manual-map [programAbsPathInGuest] from [rootfsPath] and run it.
     *
     * Assumed semantics (finalize with m3-manualmap):
     *  - [rootfsPath]: host-absolute path of the rootfs directory.
     *  - [programAbsPathInGuest]: guest-absolute program path
     *    ("/bin/true", "/usr/bin/bash"); the mapper resolves it inside
     *    the rootfs itself -- no host execve, no guest ld.so involved.
     *  - [args]: the program's own arguments WITHOUT argv[0]
     *    (mirrors NativeLoader.execGuest; bash gets ["-c", cmd]).
     *  - [envPairs]: "KEY=value" strings (no '=' = KEY with empty value).
     *  - [stdinFd]/[stdoutFd]/[stderrFd]: raw fds, dup()'d by the callee
     *    and never consumed (caller keeps ownership); fd < 0 = /dev/null.
     *  - [fakeUid]/[fakeGid]: credentials the guest observes (getuid/
     *    getgid/geteuid/getegid, and the identity libc shims derive).
     *    0/0 = fake root, which is exactly what this probe asserts.
     *
     * @return guest pid > 0 once the guest is running, or -1 when it
     *         never started (see [lastError]).
     */
    // Order must match map_load.c RegisterNatives fd overload:
    // (String, String, String[], String[], fakeUid, fakeGid, stdin, stdout, stderr)
    @JvmStatic
    external fun execMapped(
        rootfsPath: String,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        fakeUid: Int,
        fakeGid: Int,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
    ): Long

    /**
     * [execMapped] plus session setup in the child: `chdir([cwd])`
     * (empty = inherit) and, when [newSession], `setsid()` +
     * `TIOCSCTTY` on stdin. Used by the PTY terminal (TermSession) so
     * the guest shell gets a controlling terminal with job control.
     */
    @JvmStatic
    external fun execMappedSession(
        rootfsPath: String,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        fakeUid: Int,
        fakeGid: Int,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
        cwd: String,
        newSession: Boolean,
    ): Long

    /** open(2) passthrough returning a raw fd (for PTY slave fds). */
    @JvmStatic
    external fun openPath(path: String, flags: Int): Int

    /** close(2) passthrough for raw fds from [openPath]. */
    @JvmStatic
    external fun closePath(fd: Int): Int

    /** kill(pid, sig). Returns 0 on success, -1 on error (see [lastError]). */
    @JvmStatic
    external fun killGuest(pid: Long, sig: Int): Int

    /**
     * Blocking waitpid-equivalent for a mapped guest.
     * @return decoded status (exit code 0..255, or 128+signal), or -1 on error.
     */
    @JvmStatic
    external fun waitGuest(pid: Long): Int

    /** Last errno recorded by the calls above (thread-local). */
    @JvmStatic
    external fun lastError(): Int
}

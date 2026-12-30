package com.archbox.terminal

/**
 * JNI bridge to the guest PTY exec entry point in `pty_guest.c`
 * (`libarchptyguest.so` standalone, or merged into `libarchpty.so`).
 *
 * Unlike [NativePty.forkExecOnPty] - which execs `argv[0]` directly on
 * the host - [forkExecGuestOnPty] execs the *guest's* dynamic linker
 * with the guest program as its argument:
 *
 * ```
 * <rootfs>/lib/ld-linux-aarch64.so.1 --library-path \
 *     <rootfs>/usr/lib:<rootfs>/lib <rootfs><guestProgramAbsPath> <args...>
 * ```
 *
 * The PTY plumbing around it (create/read/write/resize/wait) is unchanged
 * and still lives in [NativePty] / [TermSession]: call `createPty()` +
 * `setWinsize()` from there first, then this exec. [TermSession] takes a
 * launcher lambda for exactly that swap - see README-INTEGRATION.md.
 */
object GuestPtyLauncher {

    init {
        // Standalone libarchptyguest.so first; if this .so was merged into
        // libarchpty instead (see README CMake option B), fall back to it.
        // System.loadLibrary on an already-loaded library is a no-op.
        try {
            System.loadLibrary("archptyguest")
        } catch (e: UnsatisfiedLinkError) {
            System.loadLibrary("archpty")
        }
    }

    /**
     * Forks and execs the guest program under the guest ld-linux on the
     * slave named [slaveName], mirroring `NativePty.forkExecOnPty`
     * (child: close master, `setsid`, `TIOCSCTTY`, `dup2` to 0/1/2,
     * close other fds, `chdir`, optional weak-symbol `guestTrapInstall()`
     * hook if linked, `execve`).
     *
     * @param rootfsPath absolute *host* path of the guest rootfs, e.g.
     * `/data/data/com.archbox/files/rootfs` (trailing `/`s are stripped in C).
     * @param guestProgramAbsPath absolute path *inside* the guest, must
     * start with `/`, e.g. `/usr/bin/bash`. The guest's `argv[0]` is
     * synthesised by ld-linux from `<rootfsPath><guestProgramAbsPath>`;
     * [args] therefore excludes it (e.g. `arrayOf("-l")` for a login shell).
     * @param env `"KEY=value"` entries; empty = empty environment. (The
     * `TERM`/`PATH`/`HOME` defaults are [TermSession]'s job, applied before
     * the launcher lambda is invoked - see README.)
     * @param cwdHostPath host directory for the child before exec;
     * empty = inherit. This is not a guest cwd: without a namespace/chroot
     * layer the guest sees host paths (see README limitations).
     * @return child pid (> 0) once exec succeeded, or -1 on any failure
     * (child already reaped, no zombie; details in logcat tag `archpty`).
     */
    external fun forkExecGuestOnPty(
        masterFd: Int,
        slaveName: String,
        rootfsPath: String,
        guestProgramAbsPath: String,
        args: Array<String>,
        env: Array<String>,
        cwdHostPath: String,
    ): Int

    /**
     * Convenience wrapper over [forkExecGuestOnPty] for callers that
     * already hold lists/a map: validates and normalises via
     * [GuestArgvBuilder], then passes the spec's (normalised) rootfs /
     * guest program and the [args]/[env] arrays through unchanged.
     */
    fun forkExecGuest(
        masterFd: Int,
        slaveName: String,
        rootfsPath: String,
        guestProgramAbsPath: String,
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        cwdHostPath: String = "",
    ): Int {
        val spec = GuestArgvBuilder.build(
            rootfsPath = rootfsPath,
            guestProgramAbsPath = guestProgramAbsPath,
            args = args,
            env = env,
            cwdHostPath = cwdHostPath,
        )
        return forkExecGuestOnPty(
            masterFd = masterFd,
            slaveName = slaveName,
            rootfsPath = spec.rootfsPath,
            guestProgramAbsPath = spec.guestProgramAbsPath,
            args = spec.argsArray(),
            env = spec.envArray(),
            cwdHostPath = spec.cwdHostPath,
        )
    }
}

/**
 * Pure-Kotlin mirror of the argv construction in `pty_guest.c`.
 *
 * The C side is the single source of truth at exec time (it rebuilds the
 * argv from rootfs + guest program + args); this builder exists so call
 * sites can validate/normalise/log the exact layout beforehand, and so
 * the layout is unit-testable on the host JVM - this object loads no
 * native library and touches no Android API.
 *
 * Normalisation mirrors C: trailing `/`s are stripped from the rootfs
 * (root `/` stays `/`), the ld-linux path is
 * `<rootfs>/lib/ld-linux-aarch64.so.1`, the library path is
 * `<rootfs>/usr/lib:<rootfs>/lib`, and the guest program host path is
 * `<rootfs><guestProgramAbsPath>`. No other path massage: `.`/`..`
 * segments and duplicate slashes inside the guest program path are
 * passed through literally (the kernel resolves them at exec/open).
 *
 * [build]'s `env` defaults to nothing: TERM/PATH/HOME are *not* invented
 * here - [TermSession] already merges those underneath caller entries
 * before invoking its launcher lambda, and the lambda forwards that
 * array (see README-INTEGRATION.md).
 *
 * Unit-test style examples (host JVM, JUnit5 - kept as comments by design,
 * there is no test source set for this staging module):
 *
 * ```kotlin
 * // @Test
 * // fun `login bash gets ld-linux argv with synthesised argv0`() {
 * //     val spec = GuestArgvBuilder.build(
 * //         rootfsPath = "/data/data/com.archbox/files/rootfs",
 * //         guestProgramAbsPath = "/usr/bin/bash",
 * //         args = listOf("-l"),
 * //         env = mapOf("TERM" to "xterm"),
 * //     )
 * //     assertArrayEquals(
 * //         arrayOf(
 * //             "/data/data/com.archbox/files/rootfs/lib/ld-linux-aarch64.so.1",
 * //             "--library-path",
 * //             "/data/data/com.archbox/files/rootfs/usr/lib:" +
 * //                 "/data/data/com.archbox/files/rootfs/lib",
 * //             "/data/data/com.archbox/files/rootfs/usr/bin/bash",
 * //             "-l",
 * //         ),
 * //         spec.argvArray(),
 * //     )
 * //     assertArrayEquals(arrayOf("TERM=xterm"), spec.envArray())
 * // }
 *
 * // @Test
 * // fun `trailing slash on rootfs is stripped, root stays root`() {
 * //     val slashed = GuestArgvBuilder.build("/srv/rootfs/", "/bin/sh")
 * //     val plain = GuestArgvBuilder.build("/srv/rootfs", "/bin/sh")
 * //     assertEquals(plain, slashed)
 * //     val root = GuestArgvBuilder.build("/", "/bin/sh")
 * //     assertEquals("/lib/ld-linux-aarch64.so.1", root.ldLinuxPath)
 * //     assertEquals("/usr/lib:/lib", root.libraryPath)
 * //     assertEquals("/bin/sh", root.guestProgramHostPath)
 * // }
 *
 * // @Test
 * // fun `relative guest program or rootfs is rejected`() {
 * //     assertThrows(IllegalArgumentException::class.java) {
 * //         GuestArgvBuilder.build("rootfs", "/bin/sh")
 * //     }
 * //     assertThrows(IllegalArgumentException::class.java) {
 * //         GuestArgvBuilder.build("/srv/rootfs", "bin/sh")
 * //     }
 * //     assertThrows(IllegalArgumentException::class.java) {
 * //         GuestArgvBuilder.build("/srv/rootfs", "/")
 * //     }
 * // }
 * ```
 */
object GuestArgvBuilder {

    /** Guest ld-linux location inside the rootfs (fixed by design). */
    const val LD_LINUX_IN_GUEST = "/lib/ld-linux-aarch64.so.1"

    /** ld-linux option carrying [GuestExecSpec.libraryPath]. */
    const val LIBRARY_PATH_OPT = "--library-path"

    /**
     * Immutable result of [build]. [argv] is the full host argv for
     * `execve(ldLinuxPath, argv, env)` exactly as `pty_guest.c` builds
     * it - note the C side rebuilds it from [rootfsPath] /
     * [guestProgramAbsPath] / [args], so [argv] is for validation,
     * logging and tests, not something to hand to `forkExecOnPty`.
     */
    data class GuestExecSpec(
        /** Rootfs host path, trailing `/`s stripped (`"/"` for host root). */
        val rootfsPath: String,
        /** Guest program absolute path, as passed (must start with `/`). */
        val guestProgramAbsPath: String,
        /** `<rootfs>/lib/ld-linux-aarch64.so.1`. */
        val ldLinuxPath: String,
        /** `<rootfs><guestProgramAbsPath>` - ld-linux's program argument. */
        val guestProgramHostPath: String,
        /** `<rootfs>/usr/lib:<rootfs>/lib`. */
        val libraryPath: String,
        /** `[ldLinuxPath, --library-path, libraryPath, guestProgramHostPath, args...]`. */
        val argv: List<String>,
        /** Guest args only (excludes the guest `argv[0]`), in order. */
        val args: List<String>,
        /** `"KEY=value"` entries in the input map's iteration order. */
        val env: List<String>,
        /** Host cwd for the child before exec; empty = inherit. */
        val cwdHostPath: String = "",
    ) {
        fun argvArray(): Array<String> = argv.toTypedArray()
        fun argsArray(): Array<String> = args.toTypedArray()
        fun envArray(): Array<String> = env.toTypedArray()
    }

    /**
     * Builds (and validates) the guest exec spec for [rootfsPath] +
     * [guestProgramAbsPath]. Validation mirrors what `pty_guest.c`
     * rejects, plus NUL checks: a `'\u0000'` inside an arg/env entry
     * would not survive the JNI modified-UTF-8 → C string path intact.
     *
     * @throws IllegalArgumentException on a relative/empty rootfs, a
     * relative or bare-`"/"` guest program, any NUL, or a malformed
     * env key (empty, or containing `=`/NUL).
     */
    fun build(
        rootfsPath: String,
        guestProgramAbsPath: String,
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        cwdHostPath: String = "",
    ): GuestExecSpec {
        require(rootfsPath.startsWith("/")) {
            "rootfsPath must be an absolute host path, was \"$rootfsPath\""
        }
        require(guestProgramAbsPath.startsWith("/") && guestProgramAbsPath.length > 1) {
            "guestProgramAbsPath must be an absolute guest path other than \"/\", " +
                "was \"$guestProgramAbsPath\""
        }
        require('\u0000' !in rootfsPath && '\u0000' !in guestProgramAbsPath &&
            '\u0000' !in cwdHostPath) { "paths must not contain NUL" }
        require(args.all { '\u0000' !in it }) { "args must not contain NUL" }
        for ((key, value) in env) {
            require(key.isNotEmpty() && '=' !in key && '\u0000' !in key) {
                "bad env key \"$key\""
            }
            require('\u0000' !in value) { "env value for \"$key\" must not contain NUL" }
        }

        val root = rootfsPath.trimEnd('/').ifEmpty { "/" }
        val ldLinuxPath = joinRootfs(root, LD_LINUX_IN_GUEST)
        val libraryPath = joinRootfs(root, "/usr/lib") + ":" + joinRootfs(root, "/lib")
        val guestProgramHostPath = joinRootfs(root, guestProgramAbsPath)
        val argv = listOf(ldLinuxPath, LIBRARY_PATH_OPT, libraryPath, guestProgramHostPath) + args

        return GuestExecSpec(
            rootfsPath = root,
            guestProgramAbsPath = guestProgramAbsPath,
            ldLinuxPath = ldLinuxPath,
            guestProgramHostPath = guestProgramHostPath,
            libraryPath = libraryPath,
            argv = argv,
            args = args.toList(),
            env = env.entries.map { "${it.key}=${it.value}" },
            cwdHostPath = cwdHostPath,
        )
    }

    /** `<root><suffixAbs>` with host root `/` yielding the suffix unchanged. */
    private fun joinRootfs(root: String, suffixAbs: String): String =
        if (root == "/") suffixAbs else root + suffixAbs
}

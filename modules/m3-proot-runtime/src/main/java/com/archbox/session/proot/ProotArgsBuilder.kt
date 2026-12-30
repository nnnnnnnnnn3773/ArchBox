package com.archbox.session.proot

import java.io.File

/**
 * One proot bind, rendered as a `--bind=...` argument.
 *
 * [hostPath] is an absolute POSIX host path (`/dev`, `<filesDir>/.wayland-rt`, ...).
 * [guestPath] is the absolute path the guest sees; `null` (or equal to [hostPath])
 * renders the proot short form `--bind=<path>`, meaning host path == guest path.
 *
 * `:` is the host:guest separator in proot's grammar, so a colon (or NUL) in either
 * path is rejected at construction instead of silently producing a broken argv.
 */
data class ProotBind(
    val hostPath: String,
    val guestPath: String? = null,
) {
    /** Guest-visible target: explicit [guestPath], or [hostPath] in short form. */
    val effectiveGuestPath: String get() = guestPath ?: hostPath

    init {
        require(hostPath.startsWith("/")) { "bind hostPath must be absolute: '$hostPath'" }
        require(!hostPath.contains('\u0000') && !hostPath.contains(':')) {
            "bind hostPath must not contain NUL or ':' (proot --bind separator): '$hostPath'"
        }
        if (guestPath != null) {
            require(guestPath.startsWith("/")) { "bind guestPath must be absolute: '$guestPath'" }
            require(!guestPath.contains('\u0000') && !guestPath.contains(':')) {
                "bind guestPath must not contain NUL or ':': '$guestPath'"
            }
        }
    }

    fun toArg(): String =
        if (guestPath == null || guestPath == hostPath) "--bind=$hostPath"
        else "--bind=$hostPath:$guestPath"

    companion object {
        /** Short-form bind: same absolute path on host and guest (`--bind=/dev`). */
        fun at(path: String): ProotBind = ProotBind(hostPath = path)

        /** Explicit host -> guest bind (`--bind=<host>:<guest>`). */
        fun bind(hostPath: String, guestPath: String): ProotBind =
            ProotBind(hostPath = hostPath, guestPath = guestPath)
    }
}

/**
 * Pure builder for the proot command line run by `ProotGuestLauncher`.
 *
 * No Android APIs, no I/O, no process handling: same inputs -> same argv list, so
 * every rule is unit-testable on any JVM. All paths in the String-based core API
 * are POSIX absolute paths (the device filesystem); the [File] overloads are thin
 * delegates converting `absolutePath` with separators normalised to `/` (correct on Android/Linux; on a Windows
 * host JVM a [File] path looks like `C:\...`, so host-side tests should use the
 * String core).
 *
 * proot has no `--env KEY=VAL` options, so guest environment travels two ways
 * (CronyX Guest-mode pattern, implemented by the launcher):
 * 1. the `ProcessBuilder` environment of the proot process itself, and
 * 2. `/usr/bin/env KEY=VAL ... <program>` as the first guest argv inside proot
 *    (see [buildCommand] — channel 2 is built here, channel 1 is the launcher's).
 * Channel 2 wins: `/usr/bin/env` applies its pairs over the inherited environment
 * before resolving/executing the program.
 *
 * The environment handed to [buildCommand] is expected to be guest-ready already:
 * call [rewriteEnvForGuest] first to translate host-side values produced by
 * `GuestEnv.build()` (rootfs-prefixed `HOME`/`TMPDIR`, host `XDG_RUNTIME_DIR`)
 * into guest-view paths. [buildCommand] itself never rewrites values.
 *
 * Examples (device/Linux path semantics; `rootfs` =
 * `/data/data/com.archbox.app/files/rootfs` below):
 *
 * Default binds only — wayland dir bound onto the guest runtime dir:
 * ```
 * val binds = ProotArgsBuilder.defaultBinds(
 *     waylandRuntimeDirPath = "/data/data/com.archbox.app/files/.wayland-rt",
 * )
 * binds.map { it.toArg() } == listOf(
 *     "--bind=/dev", "--bind=/proc", "--bind=/sys",
 *     "--bind=/data/data/com.archbox.app/files/.wayland-rt:/run/user/1000",
 * )
 * ```
 *
 * Full command for an interactive shell (env already guest-ready):
 * ```
 * val cmd = ProotArgsBuilder.buildCommand(
 *     prootBinaryPath = "/data/data/com.archbox.app/lib/arm64/libproot.so",
 *     rootfsPath = "/data/data/com.archbox.app/files/rootfs",
 *     binds = binds,
 *     guestCwd = "/home/archbox",
 *     argv = listOf("/bin/bash", "-l", "-i"),
 *     env = linkedMapOf(
 *         "PATH" to "/usr/local/bin:/usr/bin:/bin",
 *         "HOME" to "/home/archbox",
 *         "XDG_RUNTIME_DIR" to "/run/user/1000",
 *     ),
 * )
 * cmd == listOf(
 *     "/data/data/com.archbox.app/lib/arm64/libproot.so",
 *     "--rootfs=/data/data/com.archbox.app/files/rootfs",
 *     "--cwd=/home/archbox",
 *     "--bind=/dev", "--bind=/proc", "--bind=/sys",
 *     "--bind=/data/data/com.archbox.app/files/.wayland-rt:/run/user/1000",
 *     "--kill-on-exit",
 *     "/usr/bin/env",
 *     "PATH=/usr/local/bin:/usr/bin:/bin", "HOME=/home/archbox",
 *     "XDG_RUNTIME_DIR=/run/user/1000",
 *     "/bin/bash", "-l", "-i",
 * )
 * ```
 *
 * Bare program names are NOT resolved here: `listOf("pacman", "-Syu")` stays bare
 * and `/usr/bin/env` inside the guest resolves it against the guest `PATH` from
 * the env pairs (that is also why shebang scripts work under proot, unlike the
 * manual-map loader — UNVERIFIED on device, see README-INTEGRATION.md).
 *
 * cwd translation (host path under the rootfs -> guest-absolute path):
 * ```
 * ProotArgsBuilder.toGuestPath(rootfs, "/data/data/com.archbox.app/files/rootfs/home/archbox")
 *     == "/home/archbox"
 * ProotArgsBuilder.toGuestPath(rootfs, "/data/data/com.archbox.app/files/rootfs") == "/"
 * ProotArgsBuilder.toGuestPath(rootfs, "/data/data/com.archbox.app/files/.wayland-rt")
 *     // throws IllegalArgumentException: not under rootfs
 * ```
 *
 * Env rewrite of a `GuestEnv.build()`-shaped map (order preserved):
 * ```
 * val rewritten = ProotArgsBuilder.rewriteEnvForGuest(
 *     rootfsPath = "/data/data/com.archbox.app/files/rootfs",
 *     env = linkedMapOf(
 *         "HOME" to "/data/data/com.archbox.app/files/rootfs/home/archbox",
 *         "TMPDIR" to "/data/data/com.archbox.app/files/rootfs/tmp",
 *         "ARCHBOX_ROOT" to "/data/data/com.archbox.app/files/rootfs",
 *         "PATH" to "/usr/local/bin:/usr/bin:/bin",
 *         "XDG_RUNTIME_DIR" to "/data/data/com.archbox.app/files/.wayland-rt",
 *         "WAYLAND_DISPLAY" to "wayland-0",
 *     ),
 *     waylandRuntimeDirPath = "/data/data/com.archbox.app/files/.wayland-rt",
 * )
 * rewritten["HOME"] == "/home/archbox"
 * rewritten["TMPDIR"] == "/tmp"
 * rewritten["ARCHBOX_ROOT"] == "/"
 * rewritten["PATH"] == "/usr/local/bin:/usr/bin:/bin"      // untouched: not under rootfs
 * rewritten["XDG_RUNTIME_DIR"] == "/run/user/1000"          // bind target, not rootfs-strip
 * rewritten["WAYLAND_DISPLAY"] == "wayland-0"               // a name, not a path
 * ```
 */
object ProotArgsBuilder {

    /** Guest program used to inject env pairs; absolute guest path (coreutils `env`). */
    const val DEFAULT_ENV_EXE = "/usr/bin/env"

    /** Default guest-visible location of the host Wayland runtime dir bind. */
    const val DEFAULT_WAYLAND_GUEST_DIR = "/run/user/1000"

    /** Guest `/tmp` path used when [defaultBinds] gets an explicit tmp bind host. */
    const val GUEST_TMP_DIR = "/tmp"

    /**
     * The bind set mirroring CronyX Guest mode:
     * - host `/dev`, `/proc`, `/sys` bound at the same guest paths (short form).
     *   `/dev` exposes the Android device nodes (Binder/GPU/input) the guest
     *   needs; same-uid app only, no extra privilege is granted by the bind.
     * - optionally the host Wayland runtime dir (`<filesDir>/.wayland-rt`, created
     *   by the host compositor) bound to [waylandGuestDir] (`/run/user/1000`), with
     *   [rewriteEnvForGuest] rewriting `XDG_RUNTIME_DIR` to the same guest dir.
     * - optionally an explicit host tmp dir bound to guest `/tmp` ([GUEST_TMP_DIR]).
     *   Default is *no* tmp bind: guest `/tmp` already resolves into
     *   `<rootfs>/tmp` through `--rootfs`, and `TMPDIR` is rewritten to `/tmp`.
     *
     * Order is significant only for humans (binds must not overlap — enforced in
     * [buildCommand]); proot applies the first matching bind, so keep specific
     * binds after the generic `/dev|/proc|/sys` ones and never re-bind a target.
     */
    fun defaultBinds(
        waylandRuntimeDirPath: String? = null,
        tmpBindHostPath: String? = null,
        waylandGuestDir: String = DEFAULT_WAYLAND_GUEST_DIR,
    ): List<ProotBind> {
        val binds = mutableListOf(
            ProotBind.at("/dev"),
            ProotBind.at("/proc"),
            ProotBind.at("/sys"),
        )
        waylandRuntimeDirPath
            ?.takeIf { it.isNotBlank() }
            ?.let { binds += ProotBind.bind(normalizeAbsPath(it), waylandGuestDir) }
        tmpBindHostPath
            ?.takeIf { it.isNotBlank() }
            ?.let { binds += ProotBind.bind(normalizeAbsPath(it), GUEST_TMP_DIR) }
        return binds
    }

    /** [File] convenience for [defaultBinds]: paths taken via `absolutePath` verbatim. */
    fun defaultBinds(
        waylandRuntimeDir: File?,
        tmpBindHost: File?,
        waylandGuestDir: String = DEFAULT_WAYLAND_GUEST_DIR,
    ): List<ProotBind> = defaultBinds(
        waylandRuntimeDirPath = waylandRuntimeDir?.let { posixPath(it) },
        tmpBindHostPath = tmpBindHost?.let { posixPath(it) },
        waylandGuestDir = waylandGuestDir,
    )

    /**
     * Lexically normalises an absolute POSIX path: collapses duplicate slashes
     * and `.`/`..` segments (`..` clamps at `/`), drops any trailing slash.
     * No symlink resolution and no I/O — `/` normalises to `/`.
     *
     * @throws IllegalArgumentException if [path] is not absolute or contains NUL.
     */
    fun normalizeAbsPath(path: String): String {
        require(!path.contains('\u0000')) { "path must not contain NUL: '$path'" }
        require(path.startsWith("/")) { "path must be absolute (POSIX): '$path'" }
        val segments = mutableListOf<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit // duplicate slash or current-dir: skip
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex) // clamp at root
                else -> segments.add(segment)
            }
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    /**
     * Translates a host path under [rootfsPath] to its guest-absolute view:
     * `<rootfs>/home/archbox` -> `/home/archbox`, the rootfs itself -> `/`.
     * Lexical only (see [normalizeAbsPath]).
     *
     * @throws IllegalArgumentException if [hostPath] is not under [rootfsPath]
     *   (e.g. the host `<filesDir>/.wayland-rt` dir — that one is bind-mounted,
     *   not rootfs-relative, and must never become a guest cwd).
     */
    fun toGuestPath(rootfsPath: String, hostPath: String): String {
        val root = normalizeAbsPath(rootfsPath)
        val host = normalizeAbsPath(hostPath)
        return guestPathOrNull(root, host)
            ?: throw IllegalArgumentException(
                "host path '$hostPath' is not under rootfs '$rootfsPath': " +
                    "guest cwd must be a host path inside the rootfs (or null)"
            )
    }

    /** [File] convenience for [toGuestPath]. */
    fun toGuestPath(rootfs: File, hostPath: File): String =
        toGuestPath(posixPath(rootfs), posixPath(hostPath))

    /** Guest view of [hostPath] under an already-normalised [rootNormalized], or null. */
    private fun guestPathOrNull(rootNormalized: String, hostNormalized: String): String? {
        if (hostNormalized == rootNormalized) return "/"
        if (rootNormalized == "/") return hostNormalized // every abs path is under "/"
        val prefix = "$rootNormalized/"
        if (!hostNormalized.startsWith(prefix)) return null
        return "/" + hostNormalized.removePrefix(prefix)
    }

    /**
     * Rewrites a host-shaped env map (as produced by `GuestEnv.build()`) into the
     * guest view proot should expose. Order of entries is preserved.
     *
     * Rules, per value:
     * 1. `XDG_RUNTIME_DIR`: if it lexically equals [waylandRuntimeDirPath], it
     *    becomes [waylandGuestDir] — the guest side of the Wayland bind. This is
     *    the same host-path exemption the manual loader relies on, expressed as
     *    a bind + rewrite instead of a verbatim pass-through. Any other
     *    `XDG_RUNTIME_DIR` value is left alone by this rule (rule 2 may still
     *    rootfs-strip it if it happens to sit under the rootfs).
     * 2. Rootfs strip (when [stripRootfsPrefix]): every `:`-separated segment
     *    that is an absolute path under the rootfs is replaced by its guest
     *    view (`HOME`, `TMPDIR`, `ARCHBOX_ROOT`, path-list entries, ...).
     *    Segments not under the rootfs — guest paths like `PATH`, names like
     *    `WAYLAND_DISPLAY=wayland-0`, host paths outside the rootfs — pass
     *    through verbatim.
     *
     * Note the pairing obligation: rewriting `XDG_RUNTIME_DIR` to
     * [waylandGuestDir] only works if the caller also added the matching bind
     * (see [defaultBinds]); without the bind the guest socket path won't exist.
     *
     * @throws IllegalArgumentException on blank/`=`/NUL env keys or NUL values
     *   (same validation as the manual-map adapter).
     */
    fun rewriteEnvForGuest(
        rootfsPath: String,
        env: Map<String, String>,
        waylandRuntimeDirPath: String? = null,
        waylandGuestDir: String = DEFAULT_WAYLAND_GUEST_DIR,
        stripRootfsPrefix: Boolean = true,
    ): Map<String, String> {
        validateEnv(env)
        val root = normalizeAbsPath(rootfsPath)
        val waylandHost = waylandRuntimeDirPath
            ?.takeIf { it.isNotBlank() }
            ?.let { normalizeAbsPath(it) }
        val waylandGuest = normalizeAbsPath(waylandGuestDir)
        val rewritten = linkedMapOf<String, String>()
        for ((key, value) in env) {
            rewritten[key] = when {
                key == "XDG_RUNTIME_DIR" && waylandHost != null &&
                    value.startsWith("/") && normalizeAbsPath(value) == waylandHost ->
                    waylandGuest

                stripRootfsPrefix && value.contains('/') ->
                    value.split(':').joinToString(":") { segment ->
                        if (segment.startsWith("/")) {
                            guestPathOrNull(root, normalizeAbsPath(segment)) ?: segment
                        } else {
                            segment
                        }
                    }

                else -> value
            }
        }
        return rewritten
    }

    /**
     * Assembles the full proot argv (binary first, ready for `ProcessBuilder`):
     *
     * ```
     * <prootBinary> --rootfs=<rootfs> --cwd=<guestCwd> [--bind=...]* [--kill-on-exit]
     *               [--loader=<loader>] <envExe> KEY=VAL... <argv...>
     * ```
     *
     * - `--cwd` is a *guest*-absolute path; translate host cwds with [toGuestPath].
     * - `--kill-on-exit` (default on): proot kills the traced guest when proot
     *   itself exits, so `kill(9)` against the proot pid cannot orphan a
     *   detached tracee. Part of upstream proot; UNVERIFIED for the bundled
     *   Termux/DroidDeck build — check `proot --help` on device (README).
     * - `--loader` is emitted only when [useLoaderArg] is true. Default false:
     *   proot normally finds its loader next to the binary (both live in
     *   `nativeLibraryDir`), and an unknown `--loader` option on a build without
     *   it would fail the exec outright. The launcher always also exports the
     *   loader path via the `PROOT_LOADER` environment variable (UNVERIFIED
     *   whether the bundled build honours it — harmless if ignored).
     * - [env] pairs are emitted verbatim, in map order, after [envExe]; pass the
     *   output of [rewriteEnvForGuest] for guest-ready values.
     *
     * @throws IllegalArgumentException on empty/blank [argv], `[0]` blank, NULs
     *   anywhere, invalid env keys, relative paths, duplicate bind guest
     *   targets, or [useLoaderArg] without a [loaderPath].
     */
    fun buildCommand(
        prootBinaryPath: String,
        rootfsPath: String,
        binds: List<ProotBind>,
        guestCwd: String = "/",
        argv: List<String>,
        env: Map<String, String>,
        envExe: String = DEFAULT_ENV_EXE,
        loaderPath: String? = null,
        useLoaderArg: Boolean = false,
        killOnExit: Boolean = true,
    ): List<String> {
        require(prootBinaryPath.startsWith("/")) {
            "prootBinaryPath must be absolute: '$prootBinaryPath'"
        }
        require(!prootBinaryPath.contains('\u0000')) { "prootBinaryPath must not contain NUL" }
        require(argv.isNotEmpty()) { "argv must not be empty" }
        require(argv[0].isNotBlank()) { "argv[0] must not be blank" }
        for ((index, arg) in argv.withIndex()) {
            require(!arg.contains('\u0000')) { "argv[$index] must not contain NUL" }
        }
        validateEnv(env)
        require(envExe.startsWith("/")) { "envExe must be an absolute guest path: '$envExe'" }
        require(!envExe.contains('\u0000')) { "envExe must not contain NUL" }
        require(guestCwd.startsWith("/")) { "guestCwd must be absolute (guest view): '$guestCwd'" }
        require(!guestCwd.contains('\u0000')) { "guestCwd must not contain NUL" }
        val guestTargets = binds.map { it.effectiveGuestPath }
        require(guestTargets.size == guestTargets.toSet().size) {
            "duplicate bind guest targets (later bind would shadow earlier): $guestTargets"
        }
        if (useLoaderArg) {
            require(!loaderPath.isNullOrBlank()) {
                "useLoaderArg=true requires a loaderPath"
            }
            require(loaderPath.startsWith("/")) { "loaderPath must be absolute: '$loaderPath'" }
        }

        val command = mutableListOf<String>()
        command += prootBinaryPath
        command += "--rootfs=${normalizeAbsPath(rootfsPath)}"
        command += "--cwd=${normalizeAbsPath(guestCwd)}"
        for (bind in binds) command += bind.toArg()
        if (killOnExit) command += "--kill-on-exit"
        if (useLoaderArg) command += "--loader=${normalizeAbsPath(loaderPath!!)}"
        command += envExe
        for ((key, value) in env) command += "$key=$value"
        command += argv
        return command
    }

    /** [File] convenience for [buildCommand]: binary/rootfs/loader via `absolutePath`. */
    fun buildCommand(
        prootBinary: File,
        rootfs: File,
        binds: List<ProotBind>,
        guestCwd: String = "/",
        argv: List<String>,
        env: Map<String, String>,
        envExe: String = DEFAULT_ENV_EXE,
        loaderPath: File? = null,
        useLoaderArg: Boolean = false,
        killOnExit: Boolean = true,
    ): List<String> = buildCommand(
        prootBinaryPath = posixPath(prootBinary),
        rootfsPath = posixPath(rootfs),
        binds = binds,
        guestCwd = guestCwd,
        argv = argv,
        env = env,
        envExe = envExe,
        loaderPath = loaderPath?.let { posixPath(it) },
        useLoaderArg = useLoaderArg,
        killOnExit = killOnExit,
    )

    /** `KEY=VAL` pairs in map order — the argv tail placed after [DEFAULT_ENV_EXE]. */
    fun envPairs(env: Map<String, String>): List<String> {
        validateEnv(env)
        return env.entries.map { (key, value) -> "$key=$value" }
    }

    private fun validateEnv(env: Map<String, String>) {
        for ((key, value) in env) {
            require(key.isNotBlank() && !key.contains('=') && !key.contains('\u0000')) {
                "invalid env key '$key' (must be non-blank, no '=', no NUL)"
            }
            require(!value.contains('\u0000')) { "env value for '$key' must not contain NUL" }
        }
    }

    // Android/Linux paths are already POSIX; the separator swap only keeps the
    // File overloads predictable when unit tests run on a Windows host JVM.
    private fun posixPath(file: File): String = file.absolutePath.replace('\\', '/')
}

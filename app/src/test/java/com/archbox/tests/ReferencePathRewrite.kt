package com.archbox.tests

/**
 * REFERENCE (golden) implementation of the guest path-rewrite rules.
 *
 * This code lives ONLY in the test source set, on purpose. It is the pure
 * Kotlin statement of the semantics that production code must match:
 *
 *  - the native LD_PRELOAD shim (which intercepts guest file accesses and
 *    translates guest-absolute paths into host paths under ARCHBOX_ROOT), and
 *  - any Kotlin-side launcher translation of guest paths.
 *
 * If production behaviour and this file ever disagree, production is wrong
 * until this file is deliberately changed (in the same commit, with the
 * [PathRewriteTest] table updated). Do not "fix" the tests to match a shim
 * bug.
 *
 * Rule summary (see [rewrite] for the exact, ordered algorithm):
 *  1. Relative paths (and the empty string) are returned untouched.
 *  2. Paths already under ARCHBOX_ROOT are returned untouched
 *     (rootfs-internal paths; rewriting is therefore idempotent).
 *  3. `/dev/null`, `/dev/zero`, `/dev/urandom` are returned untouched.
 *  4. Any path containing a `.wayland-rt` path segment is returned untouched
 *     (the host Wayland socket directory must never be prefixed with the
 *     rootfs; see GuestEnvTest for the XDG_RUNTIME_DIR exemption).
 *  5. Absolute paths whose FIRST segment is exactly one of
 *     [REWRITE_PREFIXES] (`etc`, `usr`, `var`, `home`, `tmp`) get
 *     ARCHBOX_ROOT prepended. Segment-exact: `/etcfoo` does NOT match.
 *  6. Everything else is returned untouched.
 *
 * The rewrite is a pure string prefix substitution: no normalisation of
 * `.`/`..`/duplicate slashes is performed. That matches the simple native
 * prefix logic the shim can implement; dot-segment resolution is left to
 * the kernel / launcher. [PathRewriteTest] pins this behaviour explicitly.
 */
internal object ReferenceFixtures {

    /** Host rootfs location: `<filesDir>/rootfs` for `com.archbox.app`. */
    const val ARCHBOX_ROOT: String = "/data/data/com.archbox.app/files/rootfs"

    /**
     * Host Wayland runtime dir: `<filesDir>/.wayland-rt`.
     * This is the directory the host compositor (WaylandSession) creates and
     * the one exported to the guest as XDG_RUNTIME_DIR.
     */
    const val WAYLAND_RUNTIME_DIR: String = "/data/data/com.archbox.app/files/.wayland-rt"

    /** Guest-view shim location (shipped inside the rootfs). */
    const val SHIM_PATH: String = "/data/data/com.archbox.app/files/rootfs/usr/local/lib/libarchbox-shim.so"

    /** Bare socket name (not a path) exported as WAYLAND_DISPLAY. */
    const val WAYLAND_DISPLAY_NAME: String = "wayland-0"

    /** Host path of the Wayland socket: `$WAYLAND_RUNTIME_DIR/$WAYLAND_DISPLAY_NAME`. */
    const val WAYLAND_SOCKET_PATH: String = "/data/data/com.archbox.app/files/.wayland-rt/wayland-0"
}

/** See file KDoc. Production (native shim / launcher) must match this exactly. */
internal object ReferencePathRewrite {

    /** Guest-absolute first segments that are rewritten under ARCHBOX_ROOT. */
    val REWRITE_PREFIXES: List<String> = listOf("/etc", "/usr", "/var", "/home", "/tmp")

    /** Device paths that must always resolve on the host, never in the rootfs. */
    val DEVICE_EXEMPT_PATHS: Set<String> = setOf("/dev/null", "/dev/zero", "/dev/urandom")

    /** Path segment naming the host Wayland runtime dir; exempt wherever it appears. */
    const val WAYLAND_RT_SEGMENT: String = ".wayland-rt"

    /**
     * Rewrite [path] per the rules in the file KDoc.
     *
     * @param archboxRoot absolute host rootfs path, length > 1, no trailing
     *   slash (e.g. `/data/data/com.archbox.app/files/rootfs`).
     */
    fun rewrite(path: String, archboxRoot: String): String {
        require(archboxRoot.startsWith("/") && archboxRoot.length > 1 && !archboxRoot.endsWith("/")) {
            "archboxRoot must be absolute, length > 1, with no trailing slash: '$archboxRoot'"
        }

        // 1. Empty / relative paths: untouched.
        if (path.isEmpty() || path[0] != '/') return path

        // 2. Already rootfs-internal: untouched (idempotence, no double prefix).
        //    Segment-boundary check: "$archboxRoot-foo/..." is NOT internal.
        if (path == archboxRoot || path.startsWith("$archboxRoot/")) return path

        // 3. Host devices: untouched.
        if (path in DEVICE_EXEMPT_PATHS) return path

        // 4. Wayland socket dir: untouched wherever the exact segment appears,
        //    even under an otherwise-rewritten prefix such as /tmp.
        if (path.split('/').contains(WAYLAND_RT_SEGMENT)) return path

        // 5. Rewritten guest prefixes, first-segment-exact:
        //    "/etc" or "/etc/..." match; "/etcfoo", "/etc.", "//etc" do not.
        if (REWRITE_PREFIXES.any { prefix -> path == prefix || path.startsWith("$prefix/") }) {
            return archboxRoot + path
        }

        // 6. Everything else: untouched.
        return path
    }
}

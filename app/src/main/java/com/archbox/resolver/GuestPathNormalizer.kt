package com.archbox.resolver

/**
 * Lexical (pure-string) normalization of guest-absolute paths.
 *
 * Normalization only collapses `//`, `.` and `..` segments. It does NOT
 * touch the filesystem and does NOT resolve symlinks.
 *
 * IMPORTANT: this is NOT a security boundary by itself and must never
 * replace the confining canonical check in [GuestProgramResolver].
 * Lexical normalization cannot see symlinks: a lexically innocent path
 * such as `/usr/bin/link` can still escape the rootfs if `link` is a
 * symlink pointing outside. The resolver therefore always re-checks
 * `File.canonicalFile` confinement under the rootfs canonical path.
 * This normalizer exists to (a) reject obvious `..` escapes early and
 * (b) give the resolver one canonical spelling of a guest path to use
 * for loop detection and for building host paths.
 *
 * Guest paths are POSIX: only `/` is a separator. `\` is an ordinary
 * character (guest file names may contain it on Linux/Android).
 * No URL-decoding, no trimming of spaces inside segments.
 */
object GuestPathNormalizer {

    /** True iff [path] starts with `/` (guest-absolute). Blank strings are not absolute. */
    fun isAbsolute(path: String): Boolean = path.startsWith("/")

    /**
     * Returns the lexically normalized absolute guest path, or `null` when:
     * - [path] is not absolute (does not start with `/`), or
     * - normalization would escape above the guest root (`..` with an
     *   empty segment stack), or
     * - [path] contains a NUL character.
     *
     * Examples: `//usr///bin/./bash` -> `/usr/bin/bash`,
     * `/usr/bin/../bin/bash` -> `/usr/bin/bash`, `/` -> `/`,
     * `/../etc/passwd` -> null, `usr/bin/bash` -> null.
     *
     * A trailing slash is dropped (`/usr/bin/` -> `/usr/bin`); whether
     * the target is a directory is decided by the resolver via [java.io.File],
     * not here.
     */
    fun normalize(path: String): String? {
        if (!isAbsolute(path)) return null
        if (path.any { it.code == 0 }) return null // NUL can never appear in a guest path

        val stack = mutableListOf<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit // collapse `//` and `/./`
                ".." -> {
                    if (stack.isEmpty()) return null // escape above guest root
                    stack.removeAt(stack.lastIndex)
                }
                else -> stack.add(segment)
            }
        }
        return if (stack.isEmpty()) "/" else stack.joinToString(separator = "/", prefix = "/")
    }
}

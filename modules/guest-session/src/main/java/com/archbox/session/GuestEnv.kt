package com.archbox.session

import java.io.File

/**
 * Pure builder for the environment handed to the native guest launcher.
 *
 * No Android APIs, no I/O, no existence checks: the same input always
 * produces the same map, so this is directly unit-testable on any JVM.
 * Callers should pass absolute [rootfs] / [waylandRuntimeDir] files;
 * [File.getAbsolutePath] is applied verbatim.
 *
 * XDG_RUNTIME_DIR exemption (important):
 * Every other path below is a *host* path already prefixed with [rootfs],
 * or a guest-absolute constant (PATH, LANG, WAYLAND_DISPLAY) that the
 * native launcher translates into the guest view. [waylandRuntimeDir] is
 * the one exception: it is an absolute Android path (app-private runtime
 * dir shared with the host Wayland compositor) and MUST be passed through
 * to the guest process verbatim. The native launcher/shim must NOT
 * path-rewrite it (e.g. must not prefix it with [rootfs]), otherwise
 * WAYLAND_DISPLAY resolves to a socket that does not exist.
 * WAYLAND_DISPLAY itself is a socket *name*, not a path, for the same reason.
 *
 * [extra] is applied last and therefore wins over every built-in key;
 * use it for caller-specific overrides (e.g. a different WAYLAND_DISPLAY).
 */
data class GuestEnv(
    val rootfs: File,
    val waylandRuntimeDir: File,
    val homeInsideGuest: String = DEFAULT_HOME_INSIDE_GUEST,
    val shimPath: String? = null,
    val display: String? = DEFAULT_DISPLAY,
    val pulseServer: String? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    /**
     * Host-side home directory: `<rootfs>` + [homeInsideGuest] with any
     * leading slash stripped. With the default this is
     * `<rootfs>/home/archbox`. `home/archbox` (no leading slash) works too.
     */
    fun homeOnHost(): File {
        val normalized = homeInsideGuest.trim().trimStart('/', '\\')
        return if (normalized.isEmpty()) rootfs else File(rootfs, normalized)
    }

    fun build(): Map<String, String> {
        val env = linkedMapOf<String, String>()
        env["PATH"] = DEFAULT_PATH
        env["HOME"] = homeOnHost().absolutePath
        env["TMPDIR"] = File(rootfs, "tmp").absolutePath
        env["LANG"] = DEFAULT_LANG
        env["WAYLAND_DISPLAY"] = DEFAULT_WAYLAND_DISPLAY
        // EXEMPTION: absolute Android path, passed through untranslated. See KDoc.
        env["XDG_RUNTIME_DIR"] = waylandRuntimeDir.absolutePath
        shimPath?.takeIf { it.isNotBlank() }?.let { env["LD_PRELOAD"] = it }
        env["ARCHBOX_ROOT"] = rootfs.absolutePath
        display?.takeIf { it.isNotBlank() }?.let { env["DISPLAY"] = it }
        pulseServer?.takeIf { it.isNotBlank() }?.let { env["PULSE_SERVER"] = it }
        env.putAll(extra)
        return env
    }

    companion object {
        const val DEFAULT_PATH = "/usr/local/bin:/usr/bin:/bin"
        const val DEFAULT_HOME_INSIDE_GUEST = "/home/archbox"
        const val DEFAULT_LANG = "C.UTF-8"
        const val DEFAULT_WAYLAND_DISPLAY = "wayland-0"
        const val DEFAULT_DISPLAY = ":0"
    }
}

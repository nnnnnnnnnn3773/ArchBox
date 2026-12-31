package com.archbox.desktop

import java.io.File

/**
 * Pure descriptor builder for starting the *nested* guest compositor.
 *
 * No Android APIs, no I/O, no process launching: it only produces the env
 * additions and command descriptors that the host launcher (e.g.
 * `GuestSessionManager` / `GuestLauncher.exec`) executes inside the guest.
 * The host `DesktopHost.sessionStarter` receives [env] and decides how to
 * launch; nothing here assumes a particular launcher.
 *
 * Socket contract, shared with the host side:
 * - `WaylandSession.attach` creates its runtime dir as
 *   `File(activity.filesDir, ".wayland-rt")` and hands that path to the
 *   native compositor, which creates the socket there.
 * - The guest must therefore use exactly that same directory as
 *   `XDG_RUNTIME_DIR` and the socket *name* `wayland-0` as
 *   `WAYLAND_DISPLAY`.
 */
object GuestDesktopStarter {

    /** Wayland socket name the host compositor listens on. */
    const val WAYLAND_DISPLAY_NAME = "wayland-0"

    /**
     * Runtime dir name under `filesDir`. MUST match the directory
     * `WaylandSession.attach` creates (`File(activity.getFilesDir(), ".wayland-rt")`);
     * if the Java side ever changes it, change this together with it.
     */
    const val RUNTIME_DIR_NAME = ".wayland-rt"

    /** Primary nested compositor command (shell form). */
    const val PRIMARY_SHELL_COMMAND = "dbus-launch --exit-with-session labwc"

    /** Fallback nested compositor command (shell form). */
    const val FALLBACK_SHELL_COMMAND = "weston --backend=wayland"

    /**
     * TODO(Xwayland): `DISPLAY` is intentionally NOT set by [env]. X11
     * clients are served later by running `xwayland-satellite` inside the
     * labwc session: satellite connects to labwc as a Wayland client and
     * exposes an X11 socket, and only then should the host export
     * `DISPLAY` (e.g. `:0`) for X11 applications. Until that is wired, do
     * not rely on a `DISPLAY` coming from the base guest env either —
     * there is no X server listening on it.
     */
    const val XWAYLAND_TODO =
        "TODO Xwayland: DISPLAY via xwayland-satellite later; not set here."

    /** One guest command, in both argv form (direct exec) and shell form (`sh -c`). */
    data class Command(
        val name: String,
        val argv: List<String>,
        val shellCommand: String,
        val notes: String,
    )

    /** `<filesDir>/.wayland-rt` — the host compositor's runtime/socket directory. */
    fun runtimeDir(filesDir: File): File = File(filesDir, RUNTIME_DIR_NAME)

    /**
     * Env additions for the guest desktop process:
     *
     * - `WAYLAND_DISPLAY=wayland-0` (socket name, not a path).
     * - `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt` as an *absolute host path,
     *   passed verbatim*. This is the same exemption as
     *   `com.archbox.session.GuestEnv`: the native launcher must NOT
     *   path-rewrite it (in particular must not prefix it with the rootfs),
     *   or `WAYLAND_DISPLAY` resolves to a socket that does not exist.
     *   The guest process runs under the same Android uid, so it can open
     *   the host-created socket directly.
     *
     * [extra] is applied last and wins over every built-in key, mirroring
     * `GuestEnv`. When merging with a base `GuestEnv.build()`, pass the
     * same `File(filesDir, ".wayland-rt")` as its `waylandRuntimeDir` and
     * apply this map last; both then agree on the socket location. (If the
     * base env carries a `DISPLAY`, see [XWAYLAND_TODO].)
     */
    fun env(filesDir: File, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val env = linkedMapOf<String, String>()
        env["WAYLAND_DISPLAY"] = WAYLAND_DISPLAY_NAME
        // Nested wlroots must use the Wayland backend with the pixman
        // (CPU) renderer: no DRM/seat in the guest, and EGL/dmabuf does
        // not present through the host compositor (black surface).
        env["WLR_BACKENDS"] = "wayland"
        env["WLR_RENDERER"] = "pixman"
        env["LIBGL_ALWAYS_SOFTWARE"] = "1"
        // EXEMPTION: absolute Android path, verbatim. See KDoc above.
        env["XDG_RUNTIME_DIR"] = runtimeDir(filesDir).absolutePath
        env.putAll(extra)
        return env
    }

    /**
     * Primary command: labwc nested on the host compositor.
     *
     * `dbus-launch --exit-with-session` provides the session bus labwc and
     * its clients expect, and ties the bus lifetime to labwc. Requires
     * `labwc` and `dbus-launch` (dbus package) in the rootfs; binaries are
     * resolved through the guest `PATH` from the base env.
     *
     * A wlroots-based compositor selects its backend at startup; in the
     * guest there is no DRM/seat, so [env] forces the nested Wayland
     * backend with the pixman (CPU) renderer (`WLR_BACKENDS=wayland`,
     * `WLR_RENDERER=pixman`, `LIBGL_ALWAYS_SOFTWARE=1`). Without this
     * labwc probes DRM, exits immediately, and the host surface stays
     * black (verified on device 2026-12-31). Pixman also avoids EGL/
     * dmabuf presentation, which does not show through the host
     * compositor with the system Vulkan driver.
     */
    fun primaryCommand(): Command = Command(
        name = "labwc",
        argv = listOf("dbus-launch", "--exit-with-session", "labwc"),
        shellCommand = PRIMARY_SHELL_COMMAND,
        notes = "Preferred. argv[0] is resolved via guest PATH; use argv form " +
            "with GuestLauncher/GuestSessionManager.startProgram, or shellCommand " +
            "with an sh -c launcher.",
    )

    /**
     * Fallback command: weston as a nested Wayland client of the host
     * compositor (`--backend=wayland`).
     *
     * Use only when labwc is missing from the rootfs or exits immediately.
     * Weston gives a plain desktop surface (no labwc window-management
     * extras) and no Xwayland. The integrator may append output sizing
     * such as `--width=1920 --height=1080` to match the host output; the
     * descriptor itself stays exactly `weston --backend=wayland`.
     */
    fun fallbackCommand(): Command = Command(
        name = "weston",
        argv = listOf("weston", "--backend=wayland"),
        shellCommand = FALLBACK_SHELL_COMMAND,
        notes = "Fallback only if labwc is unavailable/fails at startup. " +
            "Optional appendage: --width=<outputWidth> --height=<outputHeight>.",
    )

    /** Primary, then fallback. The host tries them in this order. */
    fun commands(): List<Command> = listOf(primaryCommand(), fallbackCommand())

    /** argv of [primaryCommand]. */
    fun primaryArgv(): List<String> = primaryCommand().argv

    /** argv of [fallbackCommand]. */
    fun fallbackArgv(): List<String> = fallbackCommand().argv
}

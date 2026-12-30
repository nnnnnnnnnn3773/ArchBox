package com.archbox.app

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.archbox.NativeLoader
import com.archbox.desktop.DesktopHost
import com.archbox.desktop.DesktopKeyForwardingHandle
import com.archbox.desktop.GuestDesktopStarter
import com.archbox.desktop.registerKeyForwarding
import com.archbox.host.ArchBoxHost
import com.archbox.host.MainActivityHost
import com.archbox.host.RootfsDetector
import com.archbox.host.createArchBoxHost
import com.archbox.installer.RootfsInstaller
import com.archbox.session.GuestEnv
import com.archbox.session.adapter.GuestExecException
import com.archbox.session.adapter.NativeGuestLauncher
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.wayland.WaylandSession
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * ArchBox entry point.
 *
 * State/installer wiring lives in `com.archbox.host` (see [MainActivityHost]);
 * this activity additionally plugs the desktop module into the two shell
 * slots that [MainActivityHost] exposes for it:
 *
 * - `desktopSurfaceContent` -> [DesktopHost], whose `sessionStarter` starts
 *   the nested guest compositor (`dbus-launch --exit-with-session labwc`)
 *   through [NativeGuestLauncher] (pipes mode) on the IO dispatcher.
 * - the four desktop toolbar callbacks (`onDesktopKeyboardClick`,
 *   `onDesktopClipboardClick`, `onDesktopFullscreenClick`,
 *   `onDesktopKillClick`) -> the helpers at the bottom of this file.
 *
 * Keyboard forwarding is registered manually in [onCreate] via the
 * top-level [registerKeyForwarding] (provider-lambda overload, reading
 * [desktopSession]), and [DesktopHost] is therefore composed with
 * `autoRegisterKeyboard = false`. Do NOT flip that back to `true` while the
 * manual registration below exists: `registerKeyForwarding` `require()`s
 * single registration and the second install would throw. (The alternative
 * single-path setup is to delete the manual registration and keep the
 * `DesktopHost` default `autoRegisterKeyboard = true`.)
 */
class MainActivity : ComponentActivity() {

    private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }

    /** Live Wayland session, published by `DesktopHost.onSessionReady`; null while detached/disposed. */
    @Volatile
    private var desktopSession: WaylandSession? = null

    /** Pid of the guest desktop process started by [startGuestDesktop]; -1 when none/stopped. */
    private val desktopPid = AtomicInteger(NO_PID)

    /** Guards against two overlapping starter invocations racing two `labwc` processes onto one socket. */
    private val desktopStartInFlight = AtomicBoolean(false)

    /**
     * One launcher for the desktop guest (its [NativeGuestLauncher.streams]
     * are keyed by pid). Created lazily on IO inside [startGuestDesktop]
     * once a rootfs has been resolved; null until then / when no rootfs exists.
     */
    @Volatile
    private var desktopLauncher: NativeGuestLauncher? = null

    private var keyForwardingHandle: DesktopKeyForwardingHandle? = null

    /** Toggle state for the toolbar Fullscreen action (activity-wide immersive). */
    @Volatile
    private var desktopFullscreen: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Key forwarding, installed before setContent so the window-callback
        // wrapper is captured before the window is added (see the KDoc of
        // registerKeyForwarding in DesktopHost.kt). The provider reads the
        // session published via onSessionReady, so keys are forwarded only
        // while the desktop surface is attached; when it is null (other
        // tabs, not yet attached) DesktopEvdevKeys.forwardKeyEvent returns
        // false and keys keep their default handling.
        keyForwardingHandle = registerKeyForwarding(this) { desktopSession }

        setContent {
            // Capture the activity explicitly: setContent's lambda has no
            // receiver, so bare `this` would be ambiguous to readers even
            // though it resolves to this activity. DesktopHost needs a
            // ComponentActivity instance for filesDir + window/key hooks.
            val activity = this@MainActivity
            ArchBoxTheme {
                MainActivityHost(
                    host = host,
                    desktopSurfaceContent = {
                        DesktopHost(
                            activity = activity,
                            sessionStarter = { env -> activity.startGuestDesktop(env) },
                            // Manual registration in onCreate above replaces
                            // DesktopHost's automatic one (see class KDoc).
                            autoRegisterKeyboard = false,
                            onSessionReady = { session -> activity.desktopSession = session },
                        )
                    },
                    onDesktopKeyboardClick = { activity.toggleDesktopKeyboard() },
                    onDesktopClipboardClick = { activity.refreshDesktopClipboard() },
                    onDesktopFullscreenClick = { activity.toggleDesktopFullscreen() },
                    onDesktopKillClick = { activity.killGuestDesktop() },
                    // Install/settings/terminal/licenses callbacks keep the
                    // MainActivityHost defaults (host-wired install actions,
                    // terminal placeholder) exactly as before this patch.
                )
            }
        }
    }

    override fun onDestroy() {
        // Idempotent; restores the previous window callback + decor listener.
        keyForwardingHandle?.close()
        keyForwardingHandle = null
        if (!isChangingConfigurations) host.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // DesktopHost.sessionStarter
    // ------------------------------------------------------------------

    /**
     * Starts the nested guest desktop. Called by [DesktopHost] exactly once
     * per fresh native session (never on re-attach of a still-running
     * background session) with `GuestDesktopStarter.env(filesDir)`, on the
     * UI thread from a layout callback — hence the IO launch here:
     * [NativeGuestLauncher.exec] blocks until execve succeeds/fails.
     *
     * Real-API mapping (the launcher has no `exec(program=, args=,
     * envPairs=)` overload): the launcher is constructed once with the
     * resolved rootfs, then called as
     * `exec(argv = ["/usr/bin/dbus-launch", "--exit-with-session", "labwc"],
     * env = mergedEnv, cwd = null)`. `cwd` is unsupported by the native
     * loader (logged + ignored there), so null is passed deliberately.
     *
     * If no usable rootfs is resolvable (not installed yet), this logs and
     * returns without creating a launcher — the host compositor surface
     * simply stays without a guest compositor. The same log-and-return
     * applies when the guest binary is missing (`GuestExecException`).
     */
    private fun startGuestDesktop(envFromDesktopHost: Map<String, String>) {
        if (!desktopStartInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "guest desktop start already in flight; ignoring duplicate starter call")
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val currentPid = desktopPid.get()
                val existingLauncher = desktopLauncher
                if (currentPid > 0 && existingLauncher != null && existingLauncher.isAlive(currentPid)) {
                    Log.i(TAG, "guest desktop already running pid=$currentPid; not starting a second one")
                    return@launch
                }

                // Resolve the *generation* rootfs, not <filesDir>/archroot
                // itself: the installer layout is archroot/gen-<n>/ with a
                // `current` marker (see RootfsInstaller / RootfsDetector).
                // resolveRootfsDir() is private, so use the public cheap
                // detect() with includeSize=false (no size walk).
                val archrootDir = File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME)
                val rootfsDir = RootfsDetector.detect(archrootDir, includeSize = false).rootfsDir
                if (rootfsDir == null) {
                    Log.w(
                        TAG,
                        "guest desktop not started: no usable rootfs under $archrootDir " +
                            "(not installed, or stale `current` marker / missing generation)",
                    )
                    return@launch
                }

                val launcher = existingLauncher ?: NativeGuestLauncher(
                    rootfs = rootfsDir,
                    // Pipes mode: without reader callbacks nobody drains the
                    // guest's stdout/stderr pipes and a chatty labwc/dbus
                    // could block forever on a full pipe. Log instead.
                    onStdout = { pid, chunk ->
                        Log.d(TAG, "guest[$pid] stdout: ${chunk.toString(Charsets.UTF_8).trimEnd()}")
                    },
                    onStderr = { pid, chunk ->
                        Log.w(TAG, "guest[$pid] stderr: ${chunk.toString(Charsets.UTF_8).trimEnd()}")
                    },
                    // Guest desktop never reads stdin; EOF at once keeps a
                    // stdin-reading descendant from hanging on the pipe.
                    closeStdinOnExec = true,
                    logger = { message -> Log.w(TAG, message) },
                ).also { desktopLauncher = it }

                // Env merge, last map wins per key:
                //   1. GuestEnv base (PATH, HOME, TMPDIR, LANG, ARCHBOX_ROOT,
                //      XDG_RUNTIME_DIR exemption). display=null on purpose:
                //      GuestDesktopStarter deliberately does not export
                //      DISPLAY until xwayland-satellite exists, and its
                //      default ":0" would point clients at a dead X server.
                //   2. The env DesktopHost handed to sessionStarter (which
                //      DesktopHost already built as
                //      GuestDesktopStarter.env(filesDir)).
                //   3. GuestDesktopStarter.env(filesDir) recomputed, so the
                //      WAYLAND_DISPLAY=wayland-0 / XDG_RUNTIME_DIR=
                //      <filesDir>/.wayland-rt socket contract wins over
                //      every base key regardless of caller order.
                val mergedEnv = GuestEnv(
                    rootfs = rootfsDir,
                    waylandRuntimeDir = GuestDesktopStarter.runtimeDir(filesDir),
                    display = null,
                ).build() + envFromDesktopHost + GuestDesktopStarter.env(filesDir)

                val pid = launcher.exec(
                    argv = listOf("/usr/bin/dbus-launch", "--exit-with-session", "labwc"),
                    env = mergedEnv,
                    cwd = null,
                )
                desktopPid.set(pid)
                Log.i(
                    TAG,
                    "guest desktop started pid=$pid program=/usr/bin/dbus-launch " +
                        "args=[--exit-with-session, labwc] rootfs=${rootfsDir.absolutePath}",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: GuestExecException) {
                // errno + program + argv + rootfs are in the message.
                Log.e(TAG, "guest desktop exec failed: ${e.message}", e)
            } catch (t: Throwable) {
                Log.e(TAG, "guest desktop start failed: ${t.message}", t)
            } finally {
                desktopStartInFlight.set(false)
            }
        }
    }

    // ------------------------------------------------------------------
    // Desktop toolbar callbacks (DesktopScreen -> MainActivityHost)
    // ------------------------------------------------------------------

    /**
     * Keys button. `DesktopHost` exposes no keyboard/IME helper of its own;
     * the intended hook is the live session from `onSessionReady`:
     * [WaylandSession.onUserToggledKeyboard] toggles the user-forced IME
     * keyboard on the session's text-input view (taking/giving focus).
     * No-op (logged) while no session is attached.
     */
    private fun toggleDesktopKeyboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "keyboard toggle ignored: no attached desktop session")
            return
        }
        session.onUserToggledKeyboard()
    }

    /**
     * Paste button. There is no `WaylandClipboardSync.refreshNow()` in the
     * integrated tree (verified: the class exposes `refresh()` only, and
     * the instance is a private field of `WaylandSession` with no getter).
     * The session's public equivalent is [WaylandSession.onResume], which
     * calls `clipboard.refresh()` internally — re-reading the Android
     * clipboard and pushing new text to the guest. Toolbar clicks arrive
     * on the main thread, which is where `refresh()` expects to run.
     */
    private fun refreshDesktopClipboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "clipboard refresh ignored: no attached desktop session")
            return
        }
        session.onResume()
    }

    /**
     * Full button: toggles immersive system-bars visibility for this
     * activity via [WindowInsetsControllerCompat] (available: the app
     * depends on `androidx.core:core-ktx` 1.13.1, which carries it, and
     * `enableEdgeToEdge()` above already uses the same insets machinery).
     *
     * Limitation: this is activity-wide, not desktop-surface-only — there
     * is no immersive parameter on `DesktopHost`/`DesktopScreen`. The
     * flag intentionally persists across tab switches; tapping Full again
     * on the Desktop tab shows the bars. See MANIFEST.md TODO list.
     */
    private fun toggleDesktopFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (!desktopFullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = true
            Log.i(TAG, "desktop fullscreen ON (system bars hidden)")
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = false
            Log.i(TAG, "desktop fullscreen OFF (system bars shown)")
        }
    }

    /**
     * Kill button: SIGTERM to the stored guest desktop pid via
     * [NativeLoader.killGuest] (kill(2) only — safe and quick on the main
     * thread). This intentionally does only what the spec asked: signal
     * the `dbus-launch` pid we recorded at exec time. It does not reap the
     * guest, close launcher streams, or end the host Wayland session; see
     * the teardown TODO in MANIFEST.md before treating Kill as full
     * session teardown.
     */
    private fun killGuestDesktop() {
        val pid = desktopPid.get()
        if (pid <= 0) {
            Log.w(TAG, "kill ignored: no guest desktop pid stored")
            return
        }
        val rc = try {
            NativeLoader.killGuest(pid.toLong(), SIGTERM)
        } catch (t: Throwable) {
            // e.g. UnsatisfiedLinkError if libarchloader is unavailable.
            Log.e(TAG, "killGuest(pid=$pid, SIGTERM) threw ${t.javaClass.simpleName}: ${t.message}", t)
            return
        }
        if (rc == 0) {
            desktopPid.set(NO_PID)
            Log.i(TAG, "sent SIGTERM to guest desktop pid=$pid")
        } else {
            Log.e(TAG, "killGuest(pid=$pid, SIGTERM) failed rc=$rc errno=${runCatching { NativeLoader.lastError() }.getOrDefault(-1)}")
        }
    }

    private companion object {
        const val TAG = "ArchBoxMain"

        const val NO_PID = -1

        /** Linux SIGTERM. */
        const val SIGTERM = 15
    }
}

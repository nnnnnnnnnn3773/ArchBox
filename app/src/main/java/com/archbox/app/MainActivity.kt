package com.archbox.app

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.archbox.ManualLoader
import com.archbox.desktop.DesktopHost
import com.archbox.desktop.DesktopKeyForwardingHandle
import com.archbox.desktop.GuestDesktopStarter
import com.archbox.desktop.registerKeyForwarding
import com.archbox.host.ArchBoxHost
import com.archbox.host.MainActivityHost
import com.archbox.host.RootfsDetector
import com.archbox.host.createArchBoxHost
import com.archbox.installer.RootfsInstaller
import com.archbox.locale.AppLocale
import com.archbox.session.GuestEnv
import com.archbox.session.adapter.GuestExecException
import com.archbox.session.adapter.NativeGuestLauncher
import com.archbox.shell.ShellTab
import com.archbox.shell.TerminalPlaceholderContent
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.terminal.GuestArgvBuilder
import com.archbox.terminal.TermSession
import com.archbox.terminal.host.GuestPtyLauncher as ShellGuestPtyLauncher
import com.archbox.terminal.host.GuestShellSpec
import com.archbox.terminal.host.TerminalHost
import com.archbox.terminal.host.TerminalSessionFactory
import com.archbox.wayland.WaylandSession
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ArchBoxTerm"

// Merged-usr Arch Linux: bash is /usr/bin/bash (do not use /bin/bash).
private const val GUEST_PROGRAM_ABS_PATH = "/usr/bin/bash"
private val GUEST_PROGRAM_ARGS = listOf("-l")
private const val INITIAL_COLS = 80
private const val INITIAL_ROWS = 24
private const val WAYLAND_RUNTIME_DIR_NAME = ".wayland-rt"

// ArchBox entry point. State/installer wiring lives in com.archbox.host.
// This activity additionally owns the ONE guest terminal session and the
// guest desktop (Wayland) session, plugging both into MainActivityHost slots.
class MainActivity : ComponentActivity() {
    private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }

    @Volatile
    private var terminalSessionRef: TermSession? = null

    // --- Desktop (Wayland) state, from modules/m2-desktop-main ---
    @Volatile
    private var desktopSession: WaylandSession? = null
    private val desktopPid = AtomicInteger(NO_PID)
    private val desktopStartInFlight = AtomicBoolean(false)
    @Volatile
    private var desktopLauncher: NativeGuestLauncher? = null
    private var keyForwardingHandle: DesktopKeyForwardingHandle? = null
    @Volatile
    private var desktopFullscreen: Boolean = false

    // --- Desktop launch UI state (explicit Launch button, not auto-start) ---
    private val desktopRunningState = mutableStateOf(false)
    private val desktopStartingState = mutableStateOf(false)
    private val desktopErrorState = mutableStateOf<String?>(null)
    private val desktopLoginRequiredState = mutableStateOf(false)
    private val selectedTabState = mutableStateOf(ShellTab.Start)
    @Volatile
    private var pendingDesktopEnv: Map<String, String>? = null
    @Volatile
    private var desktopStarterCalled = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.applyToContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Manual key registration (DesktopHost composed with
        // autoRegisterKeyboard=false below; second registration would throw).
        keyForwardingHandle = registerKeyForwarding(this) { desktopSession }
        setContent {
            ArchBoxTheme {
                val activity = this@MainActivity
                val startState by host.startState.collectAsStateWithLifecycle()

                var terminalSession by remember { mutableStateOf<TermSession?>(null) }
                val onClearTerminal: () -> Unit = { /* no-op: TermSession has no clear() yet */ }

                LaunchedEffect(startState.rootfsInstalled) {
                    if (!startState.rootfsInstalled || terminalSession != null) {
                        return@LaunchedEffect
                    }
                    try {
                        val started = withContext(Dispatchers.IO) {
                            startGuestShell(filesDir)
                        }
                        terminalSession = started
                        terminalSessionRef = started
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.e(TAG, "failed to start guest shell; keeping placeholder", t)
                        terminalSession = null
                    }
                }

                // Death watcher: if the guest desktop process exits on its
                // own (crash, backend failure), surface the error instead of
                // an eternal black "running" surface. Kill clears pid +
                // running first, so user kills don't trip this.
                LaunchedEffect(activity.desktopRunningState.value) {
                    while (activity.desktopRunningState.value) {
                        delay(3000)
                        if (!activity.desktopRunningState.value) break
                        if (!activity.isGuestDesktopAlive()) {
                            activity.desktopRunningState.value = false
                            activity.desktopLoginRequiredState.value = false
                            val status = withContext(Dispatchers.IO) {
                                activity.reapGuestDesktop()
                            }
                            activity.desktopErrorState.value = if (status >= 0) {
                                activity.getString(R.string.shell_state_desktop_exited_code, status)
                            } else {
                                activity.getString(R.string.shell_state_desktop_exited)
                            }
                            break
                        }
                    }
                }

                // Fullscreen desktop: while the guest desktop runs on the
                // Desktop tab, hide the system bars (ArchBoxApp hides the
                // app nav pill in the same state). Leaving the tab or
                // stopping the desktop brings the bars back.
                LaunchedEffect(
                    activity.desktopRunningState.value,
                    activity.selectedTabState.value,
                ) {
                    val immersive = activity.desktopRunningState.value &&
                        activity.selectedTabState.value == ShellTab.Desktop
                    val controller = WindowCompat.getInsetsController(
                        activity.window,
                        activity.window.decorView,
                    )
                    if (immersive) {
                        controller.systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                    } else {
                        controller.show(WindowInsetsCompat.Type.systemBars())
                    }
                }

                MainActivityHost(
                    host = host,
                    onClearTerminal = onClearTerminal,
                    terminalContent = {
                        val session = terminalSession
                        if (session != null) {
                            TerminalHost(
                                session = session,
                                onClear = onClearTerminal,
                                owned = false,
                            )
                        } else {
                            TerminalPlaceholderContent()
                        }
                    },
                    desktopSurfaceContent = {
                        DesktopHost(
                            activity = activity,
                            // Manual launch: remember the fresh-attach env;
                            // the guest starts from the Launch button (or
                            // Retry), not automatically on tab open.
                            sessionStarter = { env ->
                                activity.pendingDesktopEnv = env
                                activity.desktopStarterCalled = true
                            },
                            autoRegisterKeyboard = false,
                            onSessionReady = { session ->
                                activity.desktopSession = session
                                // Reattach after activity recreation: the
                                // starter was not called for this attach
                                // (fresh attaches call it first, synchronously
                                // in the same layout callback), so a guest
                                // from the previous instance is presumably
                                // still presenting on this host session.
                                if (session != null && !activity.desktopStarterCalled) {
                                    activity.desktopRunningState.value = true
                                }
                            },
                        )
                    },
                    onDesktopKeyboardClick = { activity.toggleDesktopKeyboard() },
                    onDesktopClipboardClick = { activity.refreshDesktopClipboard() },
                    onDesktopFullscreenClick = { activity.toggleDesktopFullscreen() },
                    onDesktopKillClick = { activity.killGuestDesktop() },
                    desktopSurfaceReady = activity.desktopRunningState.value &&
                        !activity.desktopLoginRequiredState.value,
                    desktopErrorMessage = activity.desktopErrorState.value,
                    desktopLaunchVisible = !activity.desktopRunningState.value &&
                        !activity.desktopStartingState.value &&
                        activity.desktopErrorState.value == null,
                    onDesktopLaunchClick = { activity.launchGuestDesktop() },
                    onDesktopRetryClick = { activity.launchGuestDesktop() },
                    desktopLoginVisible = activity.desktopLoginRequiredState.value,
                    onDesktopLoginClick = { activity.desktopLoginRequiredState.value = false },
                    onDesktopLoginCancelClick = {
                        activity.desktopLoginRequiredState.value = false
                        activity.killGuestDesktop()
                    },
                    onTabSelected = { activity.selectedTabState.value = it },
                )
            }
        }
    }

    override fun onDestroy() {
        keyForwardingHandle?.close()
        keyForwardingHandle = null
        if (!isChangingConfigurations) {
            host.close()
            val session = terminalSessionRef
            terminalSessionRef = null
            if (session != null) {
                Thread(
                    { runCatching { session.close() } },
                    "archpty-main-close-${session.pid}",
                ).apply { isDaemon = true }.start()
            }
        }
        super.onDestroy()
    }

    // --- Guest desktop starter (from modules/m2-desktop-main) ---

    private fun startGuestDesktop(envFromDesktopHost: Map<String, String>) {
        if (!desktopStartInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "guest desktop start already in flight; ignoring duplicate starter call")
            return
        }
        desktopStartingState.value = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val currentPid = desktopPid.get()
                val existingLauncher = desktopLauncher
                if (currentPid > 0 && existingLauncher != null && existingLauncher.isAlive(currentPid)) {
                    Log.i(TAG, "guest desktop already running pid=$currentPid; not starting a second one")
                    desktopRunningState.value = true
                    return@launch
                }
                val archrootDir = File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME)
                val rootfsDir = RootfsDetector.detect(archrootDir, includeSize = false).rootfsDir
                if (rootfsDir == null) {
                    Log.w(TAG, "guest desktop not started: no usable rootfs under $archrootDir")
                    desktopErrorState.value = getString(R.string.shell_state_desktop_no_rootfs)
                    return@launch
                }
                val launcher = existingLauncher ?: NativeGuestLauncher(
                    rootfs = rootfsDir,
                    onStdout = { pid, chunk ->
                        val text = chunk.toString(Charsets.UTF_8)
                        Log.d(TAG, "guest[$pid] stdout: ${text.trimEnd()}")
                        appendGuestDesktopLog("[$pid] stdout: $text")
                    },
                    onStderr = { pid, chunk ->
                        val text = chunk.toString(Charsets.UTF_8)
                        Log.w(TAG, "guest[$pid] stderr: ${text.trimEnd()}")
                        appendGuestDesktopLog("[$pid] stderr: $text")
                    },
                    closeStdinOnExec = true,
                    logger = { message -> Log.w(TAG, message) },
                ).also { desktopLauncher = it }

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
                desktopRunningState.value = true
                desktopErrorState.value = null
                desktopLoginRequiredState.value = true
                appendGuestDesktopLog("\n=== guest desktop start pid=$pid ===\n")
                appendGuestDesktopLog(
                    "env: " + mergedEnv.entries.sortedBy { it.key }
                        .joinToString(" ") { "${it.key}=${it.value}" } + "\n",
                )
                Log.i(TAG, "guest desktop started pid=$pid rootfs=${rootfsDir.absolutePath}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: GuestExecException) {
                Log.e(TAG, "guest desktop exec failed: ${e.message}", e)
                desktopErrorState.value = getString(R.string.shell_state_desktop_exec_failed)
            } catch (t: Throwable) {
                Log.e(TAG, "guest desktop start failed: ${t.message}", t)
                desktopErrorState.value = getString(R.string.shell_state_desktop_exec_failed)
            } finally {
                desktopStartingState.value = false
                desktopStartInFlight.set(false)
            }
        }
    }

    private fun isGuestDesktopAlive(): Boolean {
        val pid = desktopPid.get()
        // Unknown pid (activity recreated mid-session; the guest from the
        // previous instance may still be alive on the same host session):
        // assume alive instead of falsely declaring death.
        if (pid <= 0) return true
        val launcher = desktopLauncher ?: return true
        return try {
            launcher.isAlive(pid)
        } catch (t: Throwable) {
            false
        }
    }

    private val desktopLogLock = Any()

    /** Append helper: guest desktop stdout/stderr also lands in a file (logcat is unreliable on some ROMs). */
    private fun appendGuestDesktopLog(text: String) {
        synchronized(desktopLogLock) {
            runCatching {
                File(filesDir, "guest-desktop.log").appendText(text)
            }
        }
    }

    /** Reaps the guest desktop child and returns its decoded exit status, or -1 when unavailable. */
    private fun reapGuestDesktop(): Int {
        val pid = desktopPid.get()
        if (pid <= 0) return -1
        desktopPid.set(NO_PID)
        return try {
            ManualLoader.waitGuest(pid.toLong())
        } catch (t: Throwable) {
            -1
        }
    }

    private fun launchGuestDesktop() {
        // Explicit press = explicit intent: always exec. (A previous
        // instance's guest, if still alive, lost its host compositor with
        // the old process and exits on its own; after in-process
        // recreation the user pressing Launch again is aware.)
        desktopErrorState.value = null
        startGuestDesktop(pendingDesktopEnv ?: GuestDesktopStarter.env(filesDir))
    }

    private fun toggleDesktopKeyboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "keyboard toggle ignored: no attached desktop session")
            return
        }
        session.onUserToggledKeyboard()
    }

    private fun refreshDesktopClipboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "clipboard refresh ignored: no attached desktop session")
            return
        }
        session.onResume()
    }

    private fun toggleDesktopFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (!desktopFullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = true
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = false
        }
    }

    private fun killGuestDesktop() {
        val pid = desktopPid.get()
        if (pid <= 0) {
            Log.w(TAG, "kill ignored: no guest desktop pid stored")
            return
        }
        val rc = try {
            ManualLoader.killGuest(pid.toLong(), SIGTERM)
        } catch (t: Throwable) {
            Log.e(TAG, "killGuest(pid=$pid, SIGTERM) threw ${t.javaClass.simpleName}: ${t.message}", t)
            return
        }
        if (rc == 0) {
            desktopPid.set(NO_PID)
            desktopRunningState.value = false
            desktopLoginRequiredState.value = false
            Log.i(TAG, "sent SIGTERM to guest desktop pid=$pid")
        } else {
            Log.e(TAG, "killGuest(pid=$pid) failed rc=$rc errno=${runCatching { ManualLoader.lastError() }.getOrDefault(-1)}")
        }
    }

    private companion object {
        const val NO_PID = -1
        const val SIGTERM = 15
    }
}

private fun startGuestShell(filesDir: File): TermSession? {
    val rootfs = RootfsInstaller(filesDir).currentRootfsDir()
    if (rootfs == null || !rootfs.isDirectory) {
        Log.w(TAG, "no current rootfs; keeping placeholder")
        return null
    }
    val bashOnHost = File(rootfs, GUEST_PROGRAM_ABS_PATH.trimStart('/'))
    if (!bashOnHost.exists()) {
        Log.e(TAG, "guest bash missing at $bashOnHost; keeping placeholder")
        return null
    }
    val guestEnv = GuestEnv(
        rootfs = rootfs,
        waylandRuntimeDir = File(filesDir, WAYLAND_RUNTIME_DIR_NAME),
    ).build()
    val cwd = File(rootfs, "home/archbox")
    cwd.mkdirs()
    val factory = TerminalSessionFactory(
        guestPtyLauncher = GuestShellPtyLauncher(rootfs),
    )
    return factory.startShell(
        env = guestEnv,
        cols = INITIAL_COLS,
        rows = INITIAL_ROWS,
        cwd = cwd.absolutePath,
    )
}

private class GuestShellPtyLauncher(
    private val rootfs: File,
) : ShellGuestPtyLauncher {

    override fun prepare(
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        cwd: String,
    ): GuestShellSpec {
        val spec = GuestArgvBuilder.build(
            rootfsPath = rootfs.absolutePath,
            guestProgramAbsPath = GUEST_PROGRAM_ABS_PATH,
            args = GUEST_PROGRAM_ARGS,
            env = env,
            cwdHostPath = cwd,
        )
        return GuestShellSpec(
            command = spec.argv,
            env = env,
            cwd = cwd,
        )
    }
}

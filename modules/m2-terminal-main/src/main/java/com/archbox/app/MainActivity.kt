package com.archbox.app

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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.archbox.host.ArchBoxHost
import com.archbox.host.MainActivityHost
import com.archbox.host.createArchBoxHost
import com.archbox.installer.RootfsInstaller
import com.archbox.session.GuestEnv
import com.archbox.shell.TerminalPlaceholderContent
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.terminal.GuestArgvBuilder
import com.archbox.terminal.TermSession
import com.archbox.terminal.host.GuestPtyLauncher as ShellGuestPtyLauncher
import com.archbox.terminal.host.GuestShellSpec
import com.archbox.terminal.host.TerminalHost
import com.archbox.terminal.host.TerminalSessionFactory
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "ArchBoxTerm"

// Merged-usr Arch Linux: bash is /usr/bin/bash (do not use /bin/bash).
private const val GUEST_PROGRAM_ABS_PATH = "/usr/bin/bash"
private val GUEST_PROGRAM_ARGS = listOf("-l")
private const val INITIAL_COLS = 80
private const val INITIAL_ROWS = 24
private const val WAYLAND_RUNTIME_DIR_NAME = ".wayland-rt"

// ArchBox entry point. State/installer wiring lives in com.archbox.host
// (modules/m1-host). This staging copy additionally owns the ONE guest
// terminal session: it is created here, above MainActivityHost/ArchBoxApp
// (never inside the terminal slot, which AnimatedContent disposes on every
// tab switch), and passed down through MainActivityHost's terminalContent
// slot with TerminalHost(owned = false).
class MainActivity : ComponentActivity() {
    private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }

    // Stored mirror of the Compose-held session so onDestroy can close it
    // even though the `remember` state itself is composition-scoped.
    @Volatile
    private var terminalSessionRef: TermSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ArchBoxTheme {
                // `host.startState.rootfsInstalled` (StartUiState.rootfsInstalled:
                // Boolean) is the launch gate. Collected here, above
                // MainActivityHost, so the effect below runs when rootfs
                // detection/install flips it to true regardless of the
                // currently selected tab (MainActivityHost collects the same
                // StateFlow again for rendering; that is fine).
                val startState by host.startState.collectAsStateWithLifecycle()

                var terminalSession by remember { mutableStateOf<TermSession?>(null) }

                // No clear API upstream: TermSession exposes only sendInput/
                // sendBytes/resize/signal/close (verified in TermSession.kt;
                // m1-terminal-wire README §2) — there is no clear(). This
                // lambda is therefore a documented no-op, passed identically
                // to the shell header (MainActivityHost.onClearTerminal) and
                // to TerminalHost(onClear), per m1-terminal-wire.
                val onClearTerminal: () -> Unit = { /* no-op: TermSession has no clear() yet */ }

                // Keyed only on rootfsInstalled: exactly one start attempt
                // per false->true flip. A failed attempt leaves
                // terminalSession null (placeholder shown) and does not
                // retry-loop; a successful one is never restarted.
                LaunchedEffect(startState.rootfsInstalled) {
                    if (!startState.rootfsInstalled || terminalSession != null) {
                        return@LaunchedEffect
                    }
                    try {
                        // Blocking rootfs resolution + PTY creation + fork/exec
                        // all happen inside startGuestShell (TermSession's
                        // constructor does JNI), so run it on Dispatchers.IO.
                        val started = withContext(Dispatchers.IO) {
                            startGuestShell(filesDir)
                        }
                        terminalSession = started
                        terminalSessionRef = started
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        // e.g. IllegalStateException from TermSession when
                        // createPty/forkExecOnPty fails, or UnsatisfiedLinkError
                        // when a native library is missing. Keep the placeholder.
                        Log.e(TAG, "failed to start guest shell; keeping placeholder", t)
                        terminalSession = null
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
                                // Activity owns the session and closes it in
                                // onDestroy; the host must NOT close it on
                                // dispose (tab switches dispose this slot).
                                owned = false,
                            )
                        } else {
                            // Rootfs missing, start still running, or start
                            // failed (see log tag ArchBoxTerm): keep fallback.
                            TerminalPlaceholderContent()
                        }
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            host.close()
            val session = terminalSessionRef
            terminalSessionRef = null
            if (session != null) {
                // TermSession.close() blocks up to ~1.6 s (HUP->TERM->KILL
                // escalation); never run it inline on the main thread.
                Thread(
                    { runCatching { session.close() } },
                    "archpty-main-close-${session.pid}",
                ).apply { isDaemon = true }.start()
            }
        }
        super.onDestroy()
    }
}

/**
 * Resolves the current rootfs and starts the ONE guest shell session.
 * Blocking (file I/O + JNI fork/exec in the TermSession constructor):
 * call only from Dispatchers.IO. Returns null when there is no usable
 * rootfs/bash (caller keeps the placeholder); throws whatever
 * TermSession throws on PTY/exec failure (caller logs + falls back).
 *
 * Verified signatures:
 *  - `class RootfsInstaller(private val filesDir: File, ...)` and
 *    `fun currentRootfsDir(): File?` — an INSTANCE method taking NO
 *    archroot argument. The installer derives
 *    `archrootDir = File(filesDir, ROOTFS_DIR_NAME)` with
 *    `ROOTFS_DIR_NAME = "archroot"`, reads the `<archroot>/current`
 *    marker, and returns `archroot/gen-<n>`.
 *  - `data class GuestEnv(val rootfs: File, val waylandRuntimeDir: File, ...)`
 *    with `fun build(): Map<String, String>` (HOME defaults to
 *    `<rootfs>/home/archbox`, PATH etc. as guest paths).
 *  - `ShellLauncher.startShell(env: Map<String,String>, cols: Int,
 *    rows: Int, cwd: String): TermSession` — note COLS before ROWS here,
 *    the opposite of TermSession's `(rows, cols)` order; the factory maps
 *    them by name. Initial winsize is therefore 80x24 via cols=80/rows=24.
 */
private fun startGuestShell(filesDir: File): TermSession? {
    val rootfs = RootfsInstaller(filesDir).currentRootfsDir()
    if (rootfs == null || !rootfs.isDirectory) {
        Log.w(TAG, "no current rootfs under ${File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME)}; keeping placeholder")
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

/**
 * Binds the current [rootfs] to the factory seam. Verified signatures:
 *  - `interface GuestPtyLauncher { fun prepare(env: Map<String,String>,
 *    cols: Int, rows: Int, cwd: String): GuestShellSpec }`
 *    (com.archbox.terminal.host — imported aliased above because the
 *    native object shares the simple name).
 *  - `data class GuestShellSpec(val command: List<String>,
 *    val env: Map<String,String>, val cwd: String,
 *    val onExit: ((exitCode: Int) -> Unit)? = null)`.
 *
 * Why this does NOT call the native guest launcher directly (verified):
 *  - `com.archbox.terminal.GuestPtyLauncher` (object) declares
 *    `external fun forkExecGuestOnPty(masterFd: Int, slaveName: String,
 *    rootfsPath: String, guestProgramAbsPath: String,
 *    args: Array<String>, env: Array<String>, cwdHostPath: String): Int`.
 *  - But `TermSession(command: List<String>, env: Map<String,String> =
 *    emptyMap(), cwd: String, rows: Int = 24, cols: Int = 80,
 *    var onExit: ((exitCode: Int) -> Unit)? = null)` has NO constructor
 *    or parameter accepting a masterFd/slaveName/pid or a launcher
 *    lambda: its init creates the PTY (`NativePty.createPty(): Array<Any>?`)
 *    and forks the child (`NativePty.forkExecOnPty`) itself. And
 *    [prepare] runs BEFORE createPty, so no masterFd/slaveName exists
 *    yet to hand to forkExecGuestOnPty. Calling it from MainActivity
 *    would need our own createPty, leaving a forked guest with no
 *    TermSession to drive it (TerminalHost needs a TermSession).
 *
 * So guest exec is carried as TermSession `command` argv instead:
 * `GuestArgvBuilder.build(rootfsPath, guestProgramAbsPath, args, env,
 * cwdHostPath).argv` is exactly the argv pty_guest.c builds inside
 * forkExecGuestOnPty — `[<rootfs>/lib/ld-linux-aarch64.so.1,
 * --library-path, <rootfs>/usr/lib:<rootfs>/lib,
 * <rootfs>/usr/bin/bash, -l]` — and TermSession then execs that host
 * argv via NativePty.forkExecOnPty, which runs the guest bash under
 * the guest ld-linux. If TermSession ever gains a launcher-lambda
 * constructor, this prepare() body is the single place to swap to a
 * direct forkExecGuestOnPty call (losing only the weak guestTrapInstall
 * hook, which today is unreachable through TermSession anyway).
 *
 * cols/rows are intentionally unused here: the PTY winsize is applied
 * authoritatively by TermSession before exec. GuestShellSpec.env/cwd
 * pass the caller's GuestEnv map and `<rootfs>/home/archbox` cwd
 * through unchanged (TermSession merges TERM/PATH/HOME defaults
 * underneath the caller-supplied env).
 */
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

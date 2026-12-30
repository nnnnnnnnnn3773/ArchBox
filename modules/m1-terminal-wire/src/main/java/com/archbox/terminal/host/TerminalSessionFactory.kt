package com.archbox.terminal.host

import com.archbox.terminal.TermSession

/**
 * Seam between the UI/host layer and whatever actually launches a guest
 * shell. `MainActivity` (or a future ViewModel) depends only on this
 * interface; production binds [TerminalSessionFactory], tests can bind a
 * fake returning a real-but-unused or stubbed session.
 *
 * Threading: implementations may block (PTY creation + `forkExec` happen
 * inside the [TermSession] constructor) — call off the main thread
 * (e.g. `Dispatchers.IO`). Throws [IllegalStateException] when the PTY
 * cannot be created or exec fails (propagated from [TermSession]).
 *
 * NOTE the parameter order — `cols` before `rows` — is the opposite of
 * [TermSession]'s constructor (`rows`, `cols`). [TerminalSessionFactory]
 * maps by named arguments so the swap cannot happen silently; do not
 * "fix" this order here without fixing every call site.
 */
interface ShellLauncher {
    /**
     * @param env extra `"KEY" to "value"` entries; `TERM`/`PATH`/`HOME`
     *   defaults are supplied underneath by [TermSession] (caller wins). The
     *   Android app's own environment is never inherited.
     * @param cols/rows initial window size, applied before exec so the
     *   shell's first `TIOCGWINSZ` already sees it.
     * @param cwd working directory for the child (guest rootfs path).
     */
    fun startShell(
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        cwd: String,
    ): TermSession
}

/**
 * Everything [TerminalSessionFactory] needs to build a [TermSession],
 * as resolved by a [GuestPtyLauncher]. There is deliberately NO pid/fd
 * here: see the factory KDoc.
 *
 * @param command argv for the guest process, resolved via the guest `PATH`
 *   (from [env]) like `execvp`; absolute/rootfs-prefixed paths recommended.
 * @param onExit exit watcher, invoked exactly once on the session's waiter
 *   thread (never main — hop threads in the callback). `null` allowed.
 */
data class GuestShellSpec(
    val command: List<String>,
    val env: Map<String, String>,
    val cwd: String,
    val onExit: ((exitCode: Int) -> Unit)? = null,
)

/**
 * Guest-side seam implemented by the future `m1-pty-guest` module
 * (`GuestPtyLauncher`). The guest launcher owns everything rootfs-specific
 * and must NOT construct [TermSession] itself; it only resolves the spec:
 *
 *  1. validate/locate the extracted rootfs at [cwd] (fail fast here with a
 *     clear message instead of a cryptic exec failure downstream);
 *  2. pick `command`, e.g. `listOf("$cwd/bin/sh", "-l")`, or a proot-style
 *     argv prefix if the guest runs under proot (`proot ... /bin/sh -l`) —
 *     a bare `"/bin/sh"` resolves against HOST paths, so only use it when
 *     the launcher guarantees guest-rooted exec;
 *  3. merge guest env (e.g. guest `PATH` binary dirs, `HOME=/root`) over the
 *     caller's [env] — [TermSession] still supplies `TERM`/`PATH`/`HOME`
 *     defaults underneath whatever is returned here;
 *  4. wrap the exit watcher: record exit state, notify the UI store on the
 *     main thread (the callback arrives on the waiter thread).
 *
 * [cols]/[rows] are passed through for launchers that want to size the
 * guest up-front (e.g. proot `--win-size` style flags); the PTY winsize is
 * always applied authoritatively by [TermSession] before exec.
 */
interface GuestPtyLauncher {
    fun prepare(
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        cwd: String,
    ): GuestShellSpec
}

/**
 * Default [ShellLauncher]: builds a [TermSession] from a [GuestShellSpec]
 * (from [guestPtyLauncher], or the defaults below when no guest launcher
 * is bound — useful for host-native `/bin/sh` bring-up/tests).
 *
 * IMPORTANT — why there is no pid/fd plumbing here: the brief for this
 * factory assumed a launcher result carrying "given pid/fd/exit watcher".
 * The actual [TermSession] constructor (TermSession.kt:65-72) is
 * `(command, env = emptyMap(), cwd, rows = 24, cols = 80, onExit = null)`
 * and its `init` creates the PTY (`NativePty.createPty()`) and forks the
 * child (`forkExecOnPty`) itself, exposing the results as read-only
 * `val pid` / `val masterFd` afterwards. There is no constructor (and no
 * secondary constructor/factory) accepting a pid or fd, and inventing one
 * would also have to re-home the reader/waiter threads that `init` starts.
 * So this factory passes exactly the constructor's real inputs —
 * `command`/`env`/`cwd`/`rows`/`cols`/`onExit` — mapping [ShellLauncher]'s
 * `(cols, rows)` order onto the constructor's `(rows, cols)` with named
 * arguments. If fd-injection is ever needed (e.g. attaching to a
 * pre-forked guest), it requires a new upstream `TermSession` constructor;
 * this file is then the single place to change. The exit watcher maps to
 * the constructor's `onExit` parameter (a `var`, settable post-construction
 * too, but prefer passing it here so no exit can be missed).
 *
 * @param guestPtyLauncher `m1-pty-guest` implementation, or `null` for the
 *   default spec built from [defaultCommand]/[env]/[cwd]/[onExit] args.
 * @param defaultCommand fallback argv when no guest launcher is bound.
 * @param onExit fallback exit watcher when neither the guest spec nor the
 *   call site provides one.
 */
class TerminalSessionFactory(
    private val guestPtyLauncher: GuestPtyLauncher? = null,
    private val defaultCommand: List<String> = listOf("/bin/sh", "-l"),
    private val onExit: ((exitCode: Int) -> Unit)? = null,
) : ShellLauncher {

    override fun startShell(
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        cwd: String,
    ): TermSession {
        val spec = guestPtyLauncher?.prepare(env, cols, rows, cwd)
        // Named arguments are load-bearing: ShellLauncher order is
        // (cols, rows), TermSession's is (rows, cols).
        return TermSession(
            command = spec?.command ?: defaultCommand,
            env = spec?.env ?: env,
            cwd = spec?.cwd ?: cwd,
            rows = rows.coerceAtLeast(1),
            cols = cols.coerceAtLeast(1),
            onExit = spec?.onExit ?: onExit,
        )
    }
}

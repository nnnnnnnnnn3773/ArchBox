package com.archbox.session

import androidx.annotation.StringRes
import com.archbox.app.R
import com.archbox.session.adapter.GuestExecException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Native plug point. The real implementation (fork/exec under
 * proot/chroot + shim) lives in the native module and is injected into
 * [GuestSessionManager]; this module never execs anything itself.
 *
 * Contract for implementors:
 * - [exec] starts `argv` (guest-absolute paths such as `/bin/bash` are
 *   interpreted inside the guest rootfs by the native layer), applies
 *   [env] verbatim — in particular XDG_RUNTIME_DIR (see GuestEnv KDoc) —
 *   sets the working directory, and returns the guest pid (> 0) as soon
 *   as the process is started. It must NOT block until termination.
 * - [kill] delivers [signal] (SIGTERM=15 / SIGKILL=9) to [pid].
 * - [isAlive] reports whether [pid] still runs.
 * - [waitFor] blocks until [pid] is reaped and returns its exit code:
 *   0..255 for a normal exit, 128+signal when killed by a signal.
 * - All methods are blocking and may be called only from the IO
 *   dispatcher (the manager guarantees this). Implementations must be
 *   thread-safe.
 */
interface GuestLauncher {
    fun exec(argv: List<String>, env: Map<String, String>, cwd: File?): Int
    fun kill(pid: Int, signal: Int): Boolean
    fun isAlive(pid: Int): Boolean
    fun waitFor(pid: Int): Int
}

/** Lifecycle of the single interactive guest session tracked by the manager. */
sealed interface SessionState {
    object Idle : SessionState
    data class Running(val pid: Int, val argv: List<String>) : SessionState
    data class Stopping(val pid: Int) : SessionState
    object Stopped : SessionState
    /**
     * [message] is the EN fallback (unchanged). When the failure originated
     * in this layer (or in a [GuestExecException] from the launcher adapter),
     * [messageRes]/[messageArgs] carry the localizable form for the Android
     * boundary (`resources.getString(messageRes, *messageArgs)`); `0` means
     * pass-through EN text only.
     */
    data class Failed(
        val message: String,
        @StringRes val messageRes: Int = 0,
        val messageArgs: List<Any?> = emptyList(),
    ) : SessionState
}

/**
 * Thrown by [GuestSessionManager.startProgram] while a session is already
 * running. Subtype of [IllegalStateException] (existing catch sites keep
 * working); carries the localizable form because no [SessionState.Failed]
 * is recorded on this path. EN [message] fallback unchanged.
 */
class GuestSessionAlreadyRunningException(val pid: Int) : IllegalStateException(
    "Guest session already running (pid=$pid); call stop() first"
) {
    @StringRes
    val messageRes: Int = R.string.engine_session_already_running

    val messageArgs: List<Any?> = listOf(pid)
}

/**
 * Outcome of one provisioning command. [exitCode] is -1 when the command never started.
 *
 * [error] is the EN fallback (unchanged). [errorRes]/[errorArgs] carry the
 * localizable form when the failure originated in this layer (or a
 * propagated [GuestExecException]); `0` means pass-through EN text only.
 */
data class ProvisioningResult(
    val argv: List<String>,
    val pid: Int,
    val exitCode: Int,
    val error: String? = null,
    @StringRes val errorRes: Int = 0,
    val errorArgs: List<Any?> = emptyList(),
)

/**
 * Owns the interactive guest session (shell or program) and runs
 * provisioning commands through an injected [GuestLauncher].
 *
 * Threading: every entry point is `suspend` and every launcher call is
 * dispatched on [ioDispatcher] (Dispatchers.IO by default). Callers may
 * invoke from any dispatcher — typically `lifecycleScope` — but must
 * never call a [GuestLauncher] directly on the main thread.
 *
 * Only one interactive session runs at a time; [startShell] /
 * [startProgram] throw [IllegalStateException] while one is alive.
 * Provisioning commands are independent short-lived pids and do not
 * touch the interactive [state].
 */
class GuestSessionManager(
    private val launcher: GuestLauncher,
    private val envProvider: () -> Map<String, String>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultCwd: File? = null,
    private val termGraceMs: Long = DEFAULT_TERM_GRACE_MS,
    private val killGraceMs: Long = DEFAULT_KILL_GRACE_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    /** Convenience constructor taking a fixed [GuestEnv]. For dynamic env (e.g. changing Pulse server) use the primary constructor with a lambda. */
    constructor(
        launcher: GuestLauncher,
        guestEnv: GuestEnv,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        defaultCwd: File? = null,
    ) : this(launcher, { guestEnv.build() }, ioDispatcher, defaultCwd)

    init {
        require(termGraceMs >= 0) { "termGraceMs must be >= 0" }
        require(killGraceMs >= 0) { "killGraceMs must be >= 0" }
        require(pollIntervalMs > 0) { "pollIntervalMs must be > 0" }
    }

    private val mutex = Mutex()
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _currentPid = MutableStateFlow<Int?>(null)
    val currentPid: StateFlow<Int?> = _currentPid.asStateFlow()

    /** Snapshot of the tracked pid, or null when no interactive session is running. */
    val pid: Int?
        get() = _currentPid.value

    /** Starts `/bin/bash -l -i` inside the guest. Returns the guest pid. */
    suspend fun startShell(shell: String = "/bin/bash"): Int =
        startProgram(shell, listOf("-l", "-i"))

    /**
     * Starts [program] (guest-absolute or launcher-resolved path) with
     * [args] as the single interactive session. Returns the guest pid.
     */
    suspend fun startProgram(
        program: String,
        args: List<String> = emptyList(),
        cwd: File? = defaultCwd,
    ): Int {
        require(program.isNotBlank()) { "program must not be blank" }
        return mutex.withLock {
            val running = _state.value as? SessionState.Running
            if (running != null) {
                if (isAliveOnIo(running.pid)) {
                    throw GuestSessionAlreadyRunningException(running.pid)
                }
                // Stale: process ended without stop() being called.
                _currentPid.value = null
                _state.value = SessionState.Stopped
            }
            val argv = listOf(program) + args
            val pid = try {
                withContext(ioDispatcher) { launcher.exec(argv, envProvider(), cwd) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = failedState(t)
                throw t
            }
            if (pid <= 0) {
                _state.value = SessionState.Failed(
                    message = "launcher returned invalid pid=$pid for $argv",
                    messageRes = R.string.engine_session_invalid_pid,
                    messageArgs = listOf(pid, argv.toString()),
                )
                throw IllegalStateException("launcher returned invalid pid=$pid")
            }
            _currentPid.value = pid
            _state.value = SessionState.Running(pid, argv)
            pid
        }
    }

    /** Stops the tracked interactive session (no-op returning [EXIT_NOT_REAPED] when none runs: nothing to reap). */
    suspend fun stop(): Int {
        val tracked = _currentPid.value ?: return EXIT_NOT_REAPED
        return stop(tracked)
    }

    /**
     * Escalates SIGTERM -> SIGKILL for [pid]: sends SIGTERM, waits up to
     * [termGraceMs], then SIGKILL and waits up to [killGraceMs], polling
     * [GuestLauncher.isAlive] every [pollIntervalMs]. Reaps via
     * [GuestLauncher.waitFor] and returns the exit code. Returns
     * [EXIT_NOT_REAPED] (-1) if the process is still alive after
     * SIGKILL+grace; the pid stays tracked so stop(pid) can be retried.
     * For the tracked interactive pid this drives state Running ->
     * Stopping -> Stopped (or Failed, retaining the pid, when still alive).
     */
    suspend fun stop(pid: Int): Int = mutex.withLock {
        if (_currentPid.value != pid) {
            // Not the tracked session (e.g. an external pid): escalate without touching state.
            return@withLock killAndWait(pid)
        }
        _state.value = SessionState.Stopping(pid)
        val exitCode = try {
            killAndWait(pid)
        } catch (e: CancellationException) {
            throw e // state stays Stopping; caller may retry stop(pid)
        } catch (t: Throwable) {
            val cause = t.message ?: t.javaClass.simpleName
            _state.value = SessionState.Failed(
                message = "stop(pid=$pid) failed: $cause",
                messageRes = R.string.engine_session_stop_failed,
                messageArgs = listOf(pid, cause),
            )
            throw t
        }
        if (exitCode == EXIT_NOT_REAPED) {
            _state.value = SessionState.Failed(
                message = "pid=$pid still alive after SIGKILL",
                messageRes = R.string.engine_session_still_alive,
                messageArgs = listOf(pid),
            )
            exitCode
        } else {
            _currentPid.value = null
            _state.value = SessionState.Stopped
            exitCode
        }
    }

    /**
     * Runs [commands] sequentially (guest argv lists, e.g.
     * `listOf("pacman", "-Syu", "--noconfirm")`), capturing each exit
     * code. A non-zero exit does not abort the sequence unless
     * [stopOnFailure] is true. A command that fails to start is recorded
     * with pid=-1, exitCode=-1 and [ProvisioningResult.error] set.
     */
    suspend fun runProvisioningCommands(
        commands: List<List<String>>,
        stopOnFailure: Boolean = false,
        cwd: File? = null,
    ): List<ProvisioningResult> {
        val results = mutableListOf<ProvisioningResult>()
        for (argv in commands) {
            if (argv.isEmpty() || argv.first().isBlank()) {
                results += ProvisioningResult(
                    argv, pid = -1, exitCode = -1, error = "empty command",
                    errorRes = R.string.engine_provision_empty_command,
                )
                if (stopOnFailure) break else continue
            }
            val result = try {
                val pid = withContext(ioDispatcher) {
                    launcher.exec(argv, envProvider(), cwd ?: defaultCwd)
                }
                val exitCode = withContext(ioDispatcher) { launcher.waitFor(pid) }
                ProvisioningResult(argv, pid, exitCode)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t is GuestExecException && t.messageRes != 0) {
                    ProvisioningResult(
                        argv, pid = -1, exitCode = -1,
                        error = t.message ?: t.javaClass.simpleName,
                        errorRes = t.messageRes,
                        errorArgs = t.messageArgs,
                    )
                } else {
                    ProvisioningResult(
                        argv, pid = -1, exitCode = -1,
                        error = t.message ?: t.javaClass.simpleName,
                    )
                }
            }
            results += result
            if (stopOnFailure && result.exitCode != 0) break
        }
        return results
    }

    private suspend fun killAndWait(pid: Int): Int {
        withContext(ioDispatcher) { launcher.kill(pid, SIGTERM) }
        if (awaitExit(pid, termGraceMs)) {
            return withContext(ioDispatcher) { launcher.waitFor(pid) }
        }
        withContext(ioDispatcher) { launcher.kill(pid, SIGKILL) }
        if (awaitExit(pid, killGraceMs)) {
            return withContext(ioDispatcher) { launcher.waitFor(pid) }
        }
        return EXIT_NOT_REAPED
    }

    private suspend fun awaitExit(pid: Int, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) return !isAliveOnIo(pid)
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (!isAliveOnIo(pid)) return true
            if (System.nanoTime() >= deadlineNanos) return !isAliveOnIo(pid)
            delay(pollIntervalMs)
        }
    }

    private suspend fun isAliveOnIo(pid: Int): Boolean =
        withContext(ioDispatcher) { launcher.isAlive(pid) }

    /**
     * Failed state for a launcher [Throwable]: EN [SessionState.Failed.message]
     * pass-through, plus the propagated [GuestExecException] res/args when the
     * adapter supplied them (other throwables stay EN-only, `messageRes = 0`).
     */
    private fun failedState(t: Throwable): SessionState.Failed =
        if (t is GuestExecException && t.messageRes != 0) {
            SessionState.Failed(
                message = t.message ?: t.javaClass.simpleName,
                messageRes = t.messageRes,
                messageArgs = t.messageArgs,
            )
        } else {
            SessionState.Failed(t.message ?: t.javaClass.simpleName)
        }

    companion object {
        const val SIGTERM = 15
        const val SIGKILL = 9

        /** Returned by stop() when nothing was reaped: no tracked session, or the process survives SIGKILL + grace. */
        const val EXIT_NOT_REAPED = -1

        const val DEFAULT_TERM_GRACE_MS = 3_000L
        const val DEFAULT_KILL_GRACE_MS = 2_000L
        const val DEFAULT_POLL_INTERVAL_MS = 100L
    }
}

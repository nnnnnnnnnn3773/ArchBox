package com.archbox.provision

import com.archbox.installer.EngineMessages
import com.archbox.installer.MessageKey
import com.archbox.session.GuestSessionManager

/**
 * Outcome of running ONE planned command through a [ProvisionExecutor].
 *
 * The distinction between `null` and `""` tails is load-bearing:
 * - `stdoutTail`/`stderrTail` == `null` means output capture was
 *   **unavailable** for this run (the default manager adapter, see
 *   [ManagerProvisionExecutor]);
 * - `""` means capture was available and the command produced no output
 *   on that stream.
 *
 * Tails are expected to already be bounded by the executor (last N
 * chars/lines); `ProvisionRunner` re-bounds them defensively.
 *
 * @property pid guest pid, or -1 when the command never started.
 * @property exitCode 0..255 for a normal exit, 128+signal when killed,
 *   -1 when the command never started or was never reaped.
 * @property error launcher/start failure text (same role as
 *   `ProvisioningResult.error` in the session layer), or, when
 *   [timedOut], why no reap happened. Null for an ordinary exit.
 * @property timedOut the executor's own timeout budget ([timeoutMs]
 *   passed to `ProvisionExecutor.run`) expired and the process was
 *   killed (capturing adapter) or abandoned (manager adapter). A
 *   timeout is never a tolerated outcome.
 */
data class ProvisionExecution(
    val pid: Int = -1,
    val exitCode: Int,
    val stdoutTail: String? = null,
    val stderrTail: String? = null,
    /** EN fallback error text (unchanged). */
    val error: String? = null,
    val timedOut: Boolean = false,
    /** Localizable form of [error] when this layer originated it; null = pass-through. */
    val errorKey: MessageKey? = null,
    val errorArgs: List<Any?> = emptyList()
) {
    /** Localized [error]: via [errorKey] when present, else the EN [error] as-is. */
    fun errorFor(isRussian: Boolean): String? =
        errorKey?.let { EngineMessages.format(it, isRussian, errorArgs) } ?: error
}

/**
 * Seam between `ProvisionRunner` (plan order, tolerance, timeout policy,
 * structured results) and whatever actually starts guest processes.
 *
 * Why this seam exists: `GuestSessionManager.runProvisioningCommands`
 * today returns only argv/pid/exitCode/error per command — no
 * stdout/stderr, and it blocks inside `waitFor`, so the pid is unknown
 * until the command has already exited. That makes both stderr capture
 * and kill-on-timeout impossible through the manager alone (see
 * [ManagerProvisionExecutor]). A capturing implementation plugged in
 * here (in the main session, on top of the native launcher from
 * m1-launcher-adapter, which owns the process pipes and gets the pid
 * back from `exec` immediately) supplies real tails and a hard kill,
 * with **zero changes to the runner or the plan** — only the executor
 * instance passed to `ProvisionRunner.runAll` changes.
 *
 * Contract for implementors:
 * - Apply [env] **verbatim** to the guest process, in particular
 *   `XDG_RUNTIME_DIR` (absolute Android path exemption, see GuestEnv)
 *   and `ARCHBOX_ROOT`. Never path-rewrite, prefix, or filter entries.
 * - [env] is already the command's *effective* env from the plan
 *   (`PlannedProvisionCommand.environment`); implementors must not merge
 *   anything else into it silently.
 * - Honour [timeoutMs] as a hard budget *inside* the executor: it owns
 *   the pid, so on expiry it must kill (SIGTERM, grace, SIGKILL, reap —
 *   the session layer's `killAndWait` escalation is the reference:
 *   signals 15/9, ~3 s / ~2 s graces) and return with `timedOut=true`.
 *   Do not rely on cancelling a blocking `waitFor` to enforce the
 *   budget: a watchdog that kills by pid, or an `isAlive` poll loop,
 *   fires on time; coroutine cancellation of a thread blocked in
 *   `waitFor` does not.
 * - On caller coroutine cancellation, do the same kill-and-reap best
 *   effort (under `NonCancellable`), then rethrow the
 *   `CancellationException`. A cancelled provisioning run must not
 *   leave a guest `pacman-key`/`useradd` running behind it.
 * - Never throw for an ordinary non-zero guest exit: encode it in
 *   [ProvisionExecution.exitCode]. Reserve exceptions for caller
 *   cancellation; encode even launcher start failures as
 *   `exitCode=-1` + [ProvisionExecution.error]. (The runner also guards
 *   against a throwing executor, but contract-conforming executors make
 *   that path unreachable.)
 * - Bound captured tails to the last portion (chars or lines) and keep
 *   draining the pipes even after the bound is reached — discarding
 *   overflow — or the child will block forever on a full pipe.
 * - Must be safe to call sequentially from the runner's coroutine;
 *   blocking launcher calls belong on `Dispatchers.IO`.
 *
 * @property capturesOutput whether [ProvisionExecution] tails carry real
 *   captured output (`true`) or are always null (`false`, manager
 *   adapter). Used only for honest logging/UI copy; the runner keys off
 *   the per-result null tails, not this flag.
 */
interface ProvisionExecutor {
    val capturesOutput: Boolean
        get() = false

    /**
     * Runs [command] (one planned step) to exit, timeout-kill, or caller
     * cancellation, applying [env] verbatim. [timeoutMs] is the hard
     * per-command budget from the plan (`command.timeoutMs`).
     */
    suspend fun run(
        command: PlannedProvisionCommand,
        env: Map<String, String>,
        timeoutMs: Long
    ): ProvisionExecution
}

/**
 * Default [ProvisionExecutor]: delegates each planned command, one at a
 * time, to `GuestSessionManager.runProvisioningCommands`.
 *
 * Limitations (inherent to the manager's current API, not to this
 * adapter):
 * - **No output capture**: `GuestLauncher.exec` returns only a pid and
 *   exposes no pipes, so `stdoutTail`/`stderrTail` are always null here.
 *   Tolerances that match stderr substrings therefore cannot fire on
 *   this path; exit-code tolerances (e.g. `useradd` exit 9) still work.
 * - **No hard timeout kill**: the pid is only revealed after the command
 *   exits, so nothing can be killed mid-run. The runner's
 *   `withTimeoutOrNull` backstop still *reports* a timeout, but the
 *   guest process keeps running until it exits on its own (the blocked
 *   `waitFor` is not interruptible). Do not start a retry against the
 *   same rootfs until that process is known gone — with this adapter,
 *   prefer the generous built-in budgets (120 s default, 300 s for
 *   `pacman-key --init`).
 * - **Session-layer error resources are not propagated**: a manager
 *   [com.archbox.session.ProvisioningResult.errorRes] rides along on the
 *   manager result only; this adapter forwards the EN `error` string (the
 *   provision layer is pure Kotlin, so it keys its own errors — timeout,
 *   no-result — via [MessageKey] instead; follow-up can add a res→key table).
 * - **[env] is not applied per command**: `runProvisioningCommands`
 *   takes no env and uses the manager's `envProvider()`. The main
 *   session must therefore construct the manager with the *same* env
 *   it passes to `ProvisionRunner.runAll(manager, rootfs, env, log)`
 *   (e.g. `GuestSessionManager(launcher, { env })` or the
 *   `GuestSessionManager(launcher, guestEnv)` convenience constructor),
 *   or a capturing executor that applies `env` itself.
 *
 * Cancellation behaves as well as the manager allows: exec/waitFor run
 * on the manager's IO dispatcher, so a caller cancellation takes effect
 * once the current blocking `waitFor` returns (i.e. when the command
 * exits); the runner checks `ensureActive()` between commands.
 *
 * Threading: all blocking work happens inside the manager on its IO
 * dispatcher; this adapter adds no threads of its own.
 */
class ManagerProvisionExecutor(
    private val manager: GuestSessionManager
) : ProvisionExecutor {

    override val capturesOutput: Boolean = false

    override suspend fun run(
        command: PlannedProvisionCommand,
        env: Map<String, String>,
        timeoutMs: Long
    ): ProvisionExecution {
        // env/timeoutMs are intentionally not forwarded: the manager owns
        // the env (its envProvider) and reveals no pid to kill on timeout.
        // See the class KDoc — the main session wires env equality itself.
        val results = manager.runProvisioningCommands(
            commands = listOf(command.argv),
            stopOnFailure = true,
            cwd = command.workingDirectoryOnHost
        )
        val result = results.firstOrNull()
            ?: return ProvisionExecution(
                pid = -1,
                exitCode = -1,
                error = EngineMessages.en(
                    MessageKey.PROVISION_NO_RESULT, command.argv.joinToString(" ")
                ),
                errorKey = MessageKey.PROVISION_NO_RESULT,
                errorArgs = listOf(command.argv.joinToString(" ")),
            )
        return ProvisionExecution(
            pid = result.pid,
            exitCode = result.exitCode,
            stdoutTail = null,
            stderrTail = null,
            error = result.error
        )
    }
}

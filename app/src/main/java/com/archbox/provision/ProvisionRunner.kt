package com.archbox.provision

import com.archbox.installer.EngineMessages
import com.archbox.installer.MessageKey
import com.archbox.installer.Provisioner
import com.archbox.session.GuestSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Record of one executed planned command, in plan order.
 *
 * [stdoutTail]/[stderrTail] `null` means capture was unavailable for this
 * run (manager adapter), `""` means captured-but-empty.
 * [tolerated] is true only when a non-zero exit was accepted by the
 * command's [FailureTolerance] (and never for a timeout).
 */
data class CommandOutcome(
    val index: Int,
    val id: String,
    val argv: List<String>,
    val description: String,
    val pid: Int,
    val exitCode: Int,
    val stdoutTail: String?,
    val stderrTail: String?,
    val error: String?,
    val timedOut: Boolean,
    val durationMs: Long,
    val tolerated: Boolean,
    /** Localizable form of [error] when this layer originated it; null = pass-through EN. */
    val errorKey: MessageKey? = null,
    val errorArgs: List<Any?> = emptyList()
) {
    /** Localized [error]: via [errorKey] when present, else the EN [error] as-is. */
    fun errorFor(isRussian: Boolean): String? =
        errorKey?.let { EngineMessages.format(it, isRussian, errorArgs) } ?: error
    /** True iff at least one output stream was actually captured. */
    val captureAvailable: Boolean
        get() = stderrTail != null || stdoutTail != null
}

/**
 * Structured result of a whole provisioning plan run.
 *
 * [Success] means every command exited 0 or was tolerated (tolerated
 * entries are present in [outcomes] with `tolerated=true` so the UI can
 * say "user already exists — ok"). [Failure] stops at the first
 * non-tolerated failure: [outcomes] holds every command that ran, the
 * failed one last, and the flattened fields are the UI-facing summary
 * (step index, descriptor, exit code, stderr tail) without needing to
 * dig into the outcome list.
 */
sealed class ProvisionResult {
    abstract val outcomes: List<CommandOutcome>

    data class Success(
        override val outcomes: List<CommandOutcome>,
        val totalDurationMs: Long
    ) : ProvisionResult()

    data class Failure(
        override val outcomes: List<CommandOutcome>,
        /** The descriptor that failed, verbatim from the plan. */
        val command: PlannedProvisionCommand,
        val exitCode: Int,
        val stderrTail: String?,
        val error: String?,
        val timedOut: Boolean
    ) : ProvisionResult() {
        /** Index of [command] within the plan (0-based). */
        val commandIndex: Int
            get() = command.index

        /** The failed command's outcome (always the last of [outcomes]). */
        val failedOutcome: CommandOutcome?
            get() = outcomes.lastOrNull()

        /** Localizable form of [error], forwarded from [failedOutcome]. */
        val errorKey: MessageKey?
            get() = failedOutcome?.errorKey

        val errorArgs: List<Any?>
            get() = failedOutcome?.errorArgs ?: emptyList()

        /** Localized [error]: via [errorKey] when present, else the EN [error] as-is. */
        fun errorFor(isRussian: Boolean): String? =
            failedOutcome?.errorFor(isRussian) ?: error
    }
}

/**
 * Runner knobs.
 *
 * @property executorGraceMs extra time granted to the executor beyond
 *   the per-command timeout before the runner declares a timeout. A
 *   contract-conforming capturing executor enforces the timeout itself
 *   (kill + reap) and returns inside this grace; the grace only absorbs
 *   kill/reap latency and broken-adapter overruns.
 * @property tailLimitChars hard cap applied to stored stdout/stderr
 *   tails (keeping the LAST chars). Executors should bound earlier;
 *   this is a defensive re-bound.
 * @property logStderrLines max stderr-tail lines echoed to the log
 *   callback per failed/tolerated command.
 */
data class ProvisionRunnerConfig(
    val executorGraceMs: Long = 10_000L,
    val tailLimitChars: Int = 8_192,
    val logStderrLines: Int = 20
) {
    init {
        require(executorGraceMs >= 0L) { "ProvisionRunnerConfig.executorGraceMs must be >= 0" }
        require(tailLimitChars > 0) { "ProvisionRunnerConfig.tailLimitChars must be > 0" }
        require(logStderrLines >= 0) { "ProvisionRunnerConfig.logStderrLines must be >= 0" }
    }
}

/** Keeps only the last [maxChars] chars of [text]; null stays null (capture unavailable). */
internal fun tailChars(text: String?, maxChars: Int): String? {
    if (text == null) return null
    if (maxChars <= 0 || text.length <= maxChars) return text
    return text.substring(text.length - maxChars)
}

/**
 * Executes a [ProvisionPlan]'s guest commands in order through a
 * [ProvisionExecutor], stopping at the first non-tolerated failure.
 *
 * Fail-fast: unlike `GuestSessionManager.runProvisioningCommands` with
 * `stopOnFailure=false`, a failed step (e.g. `pacman-key --populate`)
 * must not be followed by dependent steps (`useradd` running against a
 * keyring-less guest helps nobody). Tolerated failures (see
 * [FailureTolerance]) are logged and execution continues.
 *
 * Timeout has two layers:
 * 1. the executor's own budget (`command.timeoutMs`), enforced inside
 *    the executor, which owns the pid and can kill + reap — this is
 *    the layer that actually stops a slow `pacman-key --init` at
 *    300 s (defaults: 120 s per command, see [ProvisionPlanConfig]);
 * 2. a runner backstop, `withTimeoutOrNull(timeoutMs + grace)`, that
 *    turns a non-returning executor into a structured
 *    `Failure(timedOut=true)`.
 *
 * Honesty note for the default wiring
 * ([runAll] with a `GuestSessionManager`, via [ManagerProvisionExecutor]):
 * layer 1 cannot kill — the manager reveals no pid until exit — and
 * layer 2 cannot interrupt the manager's blocking `waitFor`, so a
 * "timeout" there is reported only once the command actually exits,
 * and the guest process may outlive the reported failure. Use generous
 * budgets and wait before retrying. A capturing executor removes both
 * caveats; the runner code is identical either way.
 *
 * Caller cancellation propagates as [CancellationException] (never as a
 * [ProvisionResult.Failure]); contract-conforming executors kill and
 * reap their process first. Between commands the runner checks
 * `ensureActive()`, so a cancellation that lands while a blocking
 * manager-adapter `waitFor` is in flight takes effect before the next
 * command starts.
 *
 * Retry semantics (the UI's Retry button): re-run the WHOLE plan from
 * index 0. Every step is retry-safe — `pacman-key --init`/
 * `--populate` tolerate an existing keyring, `useradd` tolerates exit 9
 * (user exists), `usermod --lock` is idempotent, and the `Provisioner`
 * file steps are atomic and idempotent — so resume-from-failure-index
 * bookkeeping would only add states in which an earlier step's success
 * was recorded against different guest state. See README-INTEGRATION.md.
 */
object ProvisionRunner {

    /**
     * Core entry point: runs [plan] through [executor].
     *
     * Unit-testable without any guest: pass a fake [ProvisionExecutor]
     * returning canned [ProvisionExecution]s and a recording [log].
     */
    suspend fun runAll(
        plan: ProvisionPlan,
        executor: ProvisionExecutor,
        log: (String) -> Unit,
        config: ProvisionRunnerConfig = ProvisionRunnerConfig()
    ): ProvisionResult {
        val startedNanos = System.nanoTime()
        val outcomes = mutableListOf<CommandOutcome>()

        log(
            "[provision] ${plan.commands.size} guest command(s); " +
                "ARCHBOX_ROOT=${plan.env["ARCHBOX_ROOT"]} " +
                "(capture ${if (executor.capturesOutput) "available" else "unavailable — exit codes only"})"
        )
        plan.warnings.forEach { log("[provision] warning: $it") }
        if (plan.commands.isEmpty()) {
            log("[provision] warning: plan has no guest commands; nothing to run")
        }

        for (command in plan.commands) {
            currentCoroutineContext().ensureActive()
            val label = "[${command.index + 1}/${plan.commands.size}] ${command.id}"
            log("$label ${command.argv.joinToString(" ")} — ${command.description}")

            val commandStartedNanos = System.nanoTime()
            val execution: ProvisionExecution = try {
                withTimeoutOrNull(command.timeoutMs + config.executorGraceMs) {
                    executor.run(command, command.environment, command.timeoutMs)
                } ?: ProvisionExecution(
                    pid = -1,
                    exitCode = -1,
                    timedOut = true,
                    error = EngineMessages.en(
                        MessageKey.PROVISION_EXECUTOR_TIMEOUT,
                        command.timeoutMs + config.executorGraceMs,
                        command.timeoutMs,
                    ),
                    errorKey = MessageKey.PROVISION_EXECUTOR_TIMEOUT,
                    errorArgs = listOf(
                        command.timeoutMs + config.executorGraceMs,
                        command.timeoutMs,
                    ),
                )
            } catch (e: CancellationException) {
                val elapsedMs = (System.nanoTime() - commandStartedNanos) / 1_000_000L
                log("$label cancelled after $elapsedMs ms (${e.message ?: "provisioning cancelled"})")
                throw e
            } catch (t: Throwable) {
                // Executor contract says ordinary failures are encoded, not
                // thrown; this guards a non-conforming executor anyway.
                ProvisionExecution(
                    pid = -1,
                    exitCode = -1,
                    error = t.message ?: t.javaClass.simpleName
                )
            }
            val durationMs = (System.nanoTime() - commandStartedNanos) / 1_000_000L

            val tolerated = !execution.timedOut && execution.exitCode != 0 &&
                command.tolerance.tolerates(
                    exitCode = execution.exitCode,
                    stderrTail = execution.stderrTail,
                    stdoutTail = execution.stdoutTail,
                    error = execution.error
                )
            val outcome = CommandOutcome(
                index = command.index,
                id = command.id,
                argv = command.argv,
                description = command.description,
                pid = execution.pid,
                exitCode = execution.exitCode,
                stdoutTail = tailChars(execution.stdoutTail, config.tailLimitChars),
                stderrTail = tailChars(execution.stderrTail, config.tailLimitChars),
                error = execution.error,
                timedOut = execution.timedOut,
                durationMs = durationMs,
                tolerated = tolerated,
                errorKey = execution.errorKey,
                errorArgs = execution.errorArgs
            )
            outcomes += outcome

            when {
                execution.timedOut -> {
                    log(
                        "$label FAILED timed out after ${command.timeoutMs} ms " +
                            "(pid=${outcome.pid}, in ${durationMs} ms)"
                    )
                    logOutputTail(label, outcome, config, log)
                    return ProvisionResult.Failure(
                        outcomes = outcomes.toList(),
                        command = command,
                        exitCode = outcome.exitCode,
                        stderrTail = outcome.stderrTail,
                        error = outcome.error,
                        timedOut = true
                    )
                }
                outcome.exitCode == 0 -> {
                    log("$label ok in $durationMs ms (pid=${outcome.pid})")
                }
                tolerated -> {
                    val reason = command.tolerance.note.ifBlank { "tolerated failure" }
                    log("$label tolerated exit=${outcome.exitCode} in $durationMs ms: $reason")
                    logOutputTail(label, outcome, config, log)
                }
                else -> {
                    log(
                        "$label FAILED exit=${outcome.exitCode} in $durationMs ms " +
                            "(pid=${outcome.pid})" +
                            (outcome.error?.let { ": $it" } ?: "")
                    )
                    logOutputTail(label, outcome, config, log)
                    return ProvisionResult.Failure(
                        outcomes = outcomes.toList(),
                        command = command,
                        exitCode = outcome.exitCode,
                        stderrTail = outcome.stderrTail,
                        error = outcome.error,
                        timedOut = false
                    )
                }
            }
        }

        val totalDurationMs = (System.nanoTime() - startedNanos) / 1_000_000L
        log("[provision] success: ${outcomes.size} command(s) in $totalDurationMs ms")
        return ProvisionResult.Success(
            outcomes = outcomes.toList(),
            totalDurationMs = totalDurationMs
        )
    }

    /**
     * Convenience entry point matching the m1 wiring spec: builds a plan
     * from [provisioner]'s descriptors via default
     * [ManagerProvisionExecutor] and runs it. **Runs no file steps** —
     * `Provisioner.apply` / `RootfsInstaller.install` must already have
     * provisioned [rootfs] on the host; see README-INTEGRATION.md for the
     * full extract → files → guest-commands sequence.
     *
     * [env] is used to build the plan (it gains `ARCHBOX_ROOT=[rootfs]`),
     * but the manager ignores it per command — see
     * [ManagerProvisionExecutor]: the manager must have been constructed
     * with an `envProvider` returning this same [env] (or a
     * [ProvisionExecutor] that applies [env] itself used via the
     * plan-based overload).
     *
     * The descriptors come from [provisioner].guestCommands() with the
     * default [com.archbox.installer.ProvisionerConfig] unless a custom
     * [Provisioner] is passed. When the installer already ran
     * `Provisioner.apply`, prefer building the plan from its
     * `ProvisionReport` (`ProvisionPlan.build(report, rootfs, env)`) and
     * calling the plan-based overload, so warnings/masked hooks from the
     * real run are carried through.
     *
     * @throws IllegalArgumentException if [rootfs] is not an existing
     *   directory — provisioning a not-yet-extracted rootfs is a caller
     *   bug, not a guest failure to report in-band.
     */
    suspend fun runAll(
        manager: GuestSessionManager,
        rootfs: File,
        env: Map<String, String>,
        log: (String) -> Unit,
        provisioner: Provisioner = Provisioner(),
        planConfig: ProvisionPlanConfig = ProvisionPlanConfig(),
        runnerConfig: ProvisionRunnerConfig = ProvisionRunnerConfig()
    ): ProvisionResult {
        require(rootfs.isDirectory) {
            "ProvisionRunner.runAll: rootfs directory does not exist: ${rootfs.path} " +
                "(extract and apply Provisioner file steps first)"
        }
        val plan = ProvisionPlan.build(
            guestCommands = provisioner.guestCommands(),
            rootfs = rootfs,
            env = env,
            config = planConfig
        )
        return runAll(
            plan = plan,
            executor = ManagerProvisionExecutor(manager),
            log = log,
            config = runnerConfig
        )
    }

    private fun logOutputTail(
        label: String,
        outcome: CommandOutcome,
        config: ProvisionRunnerConfig,
        log: (String) -> Unit
    ) {
        val stderr = outcome.stderrTail
        if (!stderr.isNullOrEmpty()) {
            stderr.lines().takeLast(config.logStderrLines).forEach { line ->
                log("$label | $line")
            }
            return
        }
        val stdout = outcome.stdoutTail
        if (stderr == null && !stdout.isNullOrEmpty()) {
            stdout.lines().takeLast(config.logStderrLines).forEach { line ->
                log("$label | $line")
            }
            return
        }
        if (stderr == null) {
            log("$label | (no captured output with this executor; exit code and argv only)")
        }
        outcome.error?.let { log("$label | error: $it") }
    }
}

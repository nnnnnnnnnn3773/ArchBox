package com.archbox.provision

import com.archbox.installer.EngineMessage
import com.archbox.installer.GuestCommand
import com.archbox.installer.MessageKey
import com.archbox.installer.ProvisionReport
import java.io.File

/**
 * Whether a non-zero exit from one planned guest command is an expected,
 * retry-safe outcome instead of a provisioning failure.
 *
 * Evaluation is pure data + string matching, so it works identically for a
 * capturing executor (real stdout/stderr tails available) and for the
 * exit-code-only manager adapter (tails are null; only
 * [toleratedExitCodes] can fire there).
 *
 * @property toleratedExitCodes exit codes accepted as success-with-warning
 *   (e.g. `useradd` exit 9 when the user already exists).
 * @property toleratedStderrSubstrings case-insensitive substrings; if any of
 *   them appears in the captured stderr tail, stdout tail, or launcher error
 *   text, the failure is tolerated. Only effective when output is captured.
 * @property note human-readable reason, shown in the log when tolerated.
 */
data class FailureTolerance(
    val toleratedExitCodes: Set<Int> = emptySet(),
    val toleratedStderrSubstrings: List<String> = emptyList(),
    val note: String = ""
) {
    /**
     * True iff [exitCode] is tolerated, or any tolerated substring appears in
     * any non-null output blob. Callers only query this for non-zero exits;
     * exit 0 is never "tolerated", it is simply success.
     */
    fun tolerates(
        exitCode: Int,
        stderrTail: String? = null,
        stdoutTail: String? = null,
        error: String? = null
    ): Boolean {
        if (exitCode in toleratedExitCodes) return true
        if (toleratedStderrSubstrings.isEmpty()) return false
        val haystacks = listOfNotNull(stderrTail, stdoutTail, error)
        return toleratedStderrSubstrings.any { needle ->
            haystacks.any { it.contains(needle, ignoreCase = true) }
        }
    }
}

/**
 * One guest command from a `Provisioner` descriptor, frozen into an
 * executable plan step: stable [id], effective [environment] (plan env with
 * `ARCHBOX_ROOT` forced, plus per-descriptor overrides), per-command
 * [timeoutMs], and its [tolerance] rule.
 *
 * [workingDirectory] is the guest-absolute path from the descriptor,
 * verbatim (currently always null: `Provisioner` emits none).
 * [workingDirectoryOnHost] is its lexical mapping under the rootfs for
 * executors that take a host [File] cwd (the manager adapter); a capturing
 * native adapter should pass the guest path to the native layer instead.
 * Both are null-guest-dir when the descriptor sets no working directory —
 * in that case executors fall back to their own default cwd and must not
 * invent one.
 */
data class PlannedProvisionCommand(
    val index: Int,
    val id: String,
    val descriptor: GuestCommand,
    val argv: List<String>,
    val description: String,
    val runAsRootInGuest: Boolean,
    val workingDirectory: String?,
    val workingDirectoryOnHost: File?,
    val environment: Map<String, String>,
    val timeoutMs: Long,
    val tolerance: FailureTolerance
)

/**
 * Knobs for [ProvisionPlan.build]. Pure data.
 *
 * @property defaultTimeoutMs budget for commands without an [timeoutMsById]
 *   entry; 120 s per the m1 provisioning budget.
 * @property timeoutMsById per-descriptor-id overrides. `pacman-key --init`
 *   generates a fresh keyring and can be slow under proot on a phone, so it
 *   gets 300 s; `--populate` (imports the keyring package's keys) gets 180 s.
 * @property tolerancesById per-descriptor-id tolerated-failure rules; ids
 *   absent here are strict (any non-zero exit fails the plan).
 */
data class ProvisionPlanConfig(
    val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val timeoutMsById: Map<String, Long> = DEFAULT_TIMEOUT_MS_BY_ID,
    val tolerancesById: Map<String, FailureTolerance> = DEFAULT_TOLERANCES_BY_ID
) {
    init {
        require(defaultTimeoutMs > 0L) { "ProvisionPlanConfig.defaultTimeoutMs must be > 0" }
        require(timeoutMsById.values.all { it > 0L }) {
            "ProvisionPlanConfig.timeoutMsById values must all be > 0"
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val PACMAN_KEY_INIT_TIMEOUT_MS = 300_000L
        const val PACMAN_KEY_POPULATE_TIMEOUT_MS = 180_000L

        val DEFAULT_TIMEOUT_MS_BY_ID: Map<String, Long> = mapOf(
            ProvisionPlan.ID_PACMAN_KEY_INIT to PACMAN_KEY_INIT_TIMEOUT_MS,
            ProvisionPlan.ID_PACMAN_KEY_POPULATE to PACMAN_KEY_POPULATE_TIMEOUT_MS
        )

        /**
         * Expected-failure tolerance, keyed by descriptor id:
         * - `pacman-key --init` on a rootfs whose keyring was already
         *   initialised by a previous (possibly interrupted) provisioning
         *   run is ok: gpg reports the key material already exists.
         *   Substring-only, so this rule needs captured output; with the
         *   exit-code-only manager adapter a non-zero re-init is a strict
         *   failure and the UI simply retries (a re-run `--init` that finds
         *   a complete keyring normally exits 0). `--populate` right after
         *   it remains strict, so a genuinely broken keyring still fails.
         * - `useradd` exit 9 ("user already exists" in shadow-utils) and
         *   the equivalent busybox message mean a previous run already
         *   created the account: ok, and the exit-code rule works even
         *   without captured output.
         * - `usermod --lock` is idempotent (locking a locked account exits
         *   0), and `--populate` re-import is idempotent, so both stay
         *   strict: a non-zero there is a real failure worth surfacing.
         */
        val DEFAULT_TOLERANCES_BY_ID: Map<String, FailureTolerance> = mapOf(
            ProvisionPlan.ID_PACMAN_KEY_INIT to FailureTolerance(
                toleratedStderrSubstrings = listOf(
                    "already exists",
                    "already initialized",
                    "already been initialized"
                ),
                note = "pacman keyring already exists (previous provisioning run); continuing"
            ),
            ProvisionPlan.ID_USERADD to FailureTolerance(
                toleratedExitCodes = setOf(9),
                toleratedStderrSubstrings = listOf("already exists"),
                note = "guest user already exists (previous provisioning run); continuing"
            )
        )
    }
}

/**
 * An executable, inspectable form of a `Provisioner` guest-command list:
 * descriptors + effective environment + timeouts + tolerances.
 *
 * Building a plan is a pure function — no filesystem access, no process
 * starts, [rootfs] does not even need to exist — so it is directly
 * unit-testable with fake descriptors and any [File] path.
 *
 * Environment rules (applied per command, in this order):
 * 1. the caller-supplied [env] (typically `GuestEnv(...).build()`, which
 *    already contains `ARCHBOX_ROOT`, `HOME`, `TMPDIR`, `PATH`, …),
 * 2. `ARCHBOX_ROOT` overwritten with [rootfs] `absolutePath` — always the
 *    actual rootfs being provisioned, never a stale caller value; the
 *    plan records a warning when it had to override one,
 * 3. the descriptor's own `environment` (per-command overrides win),
 * 4. `ARCHBOX_ROOT` re-asserted to [rootfs] `absolutePath` (a descriptor
 *    can never redirect it).
 *
 * Values are otherwise passed through verbatim: the plan never rewrites
 * paths, in particular not `XDG_RUNTIME_DIR` (see GuestEnv's exemption —
 * it is an absolute Android path the native layer must not prefix).
 */
data class ProvisionPlan(
    val rootfs: File,
    /** Effective base environment; every command's env starts from this. */
    val env: Map<String, String>,
    val commands: List<PlannedProvisionCommand>,
    /** EN fallback warnings (unchanged): logs keep seeing this. */
    val warnings: List<String>,
    /**
     * Localizable form of [warnings], same order: `warningMessages[i].en ==
     * warnings[i]`. Carried over from [ProvisionReport.warningMessages]
     * plus this plan's own build warnings.
     */
    val warningMessages: List<EngineMessage> = emptyList()
) {
    /** Plain argv lists, for bulk consumers such as `GuestSessionManager.runProvisioningCommands`. */
    val argvLists: List<List<String>>
        get() = commands.map { it.argv }

    val isEmpty: Boolean
        get() = commands.isEmpty()

    companion object {
        const val ID_PACMAN_KEY_INIT = "pacman-key-init"
        const val ID_PACMAN_KEY_POPULATE = "pacman-key-populate"
        const val ID_USERADD = "useradd"
        const val ID_USERMOD_LOCK = "usermod-lock"

        /**
         * Builds a plan from a finished `Provisioner.apply` report. The
         * report's file steps have already been applied to [rootfs] by the
         * provisioner; this freezes its guest-command descriptors.
         */
        fun build(
            report: ProvisionReport,
            rootfs: File,
            env: Map<String, String>,
            config: ProvisionPlanConfig = ProvisionPlanConfig()
        ): ProvisionPlan = buildInternal(
            guestCommands = report.guestCommands,
            rootfs = rootfs,
            env = env,
            config = config,
            reportWarnings = report.warningMessages
        )

        /**
         * Builds a plan directly from descriptors (e.g.
         * `Provisioner().guestCommands()` when file steps were applied
         * separately, or literals in tests).
         */
        fun build(
            guestCommands: List<GuestCommand>,
            rootfs: File,
            env: Map<String, String>,
            config: ProvisionPlanConfig = ProvisionPlanConfig()
        ): ProvisionPlan = buildInternal(
            guestCommands = guestCommands,
            rootfs = rootfs,
            env = env,
            config = config,
            reportWarnings = emptyList()
        )

        /**
         * Stable descriptor id for one argv, used for timeout/tolerance
         * lookup and for UI step labels. The four commands `Provisioner`
         * emits today map to the `ID_*` constants regardless of arguments
         * (username/keyring name), so rules keyed by id survive config
         * changes; anything else gets a sanitised join of its argv.
         */
        fun descriptorId(argv: List<String>): String {
            if (argv.isEmpty()) return "empty"
            return when {
                argv[0] == "pacman-key" && argv.getOrNull(1) == "--init" -> ID_PACMAN_KEY_INIT
                argv[0] == "pacman-key" && argv.getOrNull(1) == "--populate" -> ID_PACMAN_KEY_POPULATE
                argv[0] == "useradd" -> ID_USERADD
                argv[0] == "usermod" && "--lock" in argv -> ID_USERMOD_LOCK
                else -> argv.joinToString("-") { part ->
                    part.lowercase().replace(Regex("[^a-z0-9]+"), "-")
                }.trim('-').take(64).trim('-').ifEmpty { "custom" }
            }
        }

        private fun buildInternal(
            guestCommands: List<GuestCommand>,
            rootfs: File,
            env: Map<String, String>,
            config: ProvisionPlanConfig,
            reportWarnings: List<EngineMessage>
        ): ProvisionPlan {
            val warningMessages = reportWarnings.toMutableList()

            val archboxRoot = rootfs.absolutePath
            val suppliedArchboxRoot = env["ARCHBOX_ROOT"]
            if (suppliedArchboxRoot != null && suppliedArchboxRoot != archboxRoot) {
                warningMessages += EngineMessage(
                    MessageKey.PROVISION_ARCHBOX_ROOT_OVERRIDDEN,
                    listOf(suppliedArchboxRoot, archboxRoot),
                )
            }
            val baseEnv = LinkedHashMap<String, String>(env)
            baseEnv["ARCHBOX_ROOT"] = archboxRoot

            val commands = guestCommands.mapIndexed { index, descriptor ->
                val id = descriptorId(descriptor.argv)
                val workingDirectoryOnHost =
                    resolveGuestWorkingDirOnHost(rootfs, descriptor.workingDirectory)
                if (descriptor.workingDirectory != null && workingDirectoryOnHost == null) {
                    warningMessages += EngineMessage(
                        MessageKey.PROVISION_WORKDIR_ESCAPES,
                        listOf(index, id, descriptor.workingDirectory),
                    )
                }
                // Descriptor env wins over the base env, but ARCHBOX_ROOT
                // is re-asserted last so this rootfs always wins.
                val effectiveEnv = LinkedHashMap<String, String>(baseEnv)
                effectiveEnv.putAll(descriptor.environment)
                effectiveEnv["ARCHBOX_ROOT"] = archboxRoot
                PlannedProvisionCommand(
                    index = index,
                    id = id,
                    descriptor = descriptor,
                    argv = descriptor.argv,
                    description = descriptor.description,
                    runAsRootInGuest = descriptor.runAsRootInGuest,
                    workingDirectory = descriptor.workingDirectory,
                    workingDirectoryOnHost = workingDirectoryOnHost,
                    environment = effectiveEnv,
                    timeoutMs = config.timeoutMsById[id] ?: config.defaultTimeoutMs,
                    tolerance = config.tolerancesById[id] ?: FailureTolerance()
                )
            }

            val warningsList = warningMessages.toList()
            return ProvisionPlan(
                rootfs = rootfs,
                env = baseEnv.toMap(),
                commands = commands,
                warnings = warningsList.map { it.en },
                warningMessages = warningsList
            )
        }

        /**
         * Lexical guest-path to host-File mapping: `/root` under `rootfs`
         * becomes `<rootfs>/root`. Pure string/segment work — no symlink
         * resolution, no filesystem access. Returns null when [guestDir]
         * is null or contains a `..` segment (escapes the rootfs).
         */
        internal fun resolveGuestWorkingDirOnHost(rootfs: File, guestDir: String?): File? {
            val guest = guestDir?.trim()?.replace('\\', '/') ?: return null
            if (guest.isEmpty()) return null
            val segments = guest.trim('/').split('/').filter { it.isNotEmpty() && it != "." }
            if (segments.any { it == ".." }) return null
            var dir = rootfs
            for (segment in segments) {
                dir = File(dir, segment)
            }
            return dir
        }
    }
}

package com.archbox.installer

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.coroutines.cancellation.CancellationException

/** One pacman mirror: regional label plus a Server URL template using `$arch`/`$repo`. */
data class Mirror(
    val country: String,
    val serverUrl: String
)

/**
 * Configuration for [Provisioner]. Defaults describe post-extract treatment
 * for an Arch Linux ARM aarch64 bootstrap inside proot.
 *
 * @property username guest user created by a later session-manager command.
 * @property pacmanOptions lines ensured under `[options]` in
 *   /etc/pacman.conf. The bare `DisableSandboxFilesystem` default is needed
 *   because pacman's mount/user-namespace sandbox cannot operate under
 *   proot (this does not disable signature checking).
 * @property keyringName argument to `pacman-key --populate` ("archlinuxarm"
 *   for Arch Linux ARM).
 */
data class ProvisionerConfig(
    val username: String = "archbox",
    val userShell: String = "/bin/bash",
    val userGroups: List<String> = listOf("wheel"),
    // Both sandbox keys: pacman's namespace sandbox cannot work inside the
    // app (no Landlock/mount namespaces) — set host-side before first download.
    // (Verified against pacman 7.1 man: DisableSandboxFilesystem + siblings
    // DisableSandboxSyscalls / DisableSandbox exist. See docs/M1-TODO.md.)
    val pacmanOptions: List<String> = listOf("DisableSandboxFilesystem", "DisableSandboxSyscalls"),
    val hwdbHookGuestPaths: List<String> = listOf(
        // Actual shipped path (systemd 263-1, verified in m1-research):
        "usr/share/libalpm/hooks/25-systemd-hwdb.hook",
        // Legacy/alternate names kept harmless if a future package renames:
        "usr/share/libalpm/hooks/systemd-hwdb-update.hook",
        "usr/lib/systemd/systemd-hwdb-update.hook"
    ),
    val keyringName: String = "archlinuxarm",
    val mirrors: List<Mirror> = DEFAULT_MIRRORS,
    val writeMirrorlist: Boolean = true,
    val writeSudoersFile: Boolean = true,
    /** Lock the guest account password; access is via the session manager, not a login password. */
    val lockUserPassword: Boolean = true
) {
    init {
        require(USERNAME_REGEX.matches(username)) {
            "ProvisionerConfig.username must match ^[a-z_][a-z0-9_-]*\$"
        }
        require(userShell.startsWith("/")) { "ProvisionerConfig.userShell must be an absolute guest path" }
        require(KEYRING_REGEX.matches(keyringName)) { "ProvisionerConfig.keyringName is invalid" }
        require(pacmanOptions.all { it.isNotBlank() }) { "pacmanOptions must not contain blank lines" }
        require(mirrors.all { it.country.isNotBlank() && it.serverUrl.isNotBlank() && !it.serverUrl.contains(' ') }) {
            "mirrors must have a country and a whitespace-free Server URL"
        }
        require(hwdbHookGuestPaths.all { path ->
            path.isNotBlank() && !Paths.get(path).isAbsolute && path.split('/').none { it == ".." }
        }) { "hwdbHookGuestPaths must be relative guest paths without .. segments" }
    }

    companion object {
        private val USERNAME_REGEX = Regex("^[a-z_][a-z0-9_-]*$")
        private val KEYRING_REGEX = Regex("^[A-Za-z0-9_.-]+$")

        /**
         * Arch Linux ARM community mirrors. Verify/regionalise these in the
         * app's settings; pacman expands `$arch` (aarch64) and `$repo`.
         */
        val DEFAULT_MIRRORS: List<Mirror> = listOf(
            Mirror("United States", "https://us.mirror.archlinuxarm.org/\$arch/\$repo"),
            Mirror("Europe", "https://eu.mirror.archlinuxarm.org/\$arch/\$repo"),
            Mirror("Global (origin)", "https://os.archlinuxarm.org/\$arch/\$repo")
        )
    }
}

/**
 * A command for the session manager to run inside the guest (under proot,
 * with /dev, /proc and /sys bind-mounted), in list order, before first use.
 * The provisioner itself never executes guest commands and never shells out:
 * everything it can do as pure file operations it does directly.
 */
data class GuestCommand(
    val argv: List<String>,
    val description: String,
    /** Commands here administer the guest and expect proot's fake root (uid 0). */
    val runAsRootInGuest: Boolean = true,
    val workingDirectory: String? = null,
    val environment: Map<String, String> = emptyMap()
) {
    init {
        require(argv.isNotEmpty() && argv.all { it.isNotBlank() }) { "GuestCommand.argv must be non-blank" }
    }
}

/** One planned provisioning step, shown to the user and reported as it runs. */
data class ProvisionStep(
    val name: String,
    val description: String
)

data class ProvisionReport(
    /** Human-readable applied steps, in execution order. */
    val appliedSteps: List<String>,
    /** Descriptor list for the session manager to execute in the guest. */
    val guestCommands: List<GuestCommand>,
    /** EN fallback warnings (unchanged): logs and tests keep seeing this. */
    val warnings: List<String>,
    /** Guest-relative hook paths masked by a symlink to /dev/null. */
    val maskedHwdbHooks: List<String>,
    /**
     * Localizable form of [warnings], same order: `warningMessages[i].en ==
     * warnings[i]`. The Android boundary resolves these via `R.string`.
     */
    val warningMessages: List<EngineMessage> = emptyList()
)

/**
 * Post-extraction provisioning of an Arch Linux ARM rootfs.
 *
 * Pure file operations (done here on the host, into the extracted tree):
 * - `/etc/pacman.conf`: ensure options such as `DisableSandboxFilesystem`
 *   under `[options]` (pacman's namespace sandbox fails under proot).
 * - `/etc/pacman.d/mirrorlist`: ArchBox country mirrors first, bootstrap
 *   servers kept below as fallback.
 * - Mask the systemd hwdb pacman hook by replacing it with a symlink to
 *   `/dev/null`, so package operations never invoke systemd-hwdb helpers.
 * - `/etc/sudoers.d/<username>` (mode 0440): passwordless sudo for the
 *   guest user inside the guest.
 *
 * Guest commands (returned as descriptors in [guestCommands] for the
 * session manager to run later inside proot as fake root): pacman keyring
 * initialisation/population, then creation of the passwordless-sudo user
 * (`archbox` by default). See README-INTEGRATION.md for execution order and
 * assumptions (e.g. the `sudo` package must be present in the bootstrap).
 *
 * All file writes are atomic (temp file + rename) and idempotent, and guest
 * paths are resolved lexically inside the rootfs — symlink targets are never
 * followed on the host.
 */
class Provisioner(
    private val config: ProvisionerConfig = ProvisionerConfig()
) {

    /** Ordered plan of [apply]; also used to drive UI progress labels. */
    fun plannedSteps(): List<ProvisionStep> {
        val steps = mutableListOf(
            ProvisionStep(
                name = STEP_PACMAN_CONF,
                description = "Add ${config.pacmanOptions.joinToString(", ")} to /etc/pacman.conf [options] " +
                    "(pacman namespace sandbox cannot run under proot)"
            )
        )
        if (config.writeMirrorlist) {
            steps += ProvisionStep(
                name = STEP_MIRRORLIST,
                description = "Write ${config.mirrors.size} country mirror(s) to /etc/pacman.d/mirrorlist, " +
                    "keeping bootstrap servers as fallback"
            )
        }
        steps += ProvisionStep(
            name = STEP_MASK_HWDB_HOOK,
            description = "Mask the systemd hwdb hook via a symlink to /dev/null"
        )
        if (config.writeSudoersFile) {
            steps += ProvisionStep(
                name = STEP_SUDOERS,
                description = "Write /etc/sudoers.d/${config.username} granting passwordless sudo in the guest"
            )
        }
        steps += ProvisionStep(
            name = STEP_GUEST_COMMANDS,
            description = "Expose guest command descriptors: pacman-key --init/--populate, " +
                "useradd ${config.username}"
        )
        return steps
    }

    /**
     * Guest commands for the session manager, in the order they must run:
     * keyring first (so later package operations verify signatures), then
     * user creation. Pure data — nothing is executed here.
     */
    fun guestCommands(): List<GuestCommand> {
        val commands = mutableListOf(
            GuestCommand(
                argv = listOf("pacman-key", "--init"),
                description = "Initialize the pacman keyring in the guest"
            ),
            GuestCommand(
                argv = listOf("pacman-key", "--populate", config.keyringName),
                description = "Populate the pacman keyring from the installed ${config.keyringName} keyring package"
            )
        )

        val useradd = mutableListOf(
            "useradd",
            "--create-home",
            "--shell",
            config.userShell
        )
        if (config.userGroups.isNotEmpty()) {
            useradd += "--groups"
            useradd += config.userGroups.joinToString(",")
        }
        useradd += config.username
        commands += GuestCommand(
            argv = useradd.toList(),
            description = "Create guest user ${config.username} with home directory and shell ${config.userShell}"
        )

        if (config.lockUserPassword) {
            commands += GuestCommand(
                argv = listOf("usermod", "--lock", config.username),
                description = "Lock the ${config.username} password; sign-in happens through the ArchBox " +
                    "session manager and sudo is passwordless via /etc/sudoers.d/${config.username}"
            )
        }
        return commands
    }

    /**
     * Applies all pure file steps to [rootfsDir]. Cancelling between steps
     * leaves only whole, atomically-written files behind. Returns a report
     * including the [GuestCommand] descriptors for the session manager.
     */
    fun apply(
        rootfsDir: File,
        cancellationToken: CancellationToken = NoOpCancellationToken,
        onStep: (String) -> Unit = {}
    ): ProvisionReport {
        if (!rootfsDir.isDirectory) {
            throw ProvisioningException(
                EngineMessages.en(MessageKey.PROVISION_ROOTFS_MISSING, rootfsDir.path),
                messageKey = MessageKey.PROVISION_ROOTFS_MISSING,
                messageArgs = listOf(rootfsDir.path),
            )
        }
        val rootCanonical = rootfsDir.canonicalFile
        val appliedSteps = mutableListOf<String>()
        val warnings = mutableListOf<EngineMessage>()
        val maskedHooks = mutableListOf<String>()
        var currentStep = STEP_PACMAN_CONF

        try {
            currentStep = STEP_PACMAN_CONF
            cancellationToken.throwIfCancelled()
            onStep(currentStep)
            applyPacmanConf(rootCanonical, warnings)
            appliedSteps += "pacman.conf: ensured ${config.pacmanOptions.joinToString(", ")} under [options]"

            if (config.writeMirrorlist) {
                currentStep = STEP_MIRRORLIST
                cancellationToken.throwIfCancelled()
                onStep(currentStep)
                applyMirrorlist(rootCanonical)
                appliedSteps += "mirrorlist: wrote ${config.mirrors.size} ArchBox mirror server(s) with bootstrap fallback"
            }

            currentStep = STEP_MASK_HWDB_HOOK
            cancellationToken.throwIfCancelled()
            onStep(currentStep)
            val masked = maskHwdbHooks(rootCanonical, warnings)
            maskedHooks += masked
            appliedSteps += if (masked.isEmpty()) {
                "hwdb hook: none found to mask (see warnings)"
            } else {
                "hwdb hook: masked ${masked.joinToString(", ")} with symlink to /dev/null"
            }

            if (config.writeSudoersFile) {
                currentStep = STEP_SUDOERS
                cancellationToken.throwIfCancelled()
                onStep(currentStep)
                applySudoersFile(rootCanonical)
                appliedSteps += "sudoers: wrote /etc/sudoers.d/${config.username} (NOPASSWD, mode 0440)"
            }

            currentStep = STEP_GUEST_COMMANDS
            cancellationToken.throwIfCancelled()
            onStep(currentStep)
            val commands = guestCommands()
            appliedSteps += "guest commands: prepared ${commands.size} descriptor(s) for the session manager " +
                "(pacman-key init/populate, useradd ${config.username})"
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProvisioningException) {
            throw e
        } catch (e: IOException) {
            throw ProvisioningException(
                EngineMessages.en(MessageKey.PROVISION_STEP_FAILED, currentStep, e.message),
                e,
                messageKey = MessageKey.PROVISION_STEP_FAILED,
                messageArgs = listOf(currentStep, e.message),
            )
        }

        val warningMessages = warnings.toList()
        return ProvisionReport(
            appliedSteps = appliedSteps.toList(),
            guestCommands = guestCommands(),
            warnings = warningMessages.map { it.en },
            maskedHwdbHooks = maskedHooks.toList(),
            warningMessages = warningMessages
        )
    }

    // ------------------------------------------------------------------
    // Pure file steps
    // ------------------------------------------------------------------

    private fun applyPacmanConf(rootCanonical: File, warnings: MutableList<EngineMessage>) {
        val target = resolveGuestPath(rootCanonical, PACMAN_CONF_GUEST_PATH)
        val existing = readRegularFileNoFollow(target)
        if (existing == null && target.isFile) {
            warnings += EngineMessage(
                MessageKey.PROVISION_PACMAN_CONF_NOT_REGULAR,
                listOf(PACMAN_CONF_GUEST_PATH),
            )
        }
        if (existing == null && !target.exists() && !Files.isSymbolicLink(target.toPath())) {
            warnings += EngineMessage(
                MessageKey.PROVISION_PACMAN_CONF_MISSING,
                listOf(PACMAN_CONF_GUEST_PATH),
            )
        }
        val updated = addPacmanOptions(existing ?: "", config.pacmanOptions)
        if (updated != existing) {
            writeTextAtomically(target, updated)
        }
    }

    private fun applyMirrorlist(rootCanonical: File) {
        val target = resolveGuestPath(rootCanonical, MIRRORLIST_GUEST_PATH)
        val existing = readRegularFileNoFollow(target)
        val updated = buildMirrorlist(existing, config.mirrors)
        if (updated != existing) {
            writeTextAtomically(target, updated)
        }
    }

    private fun maskHwdbHooks(rootCanonical: File, warnings: MutableList<EngineMessage>): List<String> {
        val masked = mutableListOf<String>()
        for (guestPath in config.hwdbHookGuestPaths) {
            val target = resolveGuestPath(rootCanonical, guestPath)
            val targetPath = target.toPath()
            when {
                Files.isSymbolicLink(targetPath) -> {
                    val currentTarget = try {
                        Files.readSymbolicLink(targetPath).toString()
                    } catch (e: IOException) {
                        null
                    }
                    if (currentTarget == DEV_NULL_GUEST_PATH) {
                        masked += guestPath
                    } else {
                        // Replace the link itself; never follow it on the host.
                        Files.delete(targetPath)
                        Files.createSymbolicLink(targetPath, Paths.get(DEV_NULL_GUEST_PATH))
                        masked += guestPath
                    }
                }

                target.isFile -> {
                    Files.delete(targetPath)
                    Files.createSymbolicLink(targetPath, Paths.get(DEV_NULL_GUEST_PATH))
                    masked += guestPath
                }

                else -> warnings += EngineMessage(
                    MessageKey.PROVISION_HWDB_NOT_FOUND,
                    listOf(guestPath),
                )
            }
        }
        if (masked.isEmpty()) {
            warnings += EngineMessage(MessageKey.PROVISION_HWDB_NONE_MASKED)
        }
        return masked
    }

    private fun applySudoersFile(rootCanonical: File) {
        val target = resolveGuestPath(rootCanonical, "etc/sudoers.d/${config.username}")
        writeTextAtomically(target, sudoersContent(config.username))
        // sudo refuses world/group-writable sudoers files; 0440 is the norm.
        applyPosixPermissions(
            target.toPath(),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ)
        )
    }

    /**
     * Resolves a guest-relative path lexically inside the rootfs. Absolute
     * paths and `..` escapes are rejected; symlinks are deliberately not
     * resolved, because guest-absolute targets (e.g. /dev/null) are paths
     * inside the guest, not on the host.
     */
    private fun resolveGuestPath(rootCanonical: File, guestRelativePath: String): File {
        val relative = Paths.get(guestRelativePath)
        require(!relative.isAbsolute) { "Guest path must be relative: $guestRelativePath" }
        val normalized = relative.normalize()
        val rootPath = rootCanonical.toPath()
        val resolved = rootPath.resolve(normalized).normalize()
        require(resolved.startsWith(rootPath)) { "Guest path escapes the rootfs: $guestRelativePath" }
        return resolved.toFile()
    }

    /** Reads a regular file without following a symlink planted at [file]. */
    private fun readRegularFileNoFollow(file: File): String? {
        val path: Path = file.toPath()
        if (Files.isSymbolicLink(path)) return null
        if (!Files.isRegularFile(path)) return null
        return file.readText()
    }

    companion object {
        const val STEP_PACMAN_CONF = "pacman-conf"
        const val STEP_MIRRORLIST = "mirrorlist"
        const val STEP_MASK_HWDB_HOOK = "mask-hwdb-hook"
        const val STEP_SUDOERS = "sudoers"
        const val STEP_GUEST_COMMANDS = "guest-commands"

        const val PACMAN_CONF_GUEST_PATH = "etc/pacman.conf"
        const val MIRRORLIST_GUEST_PATH = "etc/pacman.d/mirrorlist"
        const val DEV_NULL_GUEST_PATH = "/dev/null"

        /**
         * Inserts any missing [options] directly under the first `[options]`
         * header of a pacman.conf (creating the section when absent), each
         * with explanatory comments. Idempotent: options already present as
         * a bare flag or `key = value` are left alone. Presence is checked
         * by key, so a pre-existing `DisableSandboxFilesystem = false` is
         * treated as present — override [ProvisionerConfig.pacmanOptions]
         * only with additions you understand.
         */
        internal fun addPacmanOptions(content: String, options: List<String>): String {
            if (options.isEmpty()) return content
            val lines = content.lines().toMutableList()
            fun isPresent(option: String): Boolean {
                val key = option.substringBefore("=").trim()
                return lines.any { line ->
                    val trimmed = line.trim()
                    trimmed == key ||
                        trimmed.startsWith("$key=") ||
                        trimmed.startsWith("$key =") ||
                        trimmed.startsWith("$key\t=")
                }
            }
            val missing = options.filterNot { isPresent(it) }
            if (missing.isEmpty()) {
                return if (content.endsWith("\n") || content.isEmpty()) content else content + "\n"
            }
            val commentLines = listOf(
                "# Added by ArchBox (proot): pacman's filesystem sandbox relies on mount/user",
                "# namespaces that do not work under proot. DisableSandboxFilesystem prevents",
                "# pacman from failing while setting the sandbox up; signature checking is unaffected."
            )
            val optionsIndex = lines.indexOfFirst { it.trim() == "[options]" }
            if (optionsIndex >= 0) {
                lines.addAll(optionsIndex + 1, commentLines + missing)
            } else {
                while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.lastIndex)
                if (lines.isNotEmpty()) lines += ""
                lines += "[options]"
                lines += commentLines
                lines += missing
            }
            return lines.joinToString(separator = "\n", postfix = "\n")
        }

        /**
         * Builds a mirrorlist: configured country mirrors first (in order),
         * then any `Server =` lines from the bootstrap mirrorlist that are
         * not already generated, kept as fallback.
         */
        internal fun buildMirrorlist(existingContent: String?, mirrors: List<Mirror>): String {
            val generatedServers = mirrors.map { it.serverUrl }.toSet()
            val fallbackServers = existingContent
                ?.lines()
                ?.map { it.trim() }
                ?.filter { it.startsWith("Server") }
                ?.map { it.substringAfter("=").trim() }
                ?.filter { it.isNotEmpty() && it !in generatedServers }
                ?.distinct()
                .orEmpty()

            val lines = mutableListOf(
                "# Generated by ArchBox. Pacman expands \$arch and \$repo at sync time.",
                "# Country mirrors are tried in order; bootstrap servers are kept below as fallback."
            )
            var currentCountry: String? = null
            for (mirror in mirrors) {
                if (mirror.country != currentCountry) {
                    lines += ""
                    lines += "# Country: ${mirror.country}"
                    currentCountry = mirror.country
                }
                lines += "Server = ${mirror.serverUrl}"
            }
            if (fallbackServers.isNotEmpty()) {
                lines += ""
                lines += "# --- Bootstrap servers (fallback) ---"
                lines += fallbackServers.map { "Server = $it" }
            }
            return lines.joinToString(separator = "\n", postfix = "\n")
        }

        /** sudoers.d drop-in granting [username] passwordless sudo inside the guest. */
        internal fun sudoersContent(username: String): String =
            "# ArchBox: $username administers the guest without a sudo password.\n" +
                "$username ALL=(ALL) NOPASSWD: ALL\n"
    }
}

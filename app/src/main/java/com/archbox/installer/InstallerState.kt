package com.archbox.installer

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.coroutines.cancellation.CancellationException

/**
 * UI/session-manager facing state of a rootfs installation.
 *
 * [RootfsInstaller.state] always holds the most recent value. States are
 * emitted synchronously, in order, on the thread running the installer;
 * the caller must invoke the installer off the Android main thread.
 */
sealed class InstallerState {

    /** No installation has been started (initial state). */
    object Idle : InstallerState()

    /**
     * Downloading the rootfs archive.
     *
     * [totalBytes] is -1 when the server did not provide a usable length.
     */
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long = -1L
    ) : InstallerState() {
        /** 0..1 progress, or null when the total size is unknown. */
        val fraction: Float?
            get() = if (totalBytes > 0L) {
                downloadedBytes.toFloat() / totalBytes.toFloat()
            } else {
                null
            }
    }

    /** Computing the SHA-256 of the downloaded archive. */
    data class Verifying(
        val verifiedBytes: Long = 0L,
        val totalBytes: Long = -1L
    ) : InstallerState()

    /** Extracting the tar.xz archive into a new generation directory. */
    data class Extracting(
        val entriesExtracted: Long = 0L,
        val currentEntry: String? = null,
        val bytesWritten: Long = 0L
    ) : InstallerState()

    /** Applying pure-Kotlin provisioning steps to the extracted rootfs. */
    data class Provisioning(val step: String) : InstallerState()

    /** Current generation is fully installed, verified and provisioned. */
    data class Ready(val result: InstallResult) : InstallerState()

    /** Installation failed. A cancelled install fails with [CancellationException]. */
    data class Failed(val error: Throwable) : InstallerState() {
        /** EN fallback message (unchanged): logs and tests keep seeing this. */
        val message: String?
            get() = error.message

        /** Localization key of an [InstallerException], or null for pass-through errors. */
        val messageKey: MessageKey?
            get() = (error as? InstallerException)?.messageKey

        /** Format args matching [messageKey] (empty for pass-through errors). */
        val messageArgs: List<Any?>
            get() = (error as? InstallerException)?.messageArgs ?: emptyList()

        /** [message] for [InstallerException]s (via [EngineMessages]), else the EN [message]. */
        fun localizedMessage(isRussian: Boolean): String? =
            (error as? InstallerException)?.messageFor(isRussian) ?: message
    }
}

/**
 * Cooperative cancellation seam. Checked between download chunks, hash
 * chunks, tar entries and provisioning steps. Pure Kotlin, no Android types.
 */
interface CancellationToken {
    val isCancelled: Boolean

    fun throwIfCancelled() {
        if (isCancelled) throw CancellationException("Rootfs installation cancelled")
    }
}

/** Thread-safe, one-shot [CancellationToken] owned by the caller/UI. */
class SimpleCancellationToken : CancellationToken {
    @Volatile
    private var cancelled: Boolean = false

    override val isCancelled: Boolean
        get() = cancelled

    fun cancel() {
        cancelled = true
    }
}

/** Token that never cancels; useful as a default argument. */
object NoOpCancellationToken : CancellationToken {
    override val isCancelled: Boolean = false
}

/**
 * Base type for all installer/provisioner failures raised by this module.
 *
 * [message] stays the EN fallback (built from [EngineMessages] at keyed
 * throw sites, so logs/tests are unchanged). [messageKey]/[messageArgs]
 * carry the localizable identity for the Android-aware boundary, which
 * resolves them via `R.string.engine_*` (see modules/m2-ru-engine/README.md).
 * Pure Kotlin: no Android types here.
 */
sealed class InstallerException(
    message: String,
    cause: Throwable? = null,
    val messageKey: MessageKey? = null,
    val messageArgs: List<Any?> = emptyList(),
) : Exception(message, cause) {

    /** Localized message: via [messageKey] when present, else the EN fallback [message]. */
    fun messageFor(isRussian: Boolean): String {
        val key = messageKey
        return if (key != null) {
            EngineMessages.format(key, isRussian, messageArgs)
        } else {
            message ?: javaClass.simpleName
        }
    }
}

class InstallerConfigurationException(
    message: String,
    messageKey: MessageKey? = null,
    messageArgs: List<Any?> = emptyList(),
) : InstallerException(message, cause = null, messageKey = messageKey, messageArgs = messageArgs)

class UnpinnedChecksumException : InstallerException(
    EngineMessages.en(MessageKey.UNPINNED_CHECKSUM),
    messageKey = MessageKey.UNPINNED_CHECKSUM,
)

class InsufficientSpaceException(
    val requiredBytes: Long,
    val availableBytes: Long
) : InstallerException(
    EngineMessages.en(MessageKey.INSUFFICIENT_SPACE, requiredBytes, availableBytes),
    messageKey = MessageKey.INSUFFICIENT_SPACE,
    messageArgs = listOf(requiredBytes, availableBytes),
)

class ChecksumMismatchException(
    val expectedSha256Hex: String,
    val actualSha256Hex: String
) : InstallerException(
    EngineMessages.en(MessageKey.CHECKSUM_MISMATCH, expectedSha256Hex, actualSha256Hex),
    messageKey = MessageKey.CHECKSUM_MISMATCH,
    messageArgs = listOf(expectedSha256Hex, actualSha256Hex),
)

class SizeMismatchException(
    val expectedBytes: Long,
    val actualBytes: Long
) : InstallerException(
    EngineMessages.en(MessageKey.SIZE_MISMATCH, expectedBytes, actualBytes),
    messageKey = MessageKey.SIZE_MISMATCH,
    messageArgs = listOf(expectedBytes, actualBytes),
)

class DownloadException(
    message: String,
    cause: Throwable? = null,
    messageKey: MessageKey? = null,
    messageArgs: List<Any?> = emptyList(),
) : InstallerException(message, cause, messageKey, messageArgs)

class ExtractionException(
    message: String,
    cause: Throwable? = null,
    messageKey: MessageKey? = null,
    messageArgs: List<Any?> = emptyList(),
) : InstallerException(message, cause, messageKey, messageArgs)

class ProvisioningException(
    message: String,
    cause: Throwable? = null,
    messageKey: MessageKey? = null,
    messageArgs: List<Any?> = emptyList(),
) : InstallerException(message, cause, messageKey, messageArgs)

/**
 * Converts the rwx bits of a Unix mode (as reported by commons-compress,
 * e.g. `0o755` stored as decimal bits) to NIO permissions. setuid/setgid/
 * sticky bits have no NIO representation and are dropped; ownership and
 * device nodes likewise cannot be preserved from an unprivileged app
 * process (see README-INTEGRATION.md).
 */
internal fun unixModeToPosixPermissions(mode: Int): Set<PosixFilePermission> {
    val permissions = mutableSetOf<PosixFilePermission>()
    // Bit positions follow the traditional octal layout: owner is bits 8..6.
    if (mode and (1 shl 8) != 0) permissions += PosixFilePermission.OWNER_READ
    if (mode and (1 shl 7) != 0) permissions += PosixFilePermission.OWNER_WRITE
    if (mode and (1 shl 6) != 0) permissions += PosixFilePermission.OWNER_EXECUTE
    if (mode and (1 shl 5) != 0) permissions += PosixFilePermission.GROUP_READ
    if (mode and (1 shl 4) != 0) permissions += PosixFilePermission.GROUP_WRITE
    if (mode and (1 shl 3) != 0) permissions += PosixFilePermission.GROUP_EXECUTE
    if (mode and (1 shl 2) != 0) permissions += PosixFilePermission.OTHERS_READ
    if (mode and (1 shl 1) != 0) permissions += PosixFilePermission.OTHERS_WRITE
    if (mode and (1 shl 0) != 0) permissions += PosixFilePermission.OTHERS_EXECUTE
    return permissions
}

/**
 * Best-effort POSIX permission application: NIO when the filesystem supports
 * it (normal for app-private storage on modern Android), falling back to
 * [java.io.File] readable/writable/executable flags when it does not.
 */
internal fun applyPosixPermissions(path: Path, permissions: Set<PosixFilePermission>) {
    if (permissions.isEmpty()) return
    try {
        Files.setPosixFilePermissions(path, permissions)
        return
    } catch (e: UnsupportedOperationException) {
        // Filesystem without POSIX support: fall through to the File flags.
    } catch (e: java.io.IOException) {
        // On-device 2026-12-30: setPosixFilePermissions threw IOException on
        // usr/lib/dbus-daemon-launch-helper and aborted the whole install.
        // Permissions are best-effort — never fatal.
    }
    val file = path.toFile()
    file.setReadable(
        PosixFilePermission.OWNER_READ in permissions ||
            PosixFilePermission.GROUP_READ in permissions ||
            PosixFilePermission.OTHERS_READ in permissions,
        false
    )
    file.setWritable(
        PosixFilePermission.OWNER_WRITE in permissions ||
            PosixFilePermission.GROUP_WRITE in permissions ||
            PosixFilePermission.OTHERS_WRITE in permissions,
        false
    )
    file.setExecutable(
        PosixFilePermission.OWNER_EXECUTE in permissions ||
            PosixFilePermission.GROUP_EXECUTE in permissions ||
            PosixFilePermission.OTHERS_EXECUTE in permissions,
        false
    )
}

internal fun applyUnixMode(path: Path, mode: Int) {
    applyPosixPermissions(path, unixModeToPosixPermissions(mode))
}

/**
 * Deletes a tree without ever following symlinks: a symlink (including one
 * planted by a tar entry, e.g. pointing at host paths) is removed as a link,
 * never descended into. Essential when cleaning up failed generations that
 * contain guest-controlled symlinks.
 */
internal fun deleteTreeNoFollow(root: File) {
    val path = root.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        // Read-only files (tar modes like 0444) resist deletion on some
        // filesystems (notably Windows hosts running unit tests) — best effort.
        try { root.setWritable(true, false) } catch (e: Exception) { /* ignore */ }
        Files.deleteIfExists(path)
        return
    }
    // Extracted dirs may be read-only (e.g. 0555): deletion of children needs
    // write+exec on the directory itself (on-device + Windows alike).
    try {
        applyPosixPermissions(
            path,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    } catch (e: Exception) {
        try {
            root.setWritable(true, false)
            root.setExecutable(true, false)
        } catch (e: Exception) { /* ignore */ }
    }
    root.listFiles()?.forEach { deleteTreeNoFollow(it) }
    Files.deleteIfExists(path)
}

/** Moves [source] onto [target], atomically when the filesystem allows it. */
internal fun moveAtomicallyReplace(source: File, target: File) {
    try {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        )
    } catch (e: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Writes [content] to a temporary sibling file, fsyncs it, then renames it
 * over [target]. A crash or cancellation mid-write leaves either the old
 * file or the complete new file, never a truncated one. Replacing a symlink
 * target replaces the link itself (rename semantics); it is never followed.
 */
internal fun writeTextAtomically(target: File, content: String) {
    val parent = target.parentFile
        ?: throw ProvisioningException(
            EngineMessages.en(MessageKey.WRITE_NO_PARENT, target.path),
            messageKey = MessageKey.WRITE_NO_PARENT,
            messageArgs = listOf(target.path),
        )
    parent.mkdirs()
    val temporary = File(parent, ".${target.name}.tmp-${System.nanoTime()}")
    try {
        FileOutputStream(temporary).use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        moveAtomicallyReplace(temporary, target)
    } finally {
        if (temporary.exists()) temporary.delete()
    }
}

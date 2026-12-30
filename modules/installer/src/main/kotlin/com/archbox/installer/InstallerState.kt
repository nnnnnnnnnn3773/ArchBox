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
        val currentEntry: String? = null
    ) : InstallerState()

    /** Applying pure-Kotlin provisioning steps to the extracted rootfs. */
    data class Provisioning(val step: String) : InstallerState()

    /** Current generation is fully installed, verified and provisioned. */
    data class Ready(val result: InstallResult) : InstallerState()

    /** Installation failed. A cancelled install fails with [CancellationException]. */
    data class Failed(val error: Throwable) : InstallerState() {
        val message: String?
            get() = error.message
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

/** Base type for all installer/provisioner failures raised by this module. */
sealed class InstallerException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

class InstallerConfigurationException(
    message: String
) : InstallerException(message)

class UnpinnedChecksumException : InstallerException(
    "Rootfs SHA-256 is not pinned. Set InstallerConfig.pinnedSha256Hex to the " +
        "SHA-256 of the exact release asset (and expectedSizeBytes), or explicitly " +
        "set allowUnpinnedSha256=true for development only."
)

class InsufficientSpaceException(
    val requiredBytes: Long,
    val availableBytes: Long
) : InstallerException(
    "Not enough free space for rootfs installation: " +
        "required=$requiredBytes bytes, available=$availableBytes bytes"
)

class ChecksumMismatchException(
    val expectedSha256Hex: String,
    val actualSha256Hex: String
) : InstallerException(
    "Rootfs SHA-256 mismatch: expected=$expectedSha256Hex actual=$actualSha256Hex; refusing to use archive"
)

class SizeMismatchException(
    val expectedBytes: Long,
    val actualBytes: Long
) : InstallerException(
    "Rootfs size mismatch: expected=$expectedBytes bytes actual=$actualBytes bytes"
)

class DownloadException(
    message: String,
    cause: Throwable? = null
) : InstallerException(message, cause)

class ExtractionException(
    message: String,
    cause: Throwable? = null
) : InstallerException(message, cause)

class ProvisioningException(
    message: String,
    cause: Throwable? = null
) : InstallerException(message, cause)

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
        Files.deleteIfExists(path)
        return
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
        ?: throw ProvisioningException("Cannot write ${target.path}: no parent directory")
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

package com.archbox.session.adapter

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Close-safe pipe streams for one guest process's stdio (pipes mode; see
 * NativeGuestLauncher).
 *
 * Ownership model — every pipe end has exactly one closer:
 * - Parent ends are owned by the [GuestPipeInputStream] /
 *   [GuestPipeOutputStream] wrapping them, grouped in a [GuestStreams].
 * - Child ends are handed to the loader as raw fds ([RawFdHandle.fd]) and
 *   closed by [RawFdHandle] in the parent right after `execGuest` returns
 *   (the loader `dup()`s them, so the child keeps its own copies).
 *
 * [close] on every class here is idempotent (CAS-guarded, underlying stream
 * closed at most once) and never throws: [IOException]s from the underlying
 * close are swallowed, because these run on cleanup paths where a close
 * failure must not mask the real error.
 */

/** Parent (read) end of a stdout/stderr pipe. Delegates to a [FileInputStream] over [descriptor]. */
class GuestPipeInputStream internal constructor(
    /** Raw fd number, retained for diagnostics (the stream owns it). */
    val rawFd: Int,
    descriptor: FileDescriptor,
) : InputStream() {

    private val delegate = FileInputStream(descriptor)
    private val closedFlag = AtomicBoolean(false)

    val isClosed: Boolean get() = closedFlag.get()

    override fun read(): Int = delegate.read()

    override fun read(b: ByteArray): Int = delegate.read(b)

    override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

    override fun available(): Int = delegate.available()

    /** Idempotent; suppresses [IOException] from the underlying close. */
    override fun close() {
        if (closedFlag.compareAndSet(false, true)) {
            try {
                delegate.close()
            } catch (_: IOException) {
                // Already closed / fd gone: close must stay safe to repeat.
            }
        }
    }

    override fun toString(): String = "GuestPipeInputStream(fd=$rawFd, closed=$isClosed)"
}

/** Parent (write) end of a guest stdin pipe. Delegates to a [FileOutputStream] over [descriptor]. */
class GuestPipeOutputStream internal constructor(
    /** Raw fd number, retained for diagnostics (the stream owns it). */
    val rawFd: Int,
    descriptor: FileDescriptor,
) : OutputStream() {

    private val delegate = FileOutputStream(descriptor)
    private val closedFlag = AtomicBoolean(false)

    val isClosed: Boolean get() = closedFlag.get()

    override fun write(b: Int) = delegate.write(b)

    override fun write(b: ByteArray) = delegate.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)

    override fun flush() = delegate.flush()

    /** Idempotent; suppresses [IOException] from the underlying close. */
    override fun close() {
        if (closedFlag.compareAndSet(false, true)) {
            try {
                delegate.close()
            } catch (_: IOException) {
                // Already closed / fd gone: close must stay safe to repeat.
            }
        }
    }

    override fun toString(): String = "GuestPipeOutputStream(fd=$rawFd, closed=$isClosed)"
}

/**
 * The guest's end of a pipe, held only until `execGuest` returns.
 *
 * [fd] is the raw number passed to `NativeLoader.execGuest`, which `dup()`s
 * it (see loader.h), so this end must be closed in the parent as soon as the
 * call returns — on success so the child's exit yields EOF on the parent
 * end, and on failure so no fd leaks. Idempotent close via [Os.close].
 */
internal class RawFdHandle(
    val fd: Int,
    private val descriptor: FileDescriptor,
) : Closeable {

    private val closedFlag = AtomicBoolean(false)

    override fun close() {
        if (closedFlag.compareAndSet(false, true)) {
            closeDescriptorQuietly(descriptor)
        }
    }
}

/** A pipe whose parent end is read by us and whose write end goes to the guest (stdout/stderr). */
internal class InputPipe(
    val parent: GuestPipeInputStream,
    val child: RawFdHandle,
)

/** A pipe whose parent end is written by us and whose read end goes to the guest (stdin). */
internal class OutputPipe(
    val parent: GuestPipeOutputStream,
    val child: RawFdHandle,
)

/**
 * The three parent ends of one guest process. Exposed by
 * [NativeGuestLauncher] as `streams[pid]`.
 *
 * [close] is idempotent and closes stdin first, so a guest blocked reading
 * fd 0 sees EOF before the read ends are dropped. Closing while the guest is
 * still running is also what later writes then fail with SIGPIPE/EPIPE in
 * the guest — normal teardown closes these only after kill/reap.
 */
class GuestStreams(
    val pid: Int,
    /** Write end towards guest stdin. Close it to signal EOF to the guest. */
    val stdin: GuestPipeOutputStream,
    /** Read end from guest stdout. */
    val stdout: GuestPipeInputStream,
    /** Read end from guest stderr. */
    val stderr: GuestPipeInputStream,
) : Closeable {

    private val closedFlag = AtomicBoolean(false)

    val isClosed: Boolean get() = closedFlag.get()

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        stdin.close()
        stdout.close()
        stderr.close()
    }

    override fun toString(): String = "GuestStreams(pid=$pid, stdin=$stdin, stdout=$stdout, stderr=$stderr)"
}

/** stdout/stderr direction: parent reads, guest writes. Child end is [InputPipe.child]. */
internal fun createInputPipe(): InputPipe {
    val (parent, child) = createPipePair(parentIsReadEnd = true) { fd, descriptor ->
        GuestPipeInputStream(fd, descriptor)
    }
    return InputPipe(parent, child)
}

/** stdin direction: parent writes, guest reads. Child end is [OutputPipe.child]. */
internal fun createOutputPipe(): OutputPipe {
    val (parent, child) = createPipePair(parentIsReadEnd = false) { fd, descriptor ->
        GuestPipeOutputStream(fd, descriptor)
    }
    return OutputPipe(parent, child)
}

/**
 * Builds one pipe via [ParcelFileDescriptor.createPipe] and splits ownership:
 * the parent end becomes a stream, the child end a [RawFdHandle]; both are
 * `detachFd()`d so the temporary [ParcelFileDescriptor]s no longer own them.
 *
 * On any failure each fd is closed by exactly its current owner (PFD if not
 * yet detached, descriptor/stream afterwards) and the failure propagates —
 * callers creating several pipes must still close the earlier pipes' ends,
 * which NativeGuestLauncher.exec does in its catch/finally.
 */
private fun <S : Closeable> createPipePair(
    parentIsReadEnd: Boolean,
    makeParent: (fd: Int, descriptor: FileDescriptor) -> S,
): Pair<S, RawFdHandle> {
    val pfds = ParcelFileDescriptor.createPipe() // IOException: nothing allocated yet
    if (pfds.size != 2) {
        pfds.forEach { it.closeQuietly() }
        throw IOException("ParcelFileDescriptor.createPipe() returned ${pfds.size} fds, expected 2")
    }
    val parentPfd = if (parentIsReadEnd) pfds[0] else pfds[1]
    val childPfd = if (parentIsReadEnd) pfds[1] else pfds[0]

    // Capture FileDescriptor wrappers BEFORE detachFd(): detachFd() clears the
    // PFD's fd (after which getFileDescriptor() would fail), but wrappers
    // captured now are independent objects still holding the fd number.
    val parentDescriptor = parentPfd.fileDescriptor
    val childDescriptor = childPfd.fileDescriptor

    var parent: S? = null
    var child: RawFdHandle? = null
    var parentDetached = false
    var childDetached = false
    try {
        val parentFd = parentPfd.detachFd().also { parentDetached = true }
        val childFd = childPfd.detachFd().also { childDetached = true }
        val parentStream = makeParent(parentFd, parentDescriptor)
        val childHandle = RawFdHandle(childFd, childDescriptor)
        parent = parentStream
        child = childHandle
        return parentStream to childHandle
    } catch (t: Throwable) {
        val parentStream = parent
        if (parentStream != null) {
            parentStream.closeQuietly()
        } else if (parentDetached) {
            closeDescriptorQuietly(parentDescriptor)
        } else {
            parentPfd.closeQuietly()
        }
        val childHandle = child
        if (childHandle != null) {
            childHandle.closeQuietly()
        } else if (childDetached) {
            closeDescriptorQuietly(childDescriptor)
        } else {
            childPfd.closeQuietly()
        }
        throw t
    }
}

private fun closeDescriptorQuietly(descriptor: FileDescriptor) {
    try {
        Os.close(descriptor)
    } catch (_: Exception) {
        // Best-effort cleanup only.
    }
}

internal fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
        // Cleanup paths must not mask the primary failure.
    }
}

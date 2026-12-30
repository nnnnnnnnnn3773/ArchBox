package com.archbox.terminal

import androidx.annotation.StringRes
import com.archbox.ManualLoader
import com.archbox.app.R
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thrown when a [TermSession] cannot create its PTY or exec the guest
 * program. Subtype of [IllegalStateException] (existing catch sites keep
 * working); carries the localizable form for the Android boundary. EN
 * [message] fallback unchanged (incl. the logcat hint).
 */
class TermSessionLaunchException(
    message: String,
    @StringRes val messageRes: Int = 0,
    val messageArgs: List<Any?> = emptyList(),
) : IllegalStateException(message)

/**
 * One live guest-shell terminal: a PTY master fd + child pid created at
 * construction (`createPty` + `forkExecOnPty`), a reader thread decoding
 * output into [transcript]/[lines], and a waiter thread reaping the child.
 *
 * ```kotlin
 * val session = TermSession(
 *     command = listOf("/bin/sh"),
 *     cwd = guestRootfsDir.absolutePath,
 *     rows = 24, cols = 80,
 *     onExit = { code -> guestExited(code) }, // callback thread: see thread rules below
 * )
 * session.sendInput("ls -la\n")
 * session.resize(rows = 40, cols = 120)
 * // ... later, from any thread:
 * session.close()
 * ```
 *
 * Thread rules (see README-INTEGRATION.md):
 *  - Collect [lines]/[transcript] from the main thread: they are [StateFlow]s.
 *  - [sendInput]/[resize]/[signal] may be called from any thread; writes are
 *    serialized so concurrent calls never interleave within one call.
 *  - [onExit] runs on the internal waiter thread, never on main. Hop to
 *    main in the callback before touching UI/`ViewModel` state.
 *  - [close] is idempotent, may be called from any thread except it blocks
 *    for a bounded time (signals escalate HUP -> TERM -> KILL, <= ~1.6 s).
 *    Prefer calling it off the main thread.
 *
 * Output model (M0, deliberately not a VT emulator): raw bytes are decoded
 * as UTF-8 (invalid sequences become U+FFFD), `\r` overwrites the current
 * line, `\b`/DEL erase one char. Escape sequences are kept verbatim in
 * [lines]; [TerminalView] strips them for display. The transcript is capped
 * at [MAX_TRANSCRIPT_CHARS] chars (oldest output, up to a line boundary,
 * is dropped) - scrollback is therefore bounded and lossy under heavy output.
 *
 * @param command argv for the guest process, e.g. `listOf("/bin/sh", "-l")`.
 * Resolved via the guest `PATH` (from [env]) like `execvp`; an absolute
 * path is recommended inside a guest rootfs/proot setup.
 * @param env extra `"KEY" to "value"` entries; `TERM`/`PATH`/`HOME` defaults
 * are supplied underneath (caller wins). The Android app's own environment
 * is never inherited.
 * @param cwd working directory for the child (e.g. the guest rootfs path).
 * @param rows/cols initial window size, applied before exec so the shell's
 * first `TIOCGWINSZ` already sees it.
 * @param onExit invoked exactly once with the encoded exit status
 * (exit code, or `128 + signo` if killed - same encoding as [exitCode]).
 * @throws IllegalStateException if the PTY cannot be created or exec fails.
 */
class TermSession(
    command: List<String>,
    env: Map<String, String> = emptyMap(),
    cwd: String,
    rows: Int = 24,
    cols: Int = 80,
    var onExit: ((exitCode: Int) -> Unit)? = null,
) : Closeable {

    /** Child pid (in the app's pid namespace; the guest exec'd process). */
    val pid: Int

    /** PTY master fd owned by this session. Do not close it externally. */
    val masterFd: Int

    /** Slave device path, e.g. `/dev/pts/3` (informational; kept for debugging). */
    val slaveName: String

    private val _transcript = MutableStateFlow("")
    /** Cumulative decoded output, newest at the end; capped (see class doc). */
    val transcript: StateFlow<String> = _transcript.asStateFlow()

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    /**
     * [transcript] split into logical lines with `\r`/`\b` already applied,
     * ANSI escapes NOT yet stripped (that is the view's job). The last entry
     * is the in-progress line (prompt) and has no trailing newline yet.
     */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val _rawChunks = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /**
     * Best-effort stream of decoded chunks as read. May drop chunks under
     * heavy output if nobody collects - [transcript]/[lines] are the
     * authoritative, lossless-until-cap record.
     */
    val rawChunks: SharedFlow<String> = _rawChunks.asSharedFlow()

    private val _exitCode = MutableStateFlow<Int?>(null)
    /** Null while running; afterwards exit code or `128 + signo`. */
    val exitCode: StateFlow<Int?> = _exitCode.asStateFlow()

    private val _rows = MutableStateFlow(rows.coerceAtLeast(1))
    val currentRows: StateFlow<Int> = _rows.asStateFlow()

    private val _cols = MutableStateFlow(cols.coerceAtLeast(1))
    val currentCols: StateFlow<Int> = _cols.asStateFlow()

    private val builderLock = Any()
    private val writeLock = Any()
    private val transcriptBuilder = StringBuilder()
    private val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val closeInitiated = AtomicBoolean(false)
    private val masterClosed = AtomicBoolean(false)
    private val exitNotified = AtomicBoolean(false)

    private var readerThread: Thread? = null
    private var waiterThread: Thread? = null

    init {
        require(command.isNotEmpty()) { "command must not be empty" }
        val parts = NativePty.createPty()
            ?: throw TermSessionLaunchException(
                "createPty() failed (see logcat tag archpty)",
                messageRes = R.string.engine_terminal_create_pty_failed,
            )
        @Suppress("UNCHECKED_CAST")
        masterFd = parts[0] as Int
        slaveName = parts[1] as String

        val mergedEnv = LinkedHashMap<String, String>()
        mergedEnv["TERM"] = "xterm"
        mergedEnv["PATH"] = "/usr/local/bin:/usr/bin:/bin"
        if (cwd.isNotEmpty()) mergedEnv["HOME"] = cwd
        mergedEnv.putAll(env)
        val envArray = mergedEnv.entries.map { "${it.key}=${it.value}" }.toTypedArray()

        if (rows > 0 && cols > 0) {
            NativePty.setWinsize(masterFd, rows, cols)
        }

        val childPid = launchOnPty(
            masterFd = masterFd,
            slaveName = slaveName,
            command = command,
            env = envArray,
            cwd = cwd,
        )
        if (childPid <= 0) {
            closeMasterOnce()
            throw TermSessionLaunchException(
                "forkExecOnPty(${command.first()}) failed (see logcat tag archpty)",
                messageRes = R.string.engine_terminal_exec_failed,
                messageArgs = listOf(command.first()),
            )
        }
        pid = childPid

        readerThread = Thread({ readerLoop() }, "archpty-reader-$childPid")
            .apply { isDaemon = true; start() }
        waiterThread = Thread({ waiterLoop() }, "archpty-waiter-$childPid")
            .apply { isDaemon = true; start() }
    }

    /**
     * Launches [command] on the PTY slave. Guest-shaped argv
     * (`<rootfs>/lib/ld-linux-... --library-path <dirs> <rootfs><prog> ...`,
     * as built by GuestArgvBuilder) goes through the manual-map loader
     * in-process (setsid/ctty/cwd in the fork child): a kernel execve
     * of the guest ld.so would reset the SIGSYS trap handler and die
     * on glibc's first set_robust_list. Anything else keeps the host
     * [NativePty.forkExecOnPty] path.
     */
    private fun launchOnPty(
        masterFd: Int,
        slaveName: String,
        command: List<String>,
        env: Array<String>,
        cwd: String,
    ): Int {
        val rootfs = guestLdRootfs(command.firstOrNull() ?: "")
        if (rootfs != null && command.size >= 4 && command[1] == "--library-path") {
            val hostTarget = command[3]
            if (hostTarget.startsWith("$rootfs/")) {
                val guestProgram = hostTarget.removePrefix(rootfs)
                val args = command.drop(4).toTypedArray()
                val slaveFd = try {
                    ManualLoader.openPath(slaveName, 2 /* O_RDWR */)
                } catch (t: Throwable) {
                    return -1
                }
                if (slaveFd < 0) return -1
                try {
                    val pid = ManualLoader.execMappedSession(
                        rootfs, guestProgram, args, env, 0, 0,
                        slaveFd, slaveFd, slaveFd, cwd, true,
                    )
                    return pid.toInt()
                } catch (t: Throwable) {
                    return -1
                } finally {
                    try {
                        ManualLoader.closePath(slaveFd)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return NativePty.forkExecOnPty(
            masterFd = masterFd,
            slaveName = slaveName,
            argv = command.toTypedArray(),
            env = env,
            cwd = cwd,
        )
    }

    private fun guestLdRootfs(ldsoPath: String): String? {
        for (suffix in listOf(
            "/lib/ld-linux-aarch64.so.1",
            "/usr/lib/ld-linux-aarch64.so.1",
            "/lib64/ld-linux-aarch64.so.1",
        )) {
            if (ldsoPath.endsWith(suffix)) {
                return ldsoPath.removeSuffix(suffix).ifEmpty { null }
            }
        }
        return null
    }

    /** Writes [text] (UTF-8) to the guest exactly as given; no newline is added. */
    fun sendInput(text: String): Boolean {
        if (text.isEmpty()) return true
        return sendBytes(text.toByteArray(StandardCharsets.UTF_8))
    }

    /** Writes raw [bytes] to the guest. Serialized against other writes. */
    fun sendBytes(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        if (_exitCode.value != null) return false
        synchronized(writeLock) {
            if (_exitCode.value != null) return false
            var offset = 0
            while (offset < bytes.size) {
                val slice = if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size)
                val written = NativePty.writeMaster(masterFd, slice)
                if (written < 0) return false
                if (written == 0) return false
                offset += written
            }
            return true
        }
    }

    /** `TIOCSWINSZ` on the master; the kernel SIGWINCHes the guest fg group. */
    fun resize(rows: Int, cols: Int): Boolean {
        if (rows <= 0 || cols <= 0) return false
        _rows.value = rows
        _cols.value = cols
        return NativePty.setWinsize(masterFd, rows, cols) == 0
    }

    /** Sends signal [sig] (e.g. [SIGINT]) to the guest pid. False if dead/failed. */
    fun signal(sig: Int): Boolean {
        if (_exitCode.value != null) return false
        return NativePty.kill(pid, sig) == 0
    }

    /**
     * Idempotent shutdown: SIGHUP, brief wait, SIGTERM, brief wait,
     * SIGKILL. Closes the master fd exactly once (also done by the reader
     * thread at EOF). Blocks at most ~1.6 s in the worst case; no-op if the
     * child already exited. If a grandchild keeps the slave open the reader
     * thread may outlive this call - it is a daemon, and dropping the
     * session still lets the process move on.
     */
    override fun close() {
        if (!closeInitiated.compareAndSet(false, true)) return
        try {
            if (_exitCode.value == null) {
                NativePty.kill(pid, SIGHUP)
                joinThread(waiterThread, 300)
                if (_exitCode.value == null) {
                    NativePty.kill(pid, SIGTERM)
                    joinThread(waiterThread, 300)
                }
                if (_exitCode.value == null) {
                    NativePty.kill(pid, SIGKILL)
                    joinThread(waiterThread, 1000)
                }
            }
            if (_exitCode.value != null) {
                joinThread(readerThread, 300)
            }
            closeMasterOnce()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            closeMasterOnce()
        }
    }

    private fun joinThread(thread: Thread?, timeoutMs: Long) {
        if (thread == null) return
        if (Thread.currentThread() === thread) return
        try {
            thread.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun closeMasterOnce() {
        if (masterClosed.compareAndSet(false, true)) {
            NativePty.closeFd(masterFd)
        }
    }

    private fun readerLoop() {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            while (true) {
                val n = NativePty.readMaster(masterFd, buffer)
                when {
                    n > 0 -> {
                        val decoded = decodeChunk(buffer, n)
                        if (decoded.isNotEmpty()) {
                            appendOutput(decoded)
                            _rawChunks.tryEmit(decoded)
                        }
                    }
                    n == -2 -> continue // EINTR: retry
                    else -> break        // 0 = EOF, -1 = error/EIO hangup
                }
            }
        } catch (t: Throwable) {
            // Reader must never take the app down; EOF/error path below is
            // the normal exit. Log via the exit path only.
            if (t is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            try {
                val tail = flushDecoder()
                if (tail.isNotEmpty()) appendOutput(tail)
            } catch (t: Throwable) {
                // Nothing sensible left to do at EOF.
            }
            closeMasterOnce()
        }
    }

    private fun waiterLoop() {
        val code = try {
            NativePty.waitPid(pid)
        } catch (t: Throwable) {
            -1
        }
        _exitCode.value = code
        if (exitNotified.compareAndSet(false, true)) {
            try {
                onExit?.invoke(code)
            } catch (t: Throwable) {
                // A throwing callback must not affect session teardown.
            }
        }
    }

    /** Incremental UTF-8 decode; a multi-byte char split across reads is
     *  held by the decoder until its remaining bytes arrive. Reader-thread only. */
    private fun decodeChunk(bytes: ByteArray, length: Int): String {
        val inBuf = ByteBuffer.wrap(bytes, 0, length)
        val outBuf = CharBuffer.allocate(maxOf(16, length))
        val sb = StringBuilder(length)
        while (inBuf.hasRemaining()) {
            outBuf.clear()
            val before = inBuf.position()
            val result = utf8Decoder.decode(inBuf, outBuf, false)
            outBuf.flip()
            sb.append(outBuf)
            if (result.isOverflow) continue
            if (inBuf.hasRemaining() && inBuf.position() == before) break // no progress guard
        }
        return sb.toString()
    }

    private fun flushDecoder(): String {
        val outBuf = CharBuffer.allocate(64)
        val r1 = utf8Decoder.decode(ByteBuffer.allocate(0), outBuf, true)
        outBuf.flip()
        val sb = StringBuilder()
        sb.append(outBuf)
        if (r1.isOverflow) {
            outBuf.clear()
            utf8Decoder.flush(outBuf)
            outBuf.flip()
            sb.append(outBuf)
        } else {
            outBuf.clear()
            utf8Decoder.flush(outBuf)
            outBuf.flip()
            sb.append(outBuf)
        }
        return sb.toString()
    }

    private fun appendOutput(text: String) {
        val snapshot: String
        synchronized(builderLock) {
            transcriptBuilder.append(text)
            if (transcriptBuilder.length > MAX_TRANSCRIPT_CHARS) {
                var cut = transcriptBuilder.length - MAX_TRANSCRIPT_CHARS
                val nl = transcriptBuilder.indexOf('\n', cut)
                if (nl >= 0) cut = nl + 1
                transcriptBuilder.delete(0, cut)
            }
            snapshot = transcriptBuilder.toString()
        }
        _transcript.value = snapshot
        _lines.value = snapshot.split('\n').map { processSegment(it) }
    }

    /**
     * Applies `\r` (restart line) and `\b`/DEL (erase last char) within one
     * line segment. Escape sequences pass through untouched for the view.
     */
    private fun processSegment(segment: String): String {
        val sb = StringBuilder(segment.length)
        for (c in segment) {
            when (c) {
                '\r' -> sb.setLength(0)
                '\b', '\u007F' -> if (sb.isNotEmpty()) sb.deleteCharAt(sb.length - 1)
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    companion object {
        const val SIGHUP = 1
        const val SIGINT = 2
        const val SIGTERM = 15
        const val SIGKILL = 9

        /** Hard cap on retained transcript chars; oldest whole lines drop off. */
        const val MAX_TRANSCRIPT_CHARS = 262_144

        private const val READ_BUFFER_BYTES = 4096
    }
}

package com.archbox.session.adapter

import androidx.annotation.StringRes
import com.archbox.ManualLoader
import com.archbox.session.GuestLauncher
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Thrown by [NativeGuestLauncher.exec] when the guest never started.
 *
 * [errorCode] is the errno reported by `NativeLoader.lastError()` on the
 * calling thread immediately after the failed `execGuest` (ENOENT=2 program
 * or ld-linux missing/not executable, EACCES=13, EINVAL=22, ENOMEM=12, ...),
 * or -1 when the failure happened before/around the native call itself
 * (pipe creation, missing `libarchloader.so`, ...) and no errno applies.
 * The message always carries the errno name, the resolved guest program,
 * the full argv and the rootfs.
 */
class GuestExecException(
    val errorCode: Int,
    message: String,
    cause: Throwable? = null,
    /** Localizable form of [message] for the Android boundary; `0` = EN pass-through only. */
    @StringRes val messageRes: Int = 0,
    val messageArgs: List<Any?> = emptyList(),
) : IOException(message, cause)

/**
 * [GuestLauncher] backed by `NativeLoader` (`libarchloader.so`), in
 * **pipes mode**: the guest's stdin/stdout/stderr are anonymous pipes, not a
 * PTY. There is no line discipline, no job control and `isatty()` is false
 * in the guest — right for provisioning and other non-interactive commands.
 * Interactive terminal sessions belong to the PTY launcher (m1-pty-guest),
 * which attaches the same loader to a PTY slave instead of pipes.
 *
 * `GuestLauncher.exec` returns only a pid (the manager's contract), so the
 * parent pipe ends created here are published in [streams] keyed by pid:
 *
 * ```
 * val pid = launcher.exec(argv, env, cwd)          // usually via GuestSessionManager, on IO
 * launcher.streamsFor(pid)?.stdin?.write(bytes)    // feed guest stdin
 * launcher.streamsFor(pid)?.stdin?.close()         // signal EOF on guest stdin
 * ```
 *
 * If [onStdout]/[onStderr] callbacks are set, daemon reader threads drain
 * the read ends into them (fresh chunk copy per read) and [streams] must not
 * be read directly for that side — two concurrent readers would split the
 * bytes. [waitFor] joins the readers (bounded by [readerJoinTimeoutMs])
 * before returning, so when it returns, all output up to guest exit has
 * been delivered (unless a grandchild kept the pipe open past the timeout).
 *
 * Threading: every method blocks (exec blocks until execve has succeeded or
 * failed, waitFor until reap). Call only off the main thread — through
 * [com.archbox.session.GuestSessionManager] this is guaranteed (IO
 * dispatcher). All methods are thread-safe.
 *
 * Known loader limits surfaced here (see README-INTEGRATION.md):
 * - `cwd` is unsupported: `arch_exec_guest` has no chdir. A non-null cwd is
 *   logged and ignored; the guest inherits the app process's cwd.
 * - The guest sees `<rootfs><program>` (a host path) as its argv[0], because
 *   the loader runs `ld-linux --library-path ... <rootfs><program> args...`.
 * - Program must be a guest ELF executable; a shebang script is handed to
 *   ld.so as an ELF and fails there (guest exits 127, seen via [waitFor]).
 */
class NativeGuestLauncher(
    private val rootfsPath: String,
    /** Invoked on the stdout reader thread with a fresh copy per chunk. Exceptions are logged, draining continues. */
    private val onStdout: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
    /** Invoked on the stderr reader thread with a fresh copy per chunk. Exceptions are logged, draining continues. */
    private val onStderr: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
    /** Buffer size of the stdout/stderr reader threads (only used when callbacks above are set). */
    private val readerBufferSize: Int = DEFAULT_READER_BUFFER_SIZE,
    /** Max total time [waitFor]/[closeStreams] spend joining reader threads after reap. 0 = do not join. */
    private val readerJoinTimeoutMs: Long = DEFAULT_READER_JOIN_TIMEOUT_MS,
    /**
     * Close the guest-stdin write end immediately after a successful exec,
     * so the guest reads EOF at once. Set this when the instance is driven
     * solely through GuestSessionManager provisioning (which has no stdin
     * API — an open stdin pipe would leave stdin-reading commands blocked
     * in waitFor forever). Leave false when the caller feeds stdin itself
     * via [streamsFor] and closes it when done.
     */
    private val closeStdinOnExec: Boolean = false,
    /** Sink for warnings/failures (cwd ignored, errno detail, reader errors). Defaults to stderr. */
    private val logger: (String) -> Unit = { message -> System.err.println(message) },
) : GuestLauncher {

    /** Convenience constructor taking the rootfs as a [File] (e.g. `File(filesDir, "rootfs")`). */
    constructor(
        rootfs: File,
        onStdout: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
        onStderr: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
        readerBufferSize: Int = DEFAULT_READER_BUFFER_SIZE,
        readerJoinTimeoutMs: Long = DEFAULT_READER_JOIN_TIMEOUT_MS,
        closeStdinOnExec: Boolean = false,
        logger: (String) -> Unit = { message -> System.err.println(message) },
    ) : this(
        rootfsPath = rootfs.absolutePath,
        onStdout = onStdout,
        onStderr = onStderr,
        readerBufferSize = readerBufferSize,
        readerJoinTimeoutMs = readerJoinTimeoutMs,
        closeStdinOnExec = closeStdinOnExec,
        logger = logger,
    )

    init {
        require(rootfsPath.isNotBlank()) { "rootfsPath must not be blank" }
        require(!rootfsPath.contains('\u0000')) { "rootfsPath must not contain NUL" }
        require(File(rootfsPath).isAbsolute) {
            "rootfsPath must be an absolute host path (e.g. /data/data/<pkg>/files/rootfs), was: $rootfsPath"
        }
        require(readerBufferSize > 0) { "readerBufferSize must be > 0, was $readerBufferSize" }
        require(readerJoinTimeoutMs >= 0) { "readerJoinTimeoutMs must be >= 0, was $readerJoinTimeoutMs" }
    }

    private val streamsByPid = ConcurrentHashMap<Int, GuestStreams>()
    private val readerThreadsByPid = ConcurrentHashMap<Int, List<Thread>>()

    /** Snapshot of live parent pipe ends, keyed by guest pid. Entries are removed by [waitFor]/[closeStreams]. */
    val streams: Map<Int, GuestStreams>
        get() = streamsByPid.toMap()

    /** Parent pipe ends for [pid], or null if unknown/already cleaned up. */
    fun streamsFor(pid: Int): GuestStreams? = streamsByPid[pid]

    /**
     * Creates stdin/stdout/stderr pipes, calls `execGuest`, and returns the
     * guest pid as soon as execve has succeeded (the loader reports pre-exec
     * failure synchronously via its error pipe, so a return means the guest
     * really started).
     *
     * Program resolution: `argv[0]` containing `/` is taken as a guest path
     * (leading `/` added if missing, mirroring the loader). A bare name such
     * as `pacman` is resolved against `env["PATH"]` (guest paths, in order)
     * by checking `<rootfs><entry>/<name>` for an executable file; if none
     * matches, the first PATH entry is used as the guess and the loader's
     * own ENOENT/EACCES (via [GuestExecException]) reports the truth.
     *
     * @throws GuestExecException if the guest never started (all pipe fds
     *   closed before throwing; no entry is left in [streams]).
     * @throws IllegalArgumentException on blank argv[0], NULs, or bad env keys.
     */
    override fun exec(argv: List<String>, env: Map<String, String>, cwd: File?): Int {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        require(argv[0].isNotBlank()) { "argv[0] must not be blank" }
        for ((index, arg) in argv.withIndex()) {
            require(!arg.contains('\u0000')) { "argv[$index] must not contain NUL" }
        }
        val envPairs = env.entries.map { (key, value) ->
            require(key.isNotBlank() && !key.contains('=') && !key.contains('\u0000')) {
                "invalid env key '$key' (must be non-blank, no '=', no NUL)"
            }
            require(!value.contains('\u0000')) { "env value for '$key' must not contain NUL" }
            "$key=$value"
        }.toTypedArray()

        if (cwd != null) {
            logger(
                "NativeGuestLauncher.exec: cwd=$cwd is unsupported by arch_exec_guest " +
                    "(loader has no chdir); ignoring it for ${argv[0]}"
            )
        }

        val program = resolveProgramInGuest(rootfsPath, argv[0], env["PATH"])
        // Loader builds argv as [ld.so, --library-path, ..., <rootfs><program>, args...]:
        // args are guest argv[1..]; argv[0] itself is NOT passed again.
        val args = argv.drop(1).toTypedArray()

        var stdinPipe: OutputPipe? = null
        var stdoutPipe: InputPipe? = null
        var stderrPipe: InputPipe? = null
        var startedPid = -1 // > 0 only once execGuest has returned a live pid
        try {
            val stdinPipeCreated = createOutputPipe().also { stdinPipe = it }
            val stdoutPipeCreated = createInputPipe().also { stdoutPipe = it }
            val stderrPipeCreated = createInputPipe().also { stderrPipe = it }

            val pidLong = ManualLoader.execMapped(
                rootfsPath,
                program,
                args,
                envPairs,
                0,
                0,
                stdinPipeCreated.child.fd,
                stdoutPipeCreated.child.fd,
                stderrPipeCreated.child.fd,
            )
            if (pidLong !in 1..Int.MAX_VALUE.toLong()) {
                // Capture errno NOW: lastError() is thread-local and any later
                // native call on this thread would overwrite it.
                val errno = lastErrorQuietly()
                throw GuestExecException(
                    errorCode = errno,
                    message = "execGuest failed errno=$errno (${errnoName(errno)}) " +
                        "program=$program argv=$argv rootfs=$rootfsPath",
                    messageRes = com.archbox.app.R.string.engine_guest_exec_failed,
                    messageArgs = listOf(errno, errnoName(errno), program, argv.toString(), rootfsPath),
                )
            }
            startedPid = pidLong.toInt()

            val streams = GuestStreams(
                pid = startedPid,
                stdin = stdinPipeCreated.parent,
                stdout = stdoutPipeCreated.parent,
                stderr = stderrPipeCreated.parent,
            )
            streamsByPid.put(startedPid, streams)?.let { stale ->
                // Pid reuse with a leaked previous entry: close the stale ends
                // rather than orphaning their fds.
                logger("NativeGuestLauncher: replacing stale streams for reused pid=$startedPid")
                stale.closeQuietly()
            }
            startReaderThreads(startedPid, streams)
            if (closeStdinOnExec) {
                streams.stdin.close()
            }
            return startedPid
        } catch (t: Throwable) {
            if (startedPid > 0) {
                // Guest is running but local follow-up failed: do not orphan it.
                reapStartedGuest(startedPid, t)
                streamsByPid.remove(startedPid)?.closeQuietly()
                readerThreadsByPid.remove(startedPid)
            }
            // Parent ends of any pipes already created (no-ops for ends whose
            // GuestStreams was registered above and just closed; each stream
            // close is single-shot). Child ends are closed in finally.
            stdinPipe?.parent?.closeQuietly()
            stdoutPipe?.parent?.closeQuietly()
            stderrPipe?.parent?.closeQuietly()
            throw when (t) {
                is GuestExecException -> t.also { logger("NativeGuestLauncher: ${it.message}") }
                is IllegalArgumentException -> t
                else -> GuestExecException(
                    errorCode = -1,
                    message = "exec failed before/during execGuest for program=$program argv=$argv " +
                        "rootfs=$rootfsPath: ${t.message ?: t.javaClass.simpleName}",
                    cause = t,
                    messageRes = com.archbox.app.R.string.engine_guest_exec_pre_failed,
                    messageArgs = listOf(
                        program, argv.toString(), rootfsPath,
                        t.message ?: t.javaClass.simpleName,
                    ),
                ).also { logger("NativeGuestLauncher: ${it.message}") }
            }
        } finally {
            // The loader dup()'d the child fds, so OUR copies are closed here
            // unconditionally: on success this is what lets the parent read
            // ends see EOF when the guest exits; on failure it is the leak
            // guard. Runs also on the return path above.
            stdinPipe?.child?.closeQuietly()
            stdoutPipe?.child?.closeQuietly()
            stderrPipe?.child?.closeQuietly()
        }
    }

    /**
     * `killGuest(pid, signal)`. Returns true iff the signal was delivered.
     * ESRCH (no such process — the usual race after a natural exit) is a
     * quiet false; other errnos are logged. Never throws: callers such as
     * GuestSessionManager ignore the result during TERM/KILL escalation.
     */
    override fun kill(pid: Int, signal: Int): Boolean {
        if (pid <= 0 || signal !in 1..64) {
            logger("NativeGuestLauncher.kill: invalid pid=$pid signal=$signal")
            return false
        }
        val rc = try {
            ManualLoader.killGuest(pid.toLong(), signal)
        } catch (t: Throwable) {
            logger("NativeGuestLauncher.kill: killGuest(pid=$pid, sig=$signal) threw ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        if (rc == 0) return true
        val errno = lastErrorQuietly()
        if (errno != ERRNO_ESRCH) {
            logger("NativeGuestLauncher.kill: killGuest(pid=$pid, sig=$signal) failed errno=$errno (${errnoName(errno)})")
        }
        return false
    }

    /**
     * Whether [pid] is still running.
     *
     * A zombie child still answers `kill(pid, 0)`, so probing with kill alone
     * would report an exited-but-not-reaped guest as alive forever — and
     * GuestSessionManager polls isAlive before waitFor, so it would escalate
     * TERM→KILL and give up (-1) on a process that had already exited.
     * Therefore `/proc/<pid>/stat` is authoritative when present: state `Z`
     * (or `X`) means dead-for-our-purposes (reaping is [waitFor]'s job).
     * If `/proc` is mounted and has no entry for the pid, the process is
     * gone. Only when `/proc` itself is unavailable do we fall back to
     * `killGuest(pid, 0)` (0 or EPERM = alive, ESRCH = gone).
     */
    override fun isAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val procEntry = File("/proc/$pid")
        if (procEntry.exists()) {
            val state = procState(pid)
            if (state != null) {
                return state != 'Z' && state != 'X' && state != 'x'
            }
            // Entry exists but stat unreadable/unparseable: fall through to kill probe.
        } else if (File("/proc/self/stat").exists()) {
            return false // /proc mounted, no such pid: reaped or never existed.
        }
        val rc = try {
            ManualLoader.killGuest(pid.toLong(), 0)
        } catch (t: Throwable) {
            logger("NativeGuestLauncher.isAlive: killGuest(pid=$pid, 0) threw ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        if (rc == 0) return true
        return lastErrorQuietly() == ERRNO_EPERM // EPERM: exists, just not ours to signal.
    }

    /**
     * Blocks until [pid] is reaped and returns the decoded status
     * (0..255 normal exit, 128+signal). Reader threads are joined (bounded,
     * see [readerJoinTimeoutMs]) and the pid's streams closed/removed before
     * returning, so callbacks have seen everything the guest wrote up to
     * exit — short of a grandchild holding the pipe past the timeout.
     *
     * Must be called off the main thread (GuestSessionManager guarantees
     * IO); interrupting the calling thread does not unblock the native wait.
     *
     * @throws IllegalStateException if `waitGuest` fails (e.g. ECHILD: not
     *   our child / already reaped). Streams are still cleaned up. The
     *   manager's -1 "not reaped" sentinel is distinct from this: -1 is
     *   never returned as a status.
     */
    override fun waitFor(pid: Int): Int {
        require(pid > 0) { "pid must be > 0, was $pid" }
        val decoded = try {
            ManualLoader.waitGuest(pid.toLong())
        } catch (t: Throwable) {
            cleanupStreams(pid)
            throw IllegalStateException(
                "waitGuest(pid=$pid) threw ${t.javaClass.simpleName}: ${t.message}", t
            )
        }
        if (decoded == -1) {
            val errno = lastErrorQuietly()
            cleanupStreams(pid)
            throw IllegalStateException(
                "waitGuest(pid=$pid) failed errno=$errno (${errnoName(errno)}): " +
                    "pid is not a child of this process or was already reaped"
            )
        }
        cleanupStreams(pid)
        return decoded
    }

    /**
     * Tears down the pipe ends for [pid] (joining its reader threads,
     * bounded) and removes them from [streams]. No-op if already cleaned up
     * (e.g. after [waitFor]). To signal EOF on guest stdin only, close
     * `streamsFor(pid)?.stdin` instead — this closes all three ends, and a
     * guest still writing afterwards gets SIGPIPE.
     */
    fun closeStreams(pid: Int) = cleanupStreams(pid)

    /** [closeStreams] for every live pid. */
    fun closeAllStreams() {
        streamsByPid.keys.toList().forEach { cleanupStreams(it) }
        readerThreadsByPid.keys.toList().forEach { cleanupStreams(it) }
    }

    private fun cleanupStreams(pid: Int) {
        val threads = readerThreadsByPid.remove(pid).orEmpty()
        joinReaderThreads(pid, threads)
        streamsByPid.remove(pid)?.closeQuietly()
    }

    private fun joinReaderThreads(pid: Int, threads: List<Thread>) {
        if (threads.isEmpty() || readerJoinTimeoutMs <= 0L) return
        val deadlineNanos = System.nanoTime() + readerJoinTimeoutMs * 1_000_000L
        for (thread in threads) {
            if (thread === Thread.currentThread()) continue // callback must not join itself
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) break
            try {
                thread.join(remainingMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (thread.isAlive) {
                logger(
                    "NativeGuestLauncher: reader thread ${thread.name} for pid=$pid still alive " +
                        "after ${readerJoinTimeoutMs}ms (a grandchild may hold the pipe open); proceeding"
                )
            }
        }
    }

    private fun startReaderThreads(pid: Int, streams: GuestStreams) {
        val threads = mutableListOf<Thread>()
        onStdout?.let { callback ->
            threads += readerThread(pid, "stdout", streams.stdout, callback)
        }
        onStderr?.let { callback ->
            threads += readerThread(pid, "stderr", streams.stderr, callback)
        }
        if (threads.isNotEmpty()) {
            readerThreadsByPid[pid] = threads.toList()
        }
    }

    private fun readerThread(
        pid: Int,
        streamName: String,
        stream: GuestPipeInputStream,
        callback: (pid: Int, chunk: ByteArray) -> Unit,
    ): Thread {
        val thread = Thread(
            {
                val buffer = ByteArray(readerBufferSize)
                while (true) {
                    val n = try {
                        stream.read(buffer)
                    } catch (e: IOException) {
                        if (!stream.isClosed) {
                            logger("NativeGuestLauncher: $streamName reader for pid=$pid failed: ${e.message}")
                        }
                        break
                    }
                    if (n < 0) break // EOF: guest (and any pipe heirs) closed the write end
                    if (n == 0) continue
                    val chunk = buffer.copyOf(n) // fresh copy: callback may retain it
                    try {
                        callback(pid, chunk)
                    } catch (t: Throwable) {
                        logger(
                            "NativeGuestLauncher: $streamName callback for pid=$pid threw " +
                                "${t.javaClass.simpleName}: ${t.message} (draining continues)"
                        )
                    }
                }
            },
            "archbox-guest-$pid-$streamName",
        )
        thread.isDaemon = true // a blocked read on a closed fd may never wake; never pin the JVM/app down
        thread.start()
        return thread
    }

    /**
     * Best-effort kill+reap for a guest whose exec succeeded but whose local
     * follow-up failed, so the failure path never orphans a running guest.
     * Bounded polling via the zombie-aware [isAlive]; if the guest somehow
     * survives SIGKILL + grace it is logged (pid leaked) rather than blocking
     * the exec caller forever in a native wait.
     */
    private fun reapStartedGuest(pid: Int, cause: Throwable) {
        try {
            ManualLoader.killGuest(pid.toLong(), SIGKILL)
            val deadlineNanos = System.nanoTime() + ORPHAN_REAP_GRACE_MS * 1_000_000L
            while (isAlive(pid) && System.nanoTime() < deadlineNanos) {
                try {
                    Thread.sleep(ORPHAN_REAP_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (!isAlive(pid)) {
                ManualLoader.waitGuest(pid.toLong())
            } else {
                logger(
                    "NativeGuestLauncher: guest pid=$pid survived SIGKILL during cleanup after " +
                        "${cause.javaClass.simpleName}; pid may leak until process exit"
                )
            }
        } catch (t: Throwable) {
            logger(
                "NativeGuestLauncher: best-effort reap of pid=$pid after " +
                    "${cause.javaClass.simpleName} failed: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    /** One-letter state from /proc/<pid>/stat, or null if unreadable/unparseable. */
    private fun procState(pid: Int): Char? {
        val text = try {
            File("/proc/$pid/stat").readText()
        } catch (_: Exception) {
            return null // IOException / SecurityException: caller falls back to kill probe
        }
        // Format: "<pid> (<comm>) <state> ..." — comm may contain spaces and
        // parens, so the state is the char after the LAST ')' + following space.
        val closeParen = text.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= text.length) return null
        return text[closeParen + 2]
    }

    private fun lastErrorQuietly(): Int = try {
        ManualLoader.lastError()
    } catch (_: Throwable) {
        -1
    }

    companion object {
        const val DEFAULT_READER_BUFFER_SIZE = 8 * 1024
        const val DEFAULT_READER_JOIN_TIMEOUT_MS = 2_000L

        private const val SIGKILL = 9
        private const val ERRNO_EPERM = 1
        private const val ERRNO_ESRCH = 3
        private const val ORPHAN_REAP_GRACE_MS = 500L
        private const val ORPHAN_REAP_POLL_MS = 10L

        private val DEFAULT_GUEST_PATH = listOf("/usr/local/bin", "/usr/bin", "/bin")

        /**
         * Resolves [program] to a guest-absolute path.
         *
         * Contains `/`: returned with a leading `/` (guest-relative `usr/bin/x`
         * becomes `/usr/bin/x`, matching the loader's own normalisation).
         * Bare name: each entry of [pathEnv] (colon-separated guest paths;
         * [DEFAULT_GUEST_PATH] when null/blank) is tried in order against
         * `<rootfsPath><entry>/<program>`; the first executable regular file
         * wins. If none matches, the first entry's path is returned as a
         * guess and the loader's access() check produces the real errno.
         */
        internal fun resolveProgramInGuest(
            rootfsPath: String,
            program: String,
            pathEnv: String?,
        ): String {
            if (program.contains('/')) {
                return if (program.startsWith("/")) program else "/$program"
            }
            val entries = pathEnv
                ?.split(':')
                ?.map { it.trim().trimEnd('/') }
                ?.filter { it.isNotEmpty() }
                ?.ifEmpty { DEFAULT_GUEST_PATH }
                ?: DEFAULT_GUEST_PATH
            fun guestPath(entry: String): String {
                val dir = if (entry.startsWith("/")) entry else "/$entry"
                return "$dir/$program"
            }
            for (entry in entries) {
                val guestPath = guestPath(entry)
                // Strip the leading '/' so File(parent, child) stays under rootfs.
                val hostFile = File(rootfsPath, guestPath.removePrefix("/"))
                if (hostFile.isFile && hostFile.canExecute()) {
                    return guestPath
                }
            }
            return guestPath(entries.first())
        }

        /** Common errno → name for log/exception messages; -1 means "not applicable". */
        internal fun errnoName(errno: Int): String = when (errno) {
            -1 -> "n/a"
            1 -> "EPERM"
            2 -> "ENOENT"
            3 -> "ESRCH"
            4 -> "EINTR"
            5 -> "EIO"
            8 -> "ENOEXEC"
            9 -> "EBADF"
            10 -> "ECHILD"
            11 -> "EAGAIN"
            12 -> "ENOMEM"
            13 -> "EACCES"
            14 -> "EFAULT"
            22 -> "EINVAL"
            26 -> "ETXTBSY"
            28 -> "ENOSPC"
            32 -> "EPIPE"
            else -> "errno_$errno"
        }
    }
}

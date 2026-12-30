package com.archbox.session.proot

import android.system.Os
import com.archbox.NativeLoader
import com.archbox.session.GuestLauncher
import com.archbox.session.adapter.GuestExecException
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The three parent ends (`Process` pipes) of one proot guest process.
 *
 * This is deliberately NOT `com.archbox.session.adapter.GuestStreams`: that type
 * (see `PipeStreams.kt` in the adapter) holds `GuestPipeInputStream` /
 * `GuestPipeOutputStream` — fd-backed wrappers whose constructors take a raw
 * `FileDescriptor`. A `java.lang.Process` exposes already-open
 * `InputStream`/`OutputStream` objects, not fds we own, so a `GuestStreams`
 * cannot be built from them without reflective fd extraction. [ProotStreams]
 * therefore carries the plain `java.io` streams with the same ownership
 * contract: exactly one closer (this object), [close] is idempotent and
 * never throws, stdin is closed first so a guest blocked on fd 0 sees EOF.
 *
 * Who needs adapting: `GuestSessionManager` itself has no streams map (it
 * tracks only the pid), so it accepts this launcher unchanged. Only call
 * sites that read `NativeGuestLauncher.streamsFor(pid)` as `GuestStreams`
 * must switch to the [ProotGuestLauncher.streamsFor] type (or map the three
 * plain streams onto their own holder). See README-INTEGRATION.md.
 */
class ProotStreams(
    val pid: Int,
    /** Write end towards guest stdin. Close it to signal EOF to the guest. */
    val stdin: OutputStream,
    /** Read end from guest stdout (`redirectErrorStream=false`: separate from stderr). */
    val stdout: InputStream,
    /** Read end from guest stderr. */
    val stderr: InputStream,
) : Closeable {

    private val closedFlag = AtomicBoolean(false)

    val isClosed: Boolean get() = closedFlag.get()

    /** Idempotent; per-stream failures are swallowed (cleanup must not mask errors). */
    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        closeQuietly(stdin)
        closeQuietly(stdout)
        closeQuietly(stderr)
    }

    override fun toString(): String =
        "ProotStreams(pid=$pid, stdin=$stdin, stdout=$stdout, stderr=$stderr)"

    private fun closeQuietly(stream: java.io.Closeable) {
        try {
            stream.close()
        } catch (_: Exception) {
            // Already closed / process gone: close must stay safe to repeat.
        }
    }
}

/**
 * Interim-fallback [GuestLauncher] that runs the guest under the bundled
 * **proot** binary instead of the manual-map loader, while that loader
 * matures. Selected at construction time (see README-INTEGRATION.md for the
 * planned `ARCHBOX_RUNTIME=proot|manual` toggle); it is a drop-in for
 * `NativeGuestLauncher` as far as `GuestSessionManager` is concerned.
 *
 * Mechanism: `ProcessBuilder` in the app process execs
 * `<nativeLibraryDir>/libproot.so` (the proot binary packaged in `jniLibs`
 * under the `.so` name — with `useLegacyPackaging=true` AGP extracts it as a
 * real, executable file in `nativeLibraryDir`; no `System.loadLibrary`, no
 * `chmod`). Full argv shape is built by [ProotArgsBuilder]:
 *
 * ```
 * libproot.so --rootfs=<rootfs> --cwd=<guestCwd> --bind=/dev --bind=/proc --bind=/sys
 *             [--bind=<filesDir>/.wayland-rt:/run/user/1000] [--bind=<tmpHost>:/tmp]
 *             [--kill-on-exit] /usr/bin/env KEY=VAL... <argv...>
 * ```
 *
 * Environment travels both channels (CronyX Guest-mode pattern): the
 * `ProcessBuilder` environment is *cleared* and set to the guest-rewritten
 * env (see [ProotArgsBuilder.rewriteEnvForGuest]) plus `PROOT_LOADER` when
 * the loader file exists, and the same pairs are repeated as
 * `/usr/bin/env KEY=VAL...` argv inside proot, where they win over the
 * inherited copy and drive the guest `PATH` lookup for bare program names.
 *
 * Streams: `redirectErrorStream=false`, so guest stdout/stderr stay separate
 * pipes, exposed as [ProotStreams] in [streams] keyed by pid (the
 * [GuestLauncher] contract returns only a pid). Optional [onStdout]/
 * [onStderr] callbacks get daemon reader threads exactly like the manual
 * adapter; [waitFor] joins them (bounded) before returning.
 *
 * The pid handed to the manager is the **host pid of the proot tracer
 * process**, not the guest pid inside the rootfs (that one is a ptrace
 * child of proot and is not directly visible). Consequences, all documented
 * rather than hidden:
 * - `kill(pid, sig)` signals proot. Arbitrary signals go through
 *   `NativeLoader.killGuest(pid, sig)` — a plain `kill(2)` JNI wrapper in
 *   this same-uid app process, the same signaler `NativeGuestLauncher`
 *   uses; it knows nothing about proot and needs no guest cooperation.
 *   If `libarchloader.so` is absent in a proot-only build (the
 *   `NativeLoader` reference then throws on first use, caught here),
 *   fallback is `android.system.Os.kill`, then `Process.destroy()`
 *   (SIGTERM) / `destroyForcibly()` (SIGKILL) for tracked pids. Inject
 *   [killGuestFn] to replace the signaler outright.
 * - `--kill-on-exit` (default on) makes proot kill its tracee when proot
 *   exits, so SIGKILL against the proot pid does not leave a live,
 *   untraced guest behind. Grandchildren may still outlive it.
 *
 * Threading: every method blocks and is thread-safe; call only off the main
 * thread — `GuestSessionManager` dispatches on IO. One caveat vs the manual
 * adapter: pid discovery after `pb.start()` scans `/proc` for the youngest
 * child of this process whose exe/cmdline is `libproot.so`, so *concurrent*
 * `exec` calls can in principle race that scan. The manager serialises
 * execs; direct concurrent callers should serialise themselves.
 *
 * @throws GuestExecException from [exec] when the guest never started
 *   (missing proot/loader/env files, `ProcessBuilder.start` failure, pid
 *   undiscoverable). `errorCode` is -1: `java.io` reports no errno.
 */
class ProotGuestLauncher(
    private val rootfsPath: String,
    /** Directory holding `libproot.so` (`ApplicationInfo.nativeLibraryDir`). */
    private val nativeLibraryDir: String,
    /**
     * Host Wayland runtime dir (`<filesDir>/.wayland-rt`). When set, it is
     * bound to [waylandGuestDir] inside the guest and a matching
     * `XDG_RUNTIME_DIR` env value is rewritten to [waylandGuestDir].
     */
    private val waylandRuntimeDir: File? = null,
    /**
     * Optional explicit host tmp dir bound to guest `/tmp`. Default null:
     * guest `/tmp` already lands in `<rootfs>/tmp` via `--rootfs` and
     * `TMPDIR` is env-rewritten to `/tmp`.
     */
    private val tmpBindHost: File? = null,
    private val waylandGuestDir: String = ProotArgsBuilder.DEFAULT_WAYLAND_GUEST_DIR,
    /**
     * Proot loader helper file. Null means the default
     * `<nativeLibraryDir>/libproot-loader.so`. Its path is exported to proot
     * via the `PROOT_LOADER` env var (UNVERIFIED that the bundled build
     * honours it; proot's primary mechanism is finding the loader next to
     * the binary, which `nativeLibraryDir` placement already satisfies).
     */
    private val loaderPath: File? = null,
    /**
     * Also pass `--loader=<loaderPath>`. Default false: an argument the
     * bundled proot build may not support would fail every exec. Enable
     * only after confirming `--loader` in `proot --help` on device.
     */
    private val useLoaderArg: Boolean = false,
    /** Emit `--kill-on-exit` so a killed proot does not orphan its tracee. */
    private val killOnExit: Boolean = true,
    /** Guest `env` executable used to inject env pairs (must exist in rootfs). */
    private val envExe: String = ProotArgsBuilder.DEFAULT_ENV_EXE,
    /** Rootfs-strip host paths in env values (see ProotArgsBuilder.rewriteEnvForGuest). */
    private val stripRootfsPrefixFromEnv: Boolean = true,
    /** Invoked on the stdout reader thread with a fresh copy per chunk. */
    private val onStdout: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
    /** Invoked on the stderr reader thread with a fresh copy per chunk. */
    private val onStderr: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
    private val readerBufferSize: Int = DEFAULT_READER_BUFFER_SIZE,
    private val readerJoinTimeoutMs: Long = DEFAULT_READER_JOIN_TIMEOUT_MS,
    /**
     * Close guest stdin immediately after a successful exec (guest reads EOF
     * at once). Set true when driven solely through `GuestSessionManager`
     * provisioning, which has no stdin API.
     */
    private val closeStdinOnExec: Boolean = false,
    /** Signaler override returning a kill(2)-style rc (0 = delivered). Null = NativeLoader.killGuest. */
    private val killGuestFn: ((pid: Int, signal: Int) -> Int)? = null,
    /** Sink for warnings/failures. Defaults to stderr. */
    private val logger: (String) -> Unit = { message -> System.err.println(message) },
) : GuestLauncher {

    /** Convenience constructor taking the rootfs / native lib dir as [File]s. */
    constructor(
        rootfs: File,
        nativeLibDir: File,
        waylandRuntimeDir: File? = null,
        tmpBindHost: File? = null,
        onStdout: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
        onStderr: ((pid: Int, chunk: ByteArray) -> Unit)? = null,
        closeStdinOnExec: Boolean = false,
        logger: (String) -> Unit = { message -> System.err.println(message) },
    ) : this(
        rootfsPath = rootfs.absolutePath,
        nativeLibraryDir = nativeLibDir.absolutePath,
        waylandRuntimeDir = waylandRuntimeDir,
        tmpBindHost = tmpBindHost,
        onStdout = onStdout,
        onStderr = onStderr,
        closeStdinOnExec = closeStdinOnExec,
        logger = logger,
    )

    init {
        require(rootfsPath.isNotBlank()) { "rootfsPath must not be blank" }
        require(!rootfsPath.contains('\u0000')) { "rootfsPath must not contain NUL" }
        require(File(rootfsPath).isAbsolute) {
            "rootfsPath must be an absolute host path (e.g. /data/data/<pkg>/files/rootfs), was: $rootfsPath"
        }
        require(nativeLibraryDir.isNotBlank()) { "nativeLibraryDir must not be blank" }
        require(File(nativeLibraryDir).isAbsolute) {
            "nativeLibraryDir must be an absolute path (ApplicationInfo.nativeLibraryDir), was: $nativeLibraryDir"
        }
        require(readerBufferSize > 0) { "readerBufferSize must be > 0, was $readerBufferSize" }
        require(readerJoinTimeoutMs >= 0) { "readerJoinTimeoutMs must be >= 0, was $readerJoinTimeoutMs" }
    }

    private val prootBinary: File = File(nativeLibraryDir, PROOT_FILE_NAME)

    private fun effectiveLoader(): File = loaderPath ?: File(nativeLibraryDir, LOADER_FILE_NAME)

    private val streamsByPid = ConcurrentHashMap<Int, ProotStreams>()
    private val processesByPid = ConcurrentHashMap<Int, Process>()
    private val readerThreadsByPid = ConcurrentHashMap<Int, List<Thread>>()

    /** Snapshot of live proot pipe ends, keyed by proot pid. Removed by [waitFor]/[closeStreams]. */
    val streams: Map<Int, ProotStreams>
        get() = streamsByPid.toMap()

    /** Pipe ends for [pid] (the proot pid returned by [exec]), or null if unknown/cleaned up. */
    fun streamsFor(pid: Int): ProotStreams? = streamsByPid[pid]

    /**
     * Starts `argv` inside proot and returns the proot host pid as soon as
     * the process is spawned (unlike the manual loader this cannot confirm
     * the guest execve succeeded: a missing guest program then surfaces as
     * a non-zero exit from [waitFor] — typically 127 from `/usr/bin/env` —
     * not as an exception here).
     *
     * @param cwd host [File] *inside* the rootfs (e.g. `File(rootfs, "home/archbox")`),
     *   translated to the guest `--cwd=` by [ProotArgsBuilder.toGuestPath];
     *   null -> guest `/`. A cwd outside the rootfs throws
     *   [IllegalArgumentException] before anything is spawned (the manual
     *   adapter instead logs and ignores cwd — proot honours it).
     * @throws GuestExecException if proot/`env` files are missing or the
     *   process cannot be started / its pid determined. On any failure
     *   after spawn the child is destroyed and reaped (bounded) so no
     *   proot is orphaned, and no [streams] entry is left.
     */
    override fun exec(argv: List<String>, env: Map<String, String>, cwd: File?): Int {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        require(argv[0].isNotBlank()) { "argv[0] must not be blank" }

        if (!prootBinary.isFile) {
            throw GuestExecException(
                errorCode = -1,
                message = "proot binary missing: ${prootBinary.absolutePath} " +
                    "(expected libproot.so in jniLibs with useLegacyPackaging=true) " +
                    "argv=$argv rootfs=$rootfsPath",
            ).also { logger("ProotGuestLauncher: ${it.message}") }
        }
        val loader = effectiveLoader()
        if (!loader.isFile) {
            logger(
                "ProotGuestLauncher: loader not found at ${loader.absolutePath}; proot may " +
                    "still locate its helper next to the binary under a build-specific name, " +
                    "otherwise the guest will fail inside proot (see waitFor exit code)"
            )
        }
        val envExeHostFile = File(rootfsPath, envExe.removePrefix("/"))
        if (!envExeHostFile.isFile) {
            throw GuestExecException(
                errorCode = -1,
                message = "guest env executable missing: $envExe (host: ${envExeHostFile.absolutePath}) " +
                    "argv=$argv rootfs=$rootfsPath",
            ).also { logger("ProotGuestLauncher: ${it.message}") }
        }

        val guestCwd = if (cwd == null) {
            "/"
        } else {
            ProotArgsBuilder.toGuestPath(rootfsPath, cwd.absolutePath)
        }

        val rewrittenEnv = ProotArgsBuilder.rewriteEnvForGuest(
            rootfsPath = rootfsPath,
            env = env,
            waylandRuntimeDirPath = waylandRuntimeDir?.absolutePath,
            waylandGuestDir = waylandGuestDir,
            stripRootfsPrefix = stripRootfsPrefixFromEnv,
        )
        val xdg = env["XDG_RUNTIME_DIR"]
        if (xdg != null && waylandRuntimeDir != null &&
            rewrittenEnv["XDG_RUNTIME_DIR"] == xdg && xdg.startsWith("/")
        ) {
            logger(
                "ProotGuestLauncher: XDG_RUNTIME_DIR=$xdg does not match configured " +
                    "waylandRuntimeDir=${waylandRuntimeDir.absolutePath}; keeping it verbatim " +
                    "(bind a matching dir or fix the env — the guest socket path may not exist)"
            )
        }
        if (rewrittenEnv.containsKey("LD_PRELOAD")) {
            logger(
                "ProotGuestLauncher: LD_PRELOAD is set (${rewrittenEnv["LD_PRELOAD"]}); proot mode " +
                    "normally needs no path-shim preload (proot translates paths itself) — " +
                    "a host-path .so outside the rootfs/binds will not load in the guest"
            )
        }

        val binds = ProotArgsBuilder.defaultBinds(
            waylandRuntimeDirPath = waylandRuntimeDir?.absolutePath,
            tmpBindHostPath = tmpBindHost?.absolutePath,
            waylandGuestDir = waylandGuestDir,
        )
        val command = ProotArgsBuilder.buildCommand(
            prootBinaryPath = prootBinary.absolutePath,
            rootfsPath = rootfsPath,
            binds = binds,
            guestCwd = guestCwd,
            argv = argv,
            env = rewrittenEnv,
            envExe = envExe,
            loaderPath = loader.absolutePath,
            useLoaderArg = useLoaderArg,
            killOnExit = killOnExit,
        )

        val processBuilder = ProcessBuilder(command)
        processBuilder.redirectErrorStream(false)
        // Host cwd of the proot process itself (the guest cwd is --cwd above):
        // keep relative resolution inside proot sane, preferring the caller's
        // host cwd, then the rootfs.
        val hostDir = cwd?.takeIf { it.isDirectory } ?: File(rootfsPath).takeIf { it.isDirectory }
        if (hostDir != null) processBuilder.directory(hostDir)

        val prootEnv = processBuilder.environment()
        prootEnv.clear() // never leak the app process env (LD_LIBRARY_PATH etc.) into the guest
        prootEnv.putAll(rewrittenEnv)
        if (loader.isFile) prootEnv[PROOT_LOADER_ENV] = loader.absolutePath
        // rewrittenEnv is deliberately duplicated into the /usr/bin/env argv by
        // the builder: env(1) applies its pairs last and uses them for the
        // guest PATH lookup of a bare argv[0]. See ProotArgsBuilder KDoc.

        var process: Process? = null
        var startedPid = -1
        try {
            process = processBuilder.start()
            startedPid = pidOf(process, prootBinary.absolutePath)
                ?: throw GuestExecException(
                    errorCode = -1,
                    message = "proot started but its pid could not be determined " +
                        "(Process.pid() reflection and /proc scan both failed) command=$command",
                )

            val streams = ProotStreams(
                pid = startedPid,
                stdin = process.outputStream,
                stdout = process.inputStream,
                stderr = process.errorStream,
            )
            processesByPid.put(startedPid, process)?.let { stale ->
                logger("ProotGuestLauncher: replacing stale process entry for reused pid=$startedPid")
                destroyQuietly(stale)
            }
            streamsByPid.put(startedPid, streams)?.let { stale ->
                logger("ProotGuestLauncher: replacing stale streams for reused pid=$startedPid")
                stale.close()
            }
            startReaderThreads(startedPid, streams)
            if (closeStdinOnExec) {
                streams.stdin.close()
            }
            return startedPid
        } catch (t: Throwable) {
            val spawned = process
            if (spawned != null) {
                // Guest/proot is running but local follow-up failed: do not orphan it.
                reapStartedProcess(spawned, t, startedPid)
            }
            if (startedPid > 0) {
                processesByPid.remove(startedPid)
                streamsByPid.remove(startedPid)?.close()
                readerThreadsByPid.remove(startedPid)
            }
            throw when (t) {
                is GuestExecException -> t.also { logger("ProotGuestLauncher: ${it.message}") }
                is IllegalArgumentException -> t
                is IOException -> GuestExecException(
                    errorCode = -1,
                    message = "failed to start proot binary=${prootBinary.absolutePath} command=$command " +
                        "rootfs=$rootfsPath: ${t.message}",
                    cause = t,
                ).also { logger("ProotGuestLauncher: ${it.message}") }

                else -> GuestExecException(
                    errorCode = -1,
                    message = "exec failed before/during proot start command=$command " +
                        "rootfs=$rootfsPath: ${t.javaClass.simpleName}: ${t.message}",
                    cause = t,
                ).also { logger("ProotGuestLauncher: ${it.message}") }
            }
        }
    }

    /**
     * Delivers [signal] to the proot pid (see class KDoc for why this signals
     * the tracer, and for the `--kill-on-exit` orphan guard).
     *
     * Order: `killGuestFn`/`NativeLoader.killGuest` (same-uid `kill(2)`),
     * then `Os.kill`, then — for a pid this launcher still tracks —
     * `Process.destroy()` (SIGTERM) / `destroyForcibly()` (SIGKILL) only;
     * [Process] has no arbitrary-signal API, so other signals return false
     * when both native signalers are unavailable.
     *
     * Returns true iff a signaler reported delivery (or a tracked process
     * was handed to `destroy*`). ESRCH (already exited) is a quiet false.
     * Never throws.
     */
    override fun kill(pid: Int, signal: Int): Boolean {
        if (pid <= 0 || signal !in 1..64) {
            logger("ProotGuestLauncher.kill: invalid pid=$pid signal=$signal")
            return false
        }
        when (tryNativeKill(pid, signal)) {
            true -> return true
            false -> Unit // native signaler answered (e.g. ESRCH): fall through to belt-and-braces
            null -> Unit // native signaler unavailable (no libarchloader): fall through
        }
        try {
            Os.kill(pid, signal)
            return true
        } catch (_: Throwable) {
            // Not permitted / no such process / Os.kill unavailable: try the Process handle.
        }
        val process = processesByPid[pid] ?: return false
        return when (signal) {
            SIGTERM -> {
                process.destroy()
                true
            }

            SIGKILL -> {
                process.destroyForcibly()
                true
            }

            else -> false // java.lang.Process cannot deliver other signals
        }
    }

    /**
     * Whether the proot pid still runs. `/proc/<pid>/stat` is authoritative
     * when present — state `Z`/`X` means dead-for-our-purposes — for the same
     * reason as in `NativeGuestLauncher`: a zombie still answers `kill(pid, 0)`
     * and would make `GuestSessionManager` escalate TERM->KILL and give up on
     * a process that already exited. Fallbacks when `/proc` is unavailable:
     * the tracked [Process.isAlive], then a `kill(pid, 0)` probe (0 or EPERM =
     * alive, ESRCH = gone).
     */
    override fun isAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val procEntry = File("/proc/$pid")
        if (procEntry.exists()) {
            val state = procState(pid)
            if (state != null) {
                return state != 'Z' && state != 'X' && state != 'x'
            }
            // Entry exists but stat unreadable/unparseable: fall through.
        } else if (File("/proc/self/stat").exists()) {
            return false // /proc mounted, no such pid: reaped or never existed.
        }
        processesByPid[pid]?.let { return it.isAlive }
        return when (tryNativeKill(pid, 0)) {
            true -> true
            false -> lastErrorQuietly() == ERRNO_EPERM // EPERM: exists, just not ours to signal
            null -> try {
                Os.kill(pid, 0)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    /**
     * Blocks until the proot process exits and returns the exit code
     * `Process.waitFor()` reports for it (proot propagates the tracee's
     * status; death by signal is expected as 128+signal under Android's
     * libcore — UNVERIFIED for the bundled build, check on device).
     * Reader threads are joined (bounded by [readerJoinTimeoutMs]) and the
     * pid's streams/process entry are removed before returning.
     *
     * @throws IllegalStateException if [pid] is unknown/already reaped, or
     *   the waiting thread is interrupted (interrupt flag restored; the
     *   process keeps running — kill it first, then retry, as the
     *   manager's stop-escalation does). Streams are kept in the interrupt
     *   case, cleaned up in the unknown-pid case there is nothing to clean.
     */
    override fun waitFor(pid: Int): Int {
        require(pid > 0) { "pid must be > 0, was $pid" }
        val process = processesByPid[pid]
            ?: throw IllegalStateException(
                "waitFor(pid=$pid): unknown pid (not started by this launcher or already reaped)"
            )
        val exitCode = try {
            process.waitFor()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException(
                "waitFor(pid=$pid) interrupted before reap; process still tracked — " +
                    "kill(pid, SIGTERM/SIGKILL) first, then retry waitFor",
                e,
            )
        }
        processesByPid.remove(pid)
        cleanupStreams(pid)
        return exitCode
    }

    /** Tears down pipe ends for [pid] (joining readers, bounded) and removes its entries. No-op if cleaned up. */
    fun closeStreams(pid: Int) {
        processesByPid.remove(pid)
        cleanupStreams(pid)
    }

    /** [closeStreams] for every live pid. Does not kill running guests. */
    fun closeAllStreams() {
        streamsByPid.keys.toList().forEach { closeStreams(it) }
        readerThreadsByPid.keys.toList().forEach { closeStreams(it) }
    }

    private fun cleanupStreams(pid: Int) {
        val threads = readerThreadsByPid.remove(pid).orEmpty()
        joinReaderThreads(pid, threads)
        streamsByPid.remove(pid)?.close()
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
                    "ProotGuestLauncher: reader thread ${thread.name} for pid=$pid still alive " +
                        "after ${readerJoinTimeoutMs}ms (a grandchild may hold the pipe open); proceeding"
                )
            }
        }
    }

    private fun startReaderThreads(pid: Int, streams: ProotStreams) {
        val threads = mutableListOf<Thread>()
        onStdout?.let { callback ->
            threads += readerThread(pid, "stdout", streams.stdout, callback) { streams.isClosed }
        }
        onStderr?.let { callback ->
            threads += readerThread(pid, "stderr", streams.stderr, callback) { streams.isClosed }
        }
        if (threads.isNotEmpty()) {
            readerThreadsByPid[pid] = threads.toList()
        }
    }

    private fun readerThread(
        pid: Int,
        streamName: String,
        stream: InputStream,
        callback: (pid: Int, chunk: ByteArray) -> Unit,
        isClosed: () -> Boolean,
    ): Thread {
        val thread = Thread(
            {
                val buffer = ByteArray(readerBufferSize)
                while (true) {
                    val n = try {
                        stream.read(buffer)
                    } catch (e: IOException) {
                        if (!isClosed()) {
                            logger("ProotGuestLauncher: $streamName reader for pid=$pid failed: ${e.message}")
                        }
                        break
                    }
                    if (n < 0) break // EOF: proot/guest (and any pipe heirs) closed the write end
                    if (n == 0) continue
                    val chunk = buffer.copyOf(n) // fresh copy: callback may retain it
                    try {
                        callback(pid, chunk)
                    } catch (t: Throwable) {
                        logger(
                            "ProotGuestLauncher: $streamName callback for pid=$pid threw " +
                                "${t.javaClass.simpleName}: ${t.message} (draining continues)"
                        )
                    }
                }
            },
            "archbox-proot-$pid-$streamName",
        )
        thread.isDaemon = true // a blocked read may never wake; never pin the app down
        thread.start()
        return thread
    }

    /**
     * Native signaler: `true` = delivered (rc 0), `false` = answered with an
     * error (ESRCH is the expected post-exit race and stays quiet), `null` =
     * unavailable/threw (e.g. `libarchloader.so` not shipped in a proot-only
     * build — `NativeLoader` class-init then fails on every access and is
     * caught here, never propagated).
     */
    private fun tryNativeKill(pid: Int, signal: Int): Boolean? {
        val rc = try {
            killGuestFn?.invoke(pid, signal) ?: NativeLoader.killGuest(pid.toLong(), signal)
        } catch (t: Throwable) {
            logger(
                "ProotGuestLauncher: killGuest(pid=$pid, sig=$signal) unavailable " +
                    "(${t.javaClass.simpleName}: ${t.message}); falling back to Os.kill/Process.destroy"
            )
            return null
        }
        if (rc == 0) return true
        if (killGuestFn == null) {
            val errno = lastErrorQuietly()
            if (errno != ERRNO_ESRCH && errno != -1) {
                logger("ProotGuestLauncher: killGuest(pid=$pid, sig=$signal) failed errno=$errno")
            }
        }
        return false
    }

    /**
     * Best-effort destroy+reap for a proot whose spawn succeeded but whose
     * local follow-up failed, so the failure path never orphans a tracer
     * (with `--kill-on-exit` the guest goes with it). Bounded: a survivor
     * is logged, not waited on forever.
     */
    private fun reapStartedProcess(process: Process, cause: Throwable, pid: Int) {
        try {
            process.destroyForcibly()
            val reaped = try {
                process.waitFor(ORPHAN_REAP_GRACE_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!reaped) {
                logger(
                    "ProotGuestLauncher: proot pid=$pid survived SIGKILL during cleanup after " +
                        "${cause.javaClass.simpleName}; pid may leak until process exit"
                )
            }
        } catch (t: Throwable) {
            logger(
                "ProotGuestLauncher: best-effort reap of pid=$pid after " +
                    "${cause.javaClass.simpleName} failed: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    private fun destroyQuietly(process: Process) {
        try {
            process.destroyForcibly()
        } catch (_: Throwable) {
            // Cleanup only.
        }
    }

    /**
     * Host pid of a freshly started [Process]. `java.lang.Process` has no
     * portable public pid accessor on Android (targetSdk>=28 hidden-API
     * rules additionally block reflective field access into `java.lang.*`),
     * so this tries, in order:
     * 1. a public `pid()` method via reflection (present on some runtimes);
     * 2. a `/proc` scan for the youngest direct child of this process whose
     *    exe symlink or cmdline[0] is the proot binary (the path expected
     *    to work on modern Android);
     * 3. a reflective `pid` field up the class hierarchy (desktop JDKs).
     * Returns null if all fail; the caller then destroys the process rather
     * than running a guest it cannot signal or reap by pid.
     */
    private fun pidOf(process: Process, prootBinaryPath: String): Int? {
        try {
            val method = process.javaClass.getMethod("pid")
            method.isAccessible = true // impl class may be package-private
            val value = method.invoke(process)
            (value as? Number)?.toInt()?.takeIf { it > 0 }?.let { return it }
        } catch (_: Throwable) {
            // No public pid(): expected on Android. Fall through to /proc.
        }
        findProotChildPid(prootBinaryPath)?.let { return it }
        var cls: Class<*>? = process.javaClass
        while (cls != null) {
            try {
                val field = cls.getDeclaredField("pid")
                field.isAccessible = true
                val value = field.getInt(process)
                if (value > 0) return value
            } catch (_: Throwable) {
                // Hidden-API blocked or no such field: try the superclass.
            }
            cls = cls.superclass
        }
        return null
    }

    /** Youngest (latest starttime) child of this process executing the proot binary, or null. */
    private fun findProotChildPid(prootBinaryPath: String): Int? {
        val selfPid = myPid() ?: return null
        var bestStarttime = Long.MIN_VALUE
        var bestPid: Int? = null
        val entries = try {
            File("/proc").listFiles()
        } catch (_: Exception) {
            null
        } ?: return null
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            // /proc/<pid>/stat: "<pid> (<comm>) <state> <ppid> ... <starttime> ..."
            // comm may contain spaces/parens: tokenise only after the LAST ')'.
            val stat = try {
                File(entry, "stat").readText()
            } catch (_: Exception) {
                continue // exited between listing and reading, or unreadable
            }
            val closeParen = stat.lastIndexOf(')')
            if (closeParen < 0) continue
            val tokens = stat.substring(closeParen + 1).trim().split(' ').filter { it.isNotEmpty() }
            // tokens[0]=state(field3), [1]=ppid(field4), ..., [19]=starttime(field22)
            if (tokens.size < 20) continue
            if (tokens[1].toIntOrNull() != selfPid) continue
            val starttime = tokens[19].toLongOrNull() ?: continue
            val exe = try {
                File(entry, "exe").canonicalPath.removeSuffix(" (deleted)")
            } catch (_: Exception) {
                ""
            }
            val cmdline0 = try {
                val bytes = File(entry, "cmdline").readBytes()
                val end = bytes.indexOfFirst { it == 0.toByte() }.let { if (it < 0) bytes.size else it }
                String(bytes, 0, end, Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
            val matches = exe == prootBinaryPath ||
                exe.endsWith("/$PROOT_FILE_NAME") ||
                cmdline0 == prootBinaryPath
            if (matches && starttime > bestStarttime) {
                bestStarttime = starttime
                bestPid = pid
            }
        }
        return bestPid
    }

    private fun myPid(): Int? {
        try {
            return Os.getpid()
        } catch (_: Throwable) {
            // Fall through to /proc/self/stat.
        }
        val stat = try {
            File("/proc/self/stat").readText()
        } catch (_: Exception) {
            return null
        }
        return stat.substringBefore(' ').toIntOrNull()
    }

    /** One-letter state from /proc/<pid>/stat, or null if unreadable/unparseable. */
    private fun procState(pid: Int): Char? {
        val text = try {
            File("/proc/$pid/stat").readText()
        } catch (_: Exception) {
            return null // IOException / SecurityException: caller falls back
        }
        // Format: "<pid> (<comm>) <state> ..." — comm may contain spaces and
        // parens, so the state is the char after the LAST ')' + following space.
        val closeParen = text.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= text.length) return null
        return text[closeParen + 2]
    }

    private fun lastErrorQuietly(): Int = try {
        if (killGuestFn != null) -1 else NativeLoader.lastError()
    } catch (_: Throwable) {
        -1
    }

    companion object {
        const val DEFAULT_READER_BUFFER_SIZE = 8 * 1024
        const val DEFAULT_READER_JOIN_TIMEOUT_MS = 2_000L

        /** `.so` name of the proot binary in `jniLibs` / `nativeLibraryDir`. */
        const val PROOT_FILE_NAME = "libproot.so"

        /** `.so` name of the proot loader helper next to the binary. */
        const val LOADER_FILE_NAME = "libproot-loader.so"

        /** Env var exported to proot with the loader path (UNVERIFIED support). */
        const val PROOT_LOADER_ENV = "PROOT_LOADER"

        private const val SIGTERM = 15
        private const val SIGKILL = 9
        private const val ERRNO_EPERM = 1
        private const val ERRNO_ESRCH = 3
        private const val ORPHAN_REAP_GRACE_MS = 500L
    }
}

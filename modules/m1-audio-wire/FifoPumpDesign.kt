package com.archbox.audio.wiring

import android.util.Log
import com.archbox.audio.AudioBridge
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * M7-2 design skeleton: pump raw s16le PCM from the host PulseAudio daemon's
 * `module-pipe-sink` FIFO into [AudioBridge.writePcm] (ring -> AAudio).
 *
 * This is a *skeleton*: the loop below is real-shaped and compiles against
 * the existing AudioBridge API, but TODO(M7-2) device validation is still
 * required (blocking-open behaviour, `RandomAccessFile("rw")` == `O_RDWR`
 * on libcore, partial-frame carry) before it is enabled. Do not start it in
 * production until README-INTEGRATION.md's FIFO-path unification is done.
 *
 * Fixed format (DESIGN.md, no resampler in M1/M7): s16le inter-leaved,
 * 48000 Hz, 2 channels -> frame (one stereo sample) = 2ch * 2 bytes = 4 B,
 * bytes/second = 48000 * 2ch * 2bytes = 192_000 B/s. Chunk = 10 ms = 1920 B.
 */
interface FifoPump : AutoCloseable {
    /** FIFO being read. */
    val fifoPath: File

    /** True while the reader coroutine is alive. */
    val isRunning: Boolean

    /** Launches the reader on [scope]/IO. Idempotent while running. */
    fun start(scope: CoroutineScope)

    /**
     * Stops the reader: closes the stream (which is what unblocks a thread
     * parked in `read()`) and cancels the job. Idempotent. Cancellation via
     * close is required — cancelling the coroutine alone cannot interrupt a
     * blocking FIFO `read()`.
     */
    fun stop()

    override fun close() = stop()
}

/**
 * TODO(M7-2) [FifoPump] over a file-backed FIFO. See class/file KDoc and
 * README-INTEGRATION.md.
 *
 * FIFO path convention (this module's spec): `<filesDir>/pulse/pcm.fifo`.
 *
 * ⚠ PATH MISMATCH TO UNIFY BEFORE ENABLING: the current
 * `AudioBridge.fifoPath` is `<filesDir>/pulse-out.fifo` (created by
 * `nativePrepareFifo` in `start()`, and the path in DESIGN.md's
 * `module-pipe-sink file=` line). [init] logs loudly when this pump's path
 * differs from `bridge.fifoPath`, and [forBridge] builds a pump on the
 * bridge path. Pick exactly one path (change AudioBridge or pass
 * `bridge.fifoPath` here + match the daemon config) — two FIFOs = silence.
 *
 * Blocking-open semantics (the reason for `O_RDWR`):
 * - `O_RDONLY` (`FileInputStream`): `open()` *blocks* until the PA daemon
 *   opens the write end (it may do so lazily), the reader sees EOF (`-1`)
 *   when the last writer closes (daemon restart) and must reopen.
 * - `O_RDWR` (used here via `RandomAccessFile(path, "rw")`): `open()` does
 *   not block and the reader is its own writer, so there is no EOF on
 *   writer close/restart; `read()` simply blocks until PCM arrives. Tradeoff:
 *   "PA daemon dead" is indistinguishable from "idle" — liveness must come
 *   from daemon management (M7-3), not from EOF.
 * Never open the FIFO on the main thread with either mode.
 */
class PulseFifoPump(
    private val bridge: AudioBridge,
    filesDir: File,
    override val fifoPath: File = File(filesDir, FIFO_RELATIVE_PATH),
    private val chunkBytes: Int = CHUNK_10MS_BYTES,
) : FifoPump {

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stream: RandomAccessFile? = null

    private val stateLock = Any()

    init {
        require(chunkBytes > 0 && chunkBytes % FRAME_BYTES == 0) {
            "chunkBytes must be a positive multiple of frame size $FRAME_BYTES, was $chunkBytes"
        }
        if (bridge.fifoPath.absolutePath != fifoPath.absolutePath) {
            Log.w(
                TAG,
                "FIFO path mismatch: pump=$fifoPath bridge=${bridge.fifoPath} — " +
                    "unify before enabling (see README-INTEGRATION.md); " +
                    "daemon module-pipe-sink must write to the pump's path",
            )
        }
    }

    override val isRunning: Boolean
        get() = running && job?.isActive == true

    override fun start(scope: CoroutineScope) {
        synchronized(stateLock) {
            if (running) return
            running = true
            job = scope.launch(Dispatchers.IO) { runLoop() }
        }
    }

    override fun stop() {
        val toCancel: Job?
        val toClose: RandomAccessFile?
        synchronized(stateLock) {
            running = false
            toCancel = job
            toClose = stream
            job = null
            stream = null
        }
        // Close first (unblocks read()), then cancel the coroutine.
        runCatching { toClose?.close() }
        toCancel?.cancel()
    }

    // TODO(M7-2): validate on device — open mode, short reads, EOF, partial
    // frames across chunks (carry-over buffer not yet implemented: a read
    // boundary mid-frame currently drops <4 trailing bytes, see below).
    private suspend fun runLoop() {
        try {
            if (!fifoPath.exists()) {
                // Do NOT createNewFile() here: a regular file silently
                // changes FIFO semantics. Existence is AudioBridge.start()'s
                // nativePrepareFifo job — for *its* path (see mismatch KDoc).
                // TODO(M7-2): if pump path is canonicalised to pulse/pcm.fifo,
                // create it via JNI mkfifo / android.system.Os.mkfifo first.
                Log.e(TAG, "FIFO does not exist: $fifoPath (TODO(M7-2): mkfifo/prepare, unifying path)")
                return
            }
            // TODO(M7-2): verify S_ISFIFO (Os.lstat) before open — "rw" would
            // happily create/open a regular file if the FIFO vanished.
            val raf = RandomAccessFile(fifoPath, "rw") // O_RDWR-equivalent; see KDoc
            stream = raf
            val buffer = ByteArray(chunkBytes)
            while (running) {
                currentCoroutineContext().ensureActive()
                val n = raf.read(buffer) // blocks until PCM or stream close
                if (n == -1) {
                    // EOF: unreachable in O_RDWR/self-writer mode; with an
                    // O_RDONLY variant this is daemon-closed -> reopen loop.
                    Log.w(TAG, "FIFO EOF on $fifoPath (running=$running); stopping pump")
                    break
                }
                if (n <= 0) continue
                val aligned = n - (n % FRAME_BYTES)
                if (aligned == 0) {
                    // TODO(M7-2): carry partial frame into next read instead
                    // of dropping; kept loud here so it is not silently lost.
                    Log.w(TAG, "partial frame dropped: $n byte(s) not frame-aligned ($FRAME_BYTES B/frame)")
                    continue
                }
                // Returns frames written; 0 when bridge not started (session
                // teardown raced the pump) — treated as drop, stop() follows.
                bridge.writePcm(if (aligned == n) buffer else buffer.copyOf(aligned))
            }
        } catch (e: CancellationException) {
            throw e // stop() also closes the stream; finally{} cleans up
        } catch (e: IOException) {
            // Expected when stop() closes the stream under a blocked read().
            if (running) Log.w(TAG, "FIFO read failed: ${e.message}")
        } catch (t: Throwable) {
            if (running) Log.e(TAG, "FIFO pump died: ${t.message}", t)
        } finally {
            runCatching { stream?.close() }
            stream = null
            running = false
        }
    }

    companion object {
        private const val TAG = "PulseFifoPump"

        /** Canonical FIFO location relative to filesDir (this module's spec). */
        const val FIFO_RELATIVE_PATH = "pulse/pcm.fifo"

        const val SAMPLE_RATE_HZ = 48000
        /** Stereo. */
        const val CHANNELS = 2
        /** s16le. */
        const val BYTES_PER_SAMPLE = 2

        /** One stereo frame: channels * bytesPerSample = 4 bytes. */
        const val FRAME_BYTES = CHANNELS * BYTES_PER_SAMPLE

        /** Bytes/second of s16le stereo PCM: 48000 * 2ch * 2bytes = 192000. */
        const val BYTES_PER_SECOND = SAMPLE_RATE_HZ * CHANNELS * BYTES_PER_SAMPLE

        /** 10 ms of PCM per read/write chunk. */
        const val CHUNK_10MS_BYTES = BYTES_PER_SECOND / 100

        /**
         * Pump bound to [AudioBridge.fifoPath] (`<filesDir>/pulse-out.fifo`)
         * instead of [FIFO_RELATIVE_PATH] — use until the two conventions
         * are unified in AudioBridge/DESIGN.md. The daemon's
         * `module-pipe-sink file=` must name whichever path is chosen.
         */
        fun forBridge(bridge: AudioBridge, filesDir: File): PulseFifoPump =
            PulseFifoPump(bridge = bridge, filesDir = filesDir, fifoPath = bridge.fifoPath)
    }
}

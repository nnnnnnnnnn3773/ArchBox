package com.archbox.terminal

/**
 * JNI bridge to `libarchpty.so` (see `native/pty.c` in this module).
 *
 * Loaded eagerly on first access; the host app must link the library through
 * CMake (`add_subdirectory(.../modules/terminal/native)`, see README-INTEGRATION.md)
 * and restrict the ABI to `aarch64-v8a` (or build the other ABIs the same way).
 *
 * All functions are thin syscall wrappers. Blocking rules:
 *  - [readMaster] blocks until data or EOF: reader thread only.
 *  - [waitPid] blocks until the child exits: waiter thread only.
 *  - [forkExecOnPty] blocks briefly until `exec` succeeds/fails in the child.
 */
object NativePty {

    init {
        System.loadLibrary("archpty")
    }

    /**
     * Opens a fresh PTY pair (`posix_openpt`/`grantpt`/`unlockpt`, default 24x80).
     *
     * @return `[masterFd: Int, slaveName: String]`, or null on failure.
     * The caller owns `masterFd` and must eventually pass it to [closeFd];
     * [TermSession] does this for you.
     */
    external fun createPty(): Array<Any>?

    /**
     * Forks and execs [argv] with its stdio attached to the slave named
     * [slaveName] (child: `setsid`, `TIOCSCTTY` ioctl, `dup2` to 0/1/2).
     *
     * @param masterFd parent master fd; closed in the child only (must be
     * closed there or EOF on the master would never arrive).
     * @param env `"KEY=value"` entries; empty = empty environment.
     * @param cwd working directory for the child; empty = inherit.
     * @return child pid (> 0) once exec succeeded, or -1 on any failure
     * (the child is already reaped in that case, no zombie is leaked).
     */
    external fun forkExecOnPty(
        masterFd: Int,
        slaveName: String,
        argv: Array<String>,
        env: Array<String>,
        cwd: String,
    ): Int

    /** Writes all of [bytes]; @return bytes written, or -1 on error. */
    external fun writeMaster(fd: Int, bytes: ByteArray): Int

    /**
     * Blocking read into [buffer].
     *
     * @return >0 bytes read; 0 = EOF (slave closed); -1 = error (on Linux a
     * PTY master read failing with EIO also means hangup/EOF, treat like 0);
     * -2 = interrupted, retry.
     */
    external fun readMaster(fd: Int, buffer: ByteArray): Int

    /**
     * Sets the PTY window size (`TIOCSWINSZ`); the kernel delivers SIGWINCH
     * to the foreground process group. @return 0 on success, -1 on error.
     */
    external fun setWinsize(fd: Int, rows: Int, cols: Int): Int

    /** @return `[rows, cols]` (`TIOCGWINSZ`), or null on error. */
    external fun getWinsize(fd: Int): IntArray?

    /** Closes [fd]. @return 0 on success, -1 on error. */
    external fun closeFd(fd: Int): Int

    /** `kill(2)` wrapper. @return 0 on success, -1 on error. */
    external fun kill(pid: Int, sig: Int): Int

    /**
     * Blocking `waitpid(2)` wrapper (waiter thread only).
     *
     * @return exit code if the child exited normally, `128 + signo` if it
     * was killed by a signal (shell convention), or -1 on error
     * (e.g. already reaped).
     */
    external fun waitPid(pid: Int): Int
}

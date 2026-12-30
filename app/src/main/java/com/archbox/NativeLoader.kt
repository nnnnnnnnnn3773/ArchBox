package com.archbox

/**
 * JNI bridge to libarchloader.so (modules/native-loader, integrated into
 * app/src/main/cpp/loader). Methods are registered from the native side in
 * JNI_OnLoad; the external declarations below must match loader.c kMethods[].
 */
object NativeLoader {
    init {
        System.loadLibrary("archloader")
    }

    /** Fork+exec guest program via its ld-linux. Returns guest pid or -1 (see [lastError]). */
    @JvmStatic
    external fun execGuest(
        rootfsPath: String,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
    ): Long

    @JvmStatic
    external fun killGuest(pid: Long, sig: Int): Int

    /** Returns decoded status (exit code 0..255 or 128+signal), or -1 on error. */
    @JvmStatic
    external fun waitGuest(pid: Long): Int

    @JvmStatic
    external fun lastError(): Int
}

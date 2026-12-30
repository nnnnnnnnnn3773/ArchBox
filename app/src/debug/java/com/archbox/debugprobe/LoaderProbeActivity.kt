package com.archbox.debugprobe

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.archbox.NativeLoader
import com.archbox.installer.RootfsInstaller
import com.archbox.session.GuestEnv
import com.archbox.terminal.NativePty
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only loader/PTY probe (staging file -- not wired into the app
 * build yet; see README.md in this directory for the integrator step).
 *
 * What it does, entirely off the main thread:
 *  1. Resolves the current rootfs exactly like the app does --
 *     RootfsInstaller(filesDir).currentRootfsDir(), i.e. the generation
 *     named by <filesDir>/archroot/current (a marker FILE holding the
 *     generation number; the rootfs itself is archroot/gen-<N>/).
 *     Missing/empty rootfs is NOT a failure: it logs SKIP_NO_ROOTFS
 *     (first install in the UI has simply not happened yet, M0) and
 *     still runs the PTY probe below.
 *  2. Loader probe: NativeLoader.execGuest(rootfs, "/bin/true", [],
 *     envPairs from GuestEnv.build() -- PATH=/usr/local/bin:/usr/bin:/bin
 *     etc. --, stdinFd=stdoutFd=stderrFd=-1). Per loader.h a negative
 *     fd means /dev/null, and execGuest execs the guest binary through
 *     <rootfs>/lib/ld-linux-aarch64.so.1, which is the ONLY supported
 *     way to run a glibc guest binary on the bionic host (adb shell /
 *     run-as direct exec cannot work; see guest-smoke.sh header).
 *     Then waitGuest() on a waiter thread with a 10 s watchdog: a stuck
 *     wait is SIGKILLed via killGuest instead of hanging the probe.
 *  3. PTY probe: NativePty.createPty() -> [masterFd:Int, slaveName:String]
 *     (same unpacking as TermSession), then NativePty.closeFd(masterFd).
 *
 * Every outcome is written to logcat under tag ARCHBOX_PROBE, one line
 * per result, e.g.:
 *   ARCHBOX_PROBE RESULT loader_true pid=1234 status=0 lastError=0
 *   ARCHBOX_PROBE RESULT pty_create masterFd=7 slave=/dev/pts/0 closeRc=0
 *   ARCHBOX_PROBE OVERALL PASS
 * then the activity finishes itself. Read it with:
 *   adb logcat -d -s ARCHBOX_PROBE:V
 *
 * Launch (after adding manifest-snippet.xml's entry to the manifest):
 *   adb shell am start -n com.archbox.app/com.archbox.debugprobe.LoaderProbeActivity
 *
 * Dependencies: only classes already in the integrated app module
 * (NativeLoader, NativePty, RootfsInstaller, GuestEnv) plus the plain
 * Android SDK -- deliberately no coroutines/Compose, so this file
 * compiles in a src/debug source set as-is. It touches no UI and
 * loads no library at class-init time (NativeLoader/NativePty are
 * first touched on the worker thread, inside try/catch, so a missing
 * native lib degrades to a FAIL log line instead of a crash loop).
 */
class LoaderProbeActivity : Activity() {

    private val started = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!started.compareAndSet(false, true)) return
        // All JNI work (execGuest may fork, waitGuest blocks) stays off
        // the main thread; the probe is quick but must never ANR.
        Thread({ runProbe() }, "archbox-loader-probe").start()
    }

    private fun runProbe() {
        var loaderOk = false
        var loaderSkipped = false
        var ptyOk = false
        try {
            loaderSkipped = probeLoader { loaderOk = it }
        } catch (t: Throwable) {
            log("FAIL loader_probe uncaught ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            ptyOk = probePty()
        } catch (t: Throwable) {
            log("FAIL pty_probe uncaught ${t.javaClass.simpleName}: ${t.message}")
        }
        val overall = when {
            loaderOk && ptyOk -> "PASS"
            loaderSkipped && !ptyOk -> "FAIL" // rootfs skipped AND pty broken: still a failure to look at
            loaderSkipped -> "SKIP_NO_ROOTFS" // loader not applicable yet; PTY result line above carries its own verdict
            else -> "FAIL"
        }
        log("OVERALL $overall loaderOk=$loaderOk loaderSkipped=$loaderSkipped ptyOk=$ptyOk")
        runOnUiThread { finish() }
    }

    /** @return true when there is no rootfs to probe (SKIP_NO_ROOTFS logged). */
    private fun probeLoader(onResult: (Boolean) -> Unit): Boolean {
        val rootfs: File? = try {
            RootfsInstaller(filesDir).currentRootfsDir()
        } catch (t: Throwable) {
            log("FAIL rootfs_resolve ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (rootfs == null || !rootfs.isDirectory) {
            log("SKIP_NO_ROOTFS rootfs=${rootfs?.absolutePath} (complete first install in the UI first -- CHECKLIST M0)")
            onResult(false)
            return true
        }
        val trueBin = File(rootfs, "bin/true")
        if (!trueBin.exists()) {
            log("FAIL loader_true guest binary missing: ${trueBin.absolutePath} (incomplete rootfs?)")
            onResult(false)
            return false
        }

        val envPairs = (GuestEnv(rootfs, File(filesDir, ".wayland-rt"))
            .build()
            .entries
            .map { "${it.key}=${it.value}" } +
            // Diagnostic SIGSYS handler shim (glibc-linked, pushed into the
            // rootfs): logs trapped syscall numbers to guest stderr.
            // Host-absolute: ld.so resolves LD_PRELOAD on the host fs (the
            // loader only prefixes the main program path, not preloads).
            "LD_PRELOAD=" + File(rootfs, "usr/local/lib/archbox-probe-shim.so").absolutePath)
            .toTypedArray()

        // Guest stdout/stderr -> file, so shim TRAP lines are captured.
        val guestLog = File(File(filesDir, "debugprobe").apply { mkdirs() }, "guest-stderr.txt")
        val guestLogFd = try {
            android.os.ParcelFileDescriptor.open(
                guestLog,
                android.os.ParcelFileDescriptor.MODE_WRITE_ONLY or
                    android.os.ParcelFileDescriptor.MODE_CREATE or
                    android.os.ParcelFileDescriptor.MODE_TRUNCATE,
            ).fd
        } catch (t: Throwable) {
            log("WARN guest-log open failed ${t.javaClass.simpleName}: ${t.message}")
            -1
        }

        val pid: Long = try {
            NativeLoader.execGuest(
                rootfsPath = rootfs.absolutePath,
                programAbsPathInGuest = "/bin/true",
                args = emptyArray(),
                envPairs = envPairs,
                stdinFd = -1,   // loader.h: fd < 0 means /dev/null
                stdoutFd = guestLogFd,
                stderrFd = guestLogFd,
            )
        } catch (t: Throwable) {
            // UnsatisfiedLinkError lands here if libarchloader is absent.
            log("FAIL loader_true execGuest ${t.javaClass.simpleName}: ${t.message}")
            onResult(false)
            return false
        }
        if (pid <= 0L) {
            log("FAIL loader_true execGuest pid=$pid lastError=${safeLastError()} (guest never started)")
            onResult(false)
            return false
        }

        val status = AtomicInteger(Int.MIN_VALUE)
        val waiterError = AtomicReference<Throwable?>(null)
        val waiter = Thread({
            try {
                status.set(NativeLoader.waitGuest(pid))
            } catch (t: Throwable) {
                waiterError.set(t)
            }
        }, "archbox-loader-probe-waiter").apply { isDaemon = true; start() }

        waiter.join(WAIT_TIMEOUT_MS)
        val timedOut = waiter.isAlive
        if (timedOut) {
            log("WARN loader_true waitGuest still blocked after ${WAIT_TIMEOUT_MS}ms; SIGKILL pid=$pid")
            try {
                NativeLoader.killGuest(pid, SIGKILL)
            } catch (t: Throwable) {
                log("FAIL loader_true killGuest ${t.javaClass.simpleName}: ${t.message}")
            }
            waiter.join(KILL_GRACE_MS)
        }

        val err = waiterError.get()
        val finalStatus = status.get()
        val ok = !timedOut && err == null && finalStatus == 0
        val suffix = if (ok) "" else " (expected status=0 for /bin/true)"
        log(
            "RESULT loader_true pid=$pid status=$finalStatus timedOut=$timedOut " +
                "waitError=${err?.javaClass?.simpleName ?: "none"} lastError=${safeLastError()}$suffix"
        )
        onResult(ok)
        return false
    }

    private fun probePty(): Boolean {
        val parts: Array<Any>? = try {
            NativePty.createPty()
        } catch (t: Throwable) {
            // UnsatisfiedLinkError lands here if libarchpty is absent.
            log("FAIL pty_create ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        if (parts == null || parts.size < 2) {
            log("FAIL pty_create returned ${parts?.toList()} (expected [masterFd:Int, slaveName:String])")
            return false
        }
        val masterFd = parts[0] as? Int
        val slaveName = parts[1] as? String
        if (masterFd == null || slaveName == null) {
            log("FAIL pty_create unexpected element types: ${parts.toList()}")
            return false
        }
        val closeRc = try {
            NativePty.closeFd(masterFd)
        } catch (t: Throwable) {
            log("FAIL pty_create masterFd=$masterFd slave=$slaveName closeFd ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        // createPty succeeding and closeFd returning 0 is the whole probe:
        // it proves posix_openpt/grantpt/unlockpt + close work on-device.
        log("RESULT pty_create masterFd=$masterFd slave=$slaveName closeRc=$closeRc")
        return closeRc == 0
    }

    private fun safeLastError(): Int = try {
        NativeLoader.lastError()
    } catch (t: Throwable) {
        -1
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        // OEM logcat buffers (vivo) can drop app lines; the result file is the
        // reliable evidence channel for `run-as ... cat files/probe-result.txt`.
        try {
            val dir = File(filesDir, "debugprobe").apply { mkdirs() }
            File(dir, "probe-result.txt").appendText(message + "\n")
        } catch (t: Throwable) {
            Log.i(TAG, "result-file write failed: ${t.message}")
        }
    }

    private companion object {
        const val TAG = "ARCHBOX_PROBE"
        const val WAIT_TIMEOUT_MS = 10_000L
        const val KILL_GRACE_MS = 2_000L
        const val SIGKILL = 9
    }
}

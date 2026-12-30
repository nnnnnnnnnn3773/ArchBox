package com.archbox.debugprobe

import android.app.Activity
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.archbox.ManualLoader
import com.archbox.installer.RootfsInstaller
import com.archbox.session.GuestEnv
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only MANUAL-MAP loader probe (staging file -- not wired into the
 * app build yet; see README-RUNBOOK.md in this directory for the
 * integrator step and the ManualLoader JNI contract).
 *
 * This is the manual-map counterpart of the integrated
 * LoaderProbeActivity (app/src/debug/.../debugprobe/LoaderProbeActivity.kt,
 * which probes NativeLoader.execGuest through the guest ld-linux). Where
 * execGuest dies with SIGSYS (decoded status 159 = 128+31) because the
 * seccomp filter survives execve but its SIGSYS handler does not, so
 * ld.so's early getuid() traps handler-less (see trap.c, 2026-12-30
 * note), this probe instead drives ManualLoader.execMapped -- the
 * NixBox-style manual ELF map that never execve()s the guest binary.
 *
 * Steps, all on a background ("archbox-probe2") thread, never the main
 * thread (execMapped may fork, waitGuest blocks):
 *  0. Rootfs resolve exactly like the app/probe1:
 *     RootfsInstaller(filesDir).currentRootfsDir(). Missing/empty rootfs
 *     logs SKIP_NO_ROOTFS (first install in the UI has not happened yet)
 *     and no guest step runs.
 *  1. manual_true: ManualLoader.execMapped(rootfs, "/bin/true", [],
 *     envPairs, stdinFd=-1, stdoutFd/stderrFd=<guest-true.txt fd>,
 *     fakeUid=0, fakeGid=0), then waitGuest under a 15 s watchdog.
 *  2. manual_bash: ManualLoader.execMapped(rootfs, "/usr/bin/bash",
 *     ["-c", "echo ARCHBOX_HELLO; id; uname -a; ls /etc | head -3"],
 *     envPairs, stdinFd=-1, stdoutFd/stderrFd=<guest-stdout.txt fd>,
 *     fakeUid=0, fakeGid=0), waitGuest under a 15 s watchdog, then the
 *     guest output (first 2000 chars) is appended to the result file.
 *     PASS needs status=0 AND "ARCHBOX_HELLO" present AND "uid=0" in the
 *     output (i.e. the fake root credentials actually took effect).
 *  3. pty_manual: SKIP by design (PTY-over-manual-map is covered
 *     separately). This probe never calls a pty variant; it only logs
 *     whether the finalized ManualLoader exposes any *pty* method name,
 *     so the integrator can see what there is to wire up later.
 *
 * envPairs come from GuestEnv(rootfs, <.wayland-rt>).build() -- the same
 * builder the integrated probe uses. Deliberate difference from probe1:
 * NO LD_PRELOAD probe shim is added. Probe1 sets it because the ld.so
 * path honours it; a manual mapper bypasses ld.so, so preload semantics
 * are loader-specific and must not be assumed here (see README contract).
 *
 * Every outcome is written to logcat under tag ARCHBOX_PROBE2 (one line
 * per result) AND appended to files/debugprobe/probe-result.txt (the
 * reliable evidence channel when OEM logcat drops app lines):
 *   RESULT manual_true pid=.. status=0 timedOut=false .. fakeUid=0 fakeGid=0
 *   RESULT manual_bash pid=.. status=0 .. fakeUid=0 fakeGid=0 hello=true uid0=true
 *   SKIP pty_manual ..
 *   OVERALL PASS trueOk=true bashOk=true ptyManual=SKIP
 * Guest stdout/stderr for step 2 also lands, raw, in
 * files/debugprobe/guest-stdout.txt (stdout and stderr share one fd,
 * exactly like probe1's guest-stderr.txt pattern).
 *
 * Launch (after merging manifest-snippet.xml into the debug manifest):
 *   adb shell am start -n com.archbox.app/com.archbox.debugprobe.LoaderProbeManualActivity
 *
 * Dependencies: RootfsInstaller + GuestEnv (already in the app) and
 * ManualLoader (com.archbox -- the m3-manualmap JNI bridge; the stub in
 * this staging directory, ManualLoader.kt, is the CONTRACT the main
 * session finalizes -- reconcile before copying, see README-RUNBOOK.md).
 * Plain Android SDK only: no coroutines/Compose, so this compiles in a
 * src/debug source set as-is. ManualLoader is first touched on the
 * worker thread inside try/catch, so a missing native lib degrades to
 * FAIL lines instead of a crash.
 */
class LoaderProbeManualActivity : Activity() {

    private val started = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!started.compareAndSet(false, true)) return
        // All JNI work (execMapped may fork, waitGuest blocks up to the
        // watchdog) stays off the main thread; the probe must never ANR.
        Thread({ runProbe() }, "archbox-probe2").start()
    }

    private fun runProbe() {
        var trueOk = false
        var bashOk = false
        try {
            val rootfs = resolveRootfsOrNull()
            if (rootfs == null) {
                log("SKIP_NO_ROOTFS rootfs=null (complete first install in the UI first -- CHECKLIST M0)")
                probePtyManual()
                log("OVERALL SKIP_NO_ROOTFS trueOk=false bashOk=false ptyManual=SKIP")
                finishOnUiThread()
                return
            }
            val envPairs = buildEnvPairs(rootfs)
            try {
                trueOk = probeTrue(rootfs, envPairs)
            } catch (t: Throwable) {
                log("FAIL manual_true uncaught ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                bashOk = probeBash(rootfs, envPairs)
            } catch (t: Throwable) {
                log("FAIL manual_bash uncaught ${t.javaClass.simpleName}: ${t.message}")
            }
            probePtyManual()
            val overall = if (trueOk && bashOk) "PASS" else "FAIL"
            log("OVERALL $overall trueOk=$trueOk bashOk=$bashOk ptyManual=SKIP")
        } catch (t: Throwable) {
            log("FAIL probe2 uncaught ${t.javaClass.simpleName}: ${t.message}")
            log("OVERALL FAIL trueOk=$trueOk bashOk=$bashOk ptyManual=SKIP")
        }
        finishOnUiThread()
    }

    /** @return current rootfs dir, or null (already logged as FAIL) on error. */
    private fun resolveRootfsOrNull(): File? {
        val rootfs = try {
            RootfsInstaller(filesDir).currentRootfsDir()
        } catch (t: Throwable) {
            log("FAIL rootfs_resolve ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        // currentRootfsDir() returns null when `archroot/current` names no
        // generation; a non-directory means an incomplete/corrupt install.
        // Both are the no-rootfs-yet case, not a probe failure.
        return if (rootfs != null && rootfs.isDirectory) rootfs else null
    }

    private fun buildEnvPairs(rootfs: File): Array<String> =
        GuestEnv(rootfs, File(filesDir, ".wayland-rt"))
            .build()
            .entries
            .map { "${it.key}=${it.value}" }
            .toTypedArray() + arrayOf("ARCHBOX_TRAP_LOG_FD=2")

    /** Step 1: manual-map /bin/true must exit 0 under fake root creds. */
    private fun probeTrue(rootfs: File, envPairs: Array<String>): Boolean {
        // `bin/true` follows the Arch /bin -> usr/bin symlink; exists()
        // on the host path is the right pre-flight (same trick as probe1).
        val trueBin = File(rootfs, "bin/true")
        if (!trueBin.exists()) {
            log("FAIL manual_true guest binary missing: ${trueBin.absolutePath} (incomplete rootfs?)")
            return false
        }
        val outFile = File(probeDir(), "guest-true.txt")
        val run = runMapped(
            label = "manual_true",
            rootfs = rootfs,
            programAbsPathInGuest = "/bin/true",
            args = emptyArray(),
            envPairs = envPairs,
            outFile = outFile,
        ) ?: return false
        val ok = !run.timedOut && run.waitError == null && run.status == 0
        val suffix = if (ok) "" else
            " (expected status=0 for /bin/true; status=159 means SIGSYS trap death -- see README-RUNBOOK.md)"
        log(
            "RESULT manual_true pid=${run.pid} status=${run.status} timedOut=${run.timedOut} " +
                "waitError=${run.waitError ?: "none"} lastError=${safeLastError()} " +
                "fakeUid=$FAKE_UID fakeGid=$FAKE_GID$suffix"
        )
        if (!ok) {
            // Diagnostics only on failure: /bin/true is silent on success,
            // so its mapped output matters exactly when it did not pass.
            appendGuestOutput("manual_true", readGuestOutput(outFile))
        }
        return ok
    }

    /** Step 2: manual-map bash -c greeting; PASS = status 0 + hello + uid=0. */
    private fun probeBash(rootfs: File, envPairs: Array<String>): Boolean {
        val bashBin = File(rootfs, "usr/bin/bash")
        if (!bashBin.exists()) {
            log("FAIL manual_bash guest binary missing: ${bashBin.absolutePath} (incomplete rootfs?)")
            return false
        }
        // Guest stdout AND stderr -> one file via a single ParcelFileDescriptor
        // fd passed twice (integrated-probe pattern): the manual loader dup()s
        // it onto both streams, so host-side ordering is preserved and any
        // loader/trap diagnostics on stderr land in the same evidence file.
        val outFile = File(probeDir(), "guest-stdout.txt")
        val run = runMapped(
            label = "manual_bash",
            rootfs = rootfs,
            programAbsPathInGuest = "/usr/bin/bash",
            args = arrayOf("-c", BASH_CMD),
            envPairs = envPairs,
            outFile = outFile,
        ) ?: return false

        val guestText = readGuestOutput(outFile)
        // Spec: append the guest stdout tail (first 2000 chars) to the result
        // file -- always for this step, pass or fail, since the output itself
        // (ARCHBOX_HELLO / uid= / uname) is half the evidence.
        appendGuestOutput("manual_bash", guestText)

        val hello = guestText.contains("ARCHBOX_HELLO")
        val uid0 = guestText.contains("uid=0")
        val ok = !run.timedOut && run.waitError == null && run.status == 0 && hello && uid0
        val suffix = if (ok) "" else
            " (expected status=0 + ARCHBOX_HELLO + uid=0 under fakeUid=0; status=159 = SIGSYS -- see README-RUNBOOK.md)"
        log(
            "RESULT manual_bash pid=${run.pid} status=${run.status} timedOut=${run.timedOut} " +
                "waitError=${run.waitError ?: "none"} lastError=${safeLastError()} " +
                "fakeUid=$FAKE_UID fakeGid=$FAKE_GID hello=$hello uid0=$uid0 " +
                "guestOutChars=${guestText.length}$suffix"
        )
        return ok
    }

    /**
     * Step 3 (PTY over manual-map): intentionally NOT executed -- covered
     * separately. Logs SKIP either way; if the finalized ManualLoader
     * exposes a pty variant, its method name(s) are listed so the
     * integrator knows what signature to wire in later. Reflection is
     * used for detection only -- calling an unfinalized signature from
     * here would be guessing, and a guessed call is worse than a SKIP.
     */
    private fun probePtyManual() {
        // PTY-MANUAL-STEP: do not call any pty variant from this probe
        // until the m3-manualmap signature is finalized and reviewed.
        val ptyMethods = try {
            ManualLoader::class.java.methods
                .map { it.name }
                .filter { it.contains("pty", ignoreCase = true) }
                .distinct()
        } catch (t: Throwable) {
            emptyList()
        }
        if (ptyMethods.isEmpty()) {
            log(
                "SKIP pty_manual ManualLoader exposes no pty variant in the " +
                    "contract assumed here (covered separately; see README-RUNBOOK.md contract section)"
            )
        } else {
            log(
                "SKIP pty_manual pty variant(s) present on ManualLoader: " +
                    "${ptyMethods.joinToString(",")} -- NOT called by this probe (covered separately)"
            )
        }
    }

    private data class MappedRun(
        val pid: Long,
        val status: Int,
        val timedOut: Boolean,
        val waitError: String?,
    )

    /**
     * One execMapped + waitGuest cycle with a watchdog.
     *
     * @return the run result, or null when the guest never started
     *         (FAIL line already logged). Never throws for JNI failures.
     */
    private fun runMapped(
        label: String,
        rootfs: File,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        outFile: File?,
    ): MappedRun? {
        val pfd: ParcelFileDescriptor? = if (outFile == null) null else openGuestOut(label, outFile)
        val outFd = pfd?.fd ?: -1 // fd < 0 means /dev/null (loader.h convention)

        val pid: Long = try {
            ManualLoader.execMapped(
                rootfsPath = rootfs.absolutePath,
                programAbsPathInGuest = programAbsPathInGuest,
                args = args,
                envPairs = envPairs,
                stdinFd = -1,
                stdoutFd = outFd,
                stderrFd = outFd,
                fakeUid = FAKE_UID,
                fakeGid = FAKE_GID,
            )
        } catch (t: Throwable) {
            // UnsatisfiedLinkError lands here if the ManualLoader native
            // lib is absent/mismatched -- FAIL evidence, not a crash.
            log("FAIL $label execMapped ${t.javaClass.simpleName}: ${t.message}")
            closeQuietly(pfd)
            return null
        }
        if (pid <= 0L) {
            log("FAIL $label execMapped pid=$pid lastError=${safeLastError()} (guest never started)")
            closeQuietly(pfd)
            return null
        }

        // waitGuest blocks: run it on a daemon waiter thread so the 15 s
        // watchdog can SIGKILL a wedged guest instead of hanging the probe
        // (same pattern as the integrated probe's 10 s watchdog).
        val status = AtomicInteger(Int.MIN_VALUE)
        val waiterError = AtomicReference<Throwable?>(null)
        val waiter = Thread({
            try {
                status.set(ManualLoader.waitGuest(pid))
            } catch (t: Throwable) {
                waiterError.set(t)
            }
        }, "archbox-probe2-waiter").apply { isDaemon = true; start() }

        waiter.join(WATCHDOG_MS)
        val timedOut = waiter.isAlive
        if (timedOut) {
            log("WARN $label waitGuest still blocked after ${WATCHDOG_MS}ms; SIGKILL pid=$pid")
            try {
                ManualLoader.killGuest(pid, SIGKILL)
            } catch (t: Throwable) {
                log("FAIL $label killGuest ${t.javaClass.simpleName}: ${t.message}")
            }
            waiter.join(KILL_GRACE_MS)
        }
        // The guest holds its own dup() of outFd; closing our copy now is
        // safe (fds are dup'd, never consumed -- loader.h) and lets the
        // file be read below without a lingering writer handle.
        closeQuietly(pfd)

        val err = waiterError.get()
        return MappedRun(
            pid = pid,
            status = status.get(),
            timedOut = timedOut,
            waitError = err?.javaClass?.simpleName,
        )
    }

    /** Opens [file] truncated for guest stdout/stderr; null (+WARN) on failure. */
    private fun openGuestOut(label: String, file: File): ParcelFileDescriptor? =
        try {
            ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )
        } catch (t: Throwable) {
            // Degrades to fd=-1 (/dev/null): the step will FAIL on missing
            // evidence rather than crash -- and the WARN says why.
            log("WARN $label guest-output open failed ${t.javaClass.simpleName}: ${t.message}")
            null
        }

    private fun closeQuietly(pfd: ParcelFileDescriptor?) {
        try {
            pfd?.close()
        } catch (t: Throwable) {
            // Best-effort only; a close failure changes no verdict.
        }
    }

    private fun readGuestOutput(file: File): String = try {
        if (!file.exists()) {
            log("WARN guest output missing: ${file.absolutePath}")
            ""
        } else {
            file.readText()
        }
    } catch (t: Throwable) {
        log("WARN guest output read failed ${t.javaClass.simpleName}: ${t.message}")
        ""
    }

    /** Appends the first [GUEST_TAIL_CHARS] chars of guest output, line by line. */
    private fun appendGuestOutput(label: String, text: String) {
        if (text.isEmpty()) {
            log("GUEST_STDOUT <empty> $label")
            return
        }
        val shown = text.take(GUEST_TAIL_CHARS)
        log("GUEST_STDOUT_BEGIN $label chars=${text.length} shown=${shown.length}")
        shown.lineSequence().forEach { line -> log("GUEST_STDOUT $line") }
        log("GUEST_STDOUT_END $label")
    }

    private fun safeLastError(): Int = try {
        ManualLoader.lastError()
    } catch (t: Throwable) {
        -1
    }

    private fun probeDir(): File = File(filesDir, "debugprobe").apply { mkdirs() }

    private fun finishOnUiThread() {
        runOnUiThread { finish() }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        // OEM logcat buffers (vivo) can drop app lines; the result file is
        // the reliable evidence channel for `run-as ... cat
        // files/debugprobe/probe-result.txt` (same file probe1 appends to,
        // so one cat shows both probes' runs in order).
        try {
            File(probeDir(), "probe-result.txt").appendText(message + "\n")
        } catch (t: Throwable) {
            Log.i(TAG, "result-file write failed: ${t.message}")
        }
    }

    private companion object {
        const val TAG = "ARCHBOX_PROBE2"
        const val WATCHDOG_MS = 15_000L
        const val KILL_GRACE_MS = 2_000L
        const val SIGKILL = 9
        const val FAKE_UID = 0
        const val FAKE_GID = 0
        const val GUEST_TAIL_CHARS = 2_000
        const val BASH_CMD =
            "echo ARCHBOX_HELLO; trap '' SYS; echo trap_sys_ign_done; " +
                "trap - SYS; echo trap_sys_reset_done; echo SUBTEST; " +
                "(echo SUBSHELL_OK); " +
                "while IFS= read -r l; do case \"\$l\" in SigCgt*|SigBlk*) " +
                "echo \"MAIN \$l\";; esac; done < /proc/self/status; " +
                "(while IFS= read -r l; do case \"\$l\" in SigCgt*|SigBlk*) " +
                "echo \"SUB \$l\";; esac; done < /proc/self/status; " +
                "echo SUB_DONE; exec /usr/bin/true; echo NEVER); " +
                "echo sub_exec_rc=\$?; " +
                "test -e /usr/bin/id && echo ID_EXISTS || echo ID_MISSING; " +
                "test -e /lib/ld-linux-aarch64.so.1 && echo LD_EXISTS || echo LD_MISSING; " +
                "echo USRBIN=/usr/bin/*; echo ROOTGLOB=/*; " +
                "/usr/bin/id; echo abs_id_rc=\$?; /usr/bin/uname -a; " +
                "id; uname -a; pwd; ls / | head -5; " +
                "cat /etc/os-release | head -3; env | sort | head -5; " +
                "(exec /usr/bin/true); echo exec_true_rc=\$?; echo sweep_done; " +
                "exec /usr/bin/id; echo NEVER2"
    }
}

package com.archbox.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

/**
 * Table-driven tests for the pure path-prefix rewrite rules.
 *
 * The implementation under test is [ReferencePathRewrite], a pure Kotlin
 * reference kept in this test source set. Production native shim code (the
 * LD_PRELOAD path translator) MUST match these semantics exactly:
 * rewritten prefixes, exemptions, segment boundaries, and the deliberate
 * lack of `.`/`..`/duplicate-slash normalisation (pure prefix substitution).
 */
class PathRewriteTest {

    private data class RewriteCase(val description: String, val input: String, val expected: String) {
        override fun toString(): String = description
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rewriteCases")
    fun rewriteMatchesReferenceTable(case: RewriteCase) {
        assertEquals(
            case.expected,
            ReferencePathRewrite.rewrite(case.input, ROOT),
            "rewrite(\"${case.input}\")",
        )
    }

    /** Rewriting an already-rewritten (or exempt) path must be a no-op. */
    @Test
    fun rewriteIsIdempotent() {
        for (case in caseList()) {
            val once = ReferencePathRewrite.rewrite(case.input, ROOT)
            assertEquals(once, ReferencePathRewrite.rewrite(once, ROOT), "not idempotent for: ${case.description}")
            assertEquals(case.expected, once, "table drift for: ${case.description}")
        }
    }

    /** Every rewritten result must land strictly under ARCHBOX_ROOT. */
    @Test
    fun rewrittenResultsAreUnderRoot() {
        val rewrittenInputs = listOf(
            "/etc", "/etc/passwd", "/usr/bin/bash", "/var/log/pacman.log",
            "/home/archbox", "/tmp", "/tmp/x", "/etc/",
        )
        for (input in rewrittenInputs) {
            val out = ReferencePathRewrite.rewrite(input, ROOT)
            assertTrue(out == ROOT || out.startsWith("$ROOT/"), "rewrite($input) = $out escapes root")
        }
    }

    /** ARCHBOX_ROOT precondition: absolute, length > 1, no trailing slash. */
    @Test
    fun rejectsInvalidArchboxRoot() {
        assertThrows(IllegalArgumentException::class.java) {
            ReferencePathRewrite.rewrite("/etc/passwd", "relative/rootfs")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReferencePathRewrite.rewrite("/etc/passwd", "$ROOT/")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReferencePathRewrite.rewrite("/etc/passwd", "/")
        }
    }

    companion object {
        private const val ROOT: String = ReferenceFixtures.ARCHBOX_ROOT
        private const val RT: String = ReferenceFixtures.WAYLAND_RUNTIME_DIR

        @JvmStatic
        fun rewriteCases(): Stream<Arguments> = caseList().map { Arguments.of(it) }.stream()

        // One case per line: description, input, expected.
        // Expected values use the ROOT/RT fixtures so the table stays readable.
        private fun caseList(): List<RewriteCase> = listOf(
            // --- rewritten prefixes: exact prefix and children ---
            RewriteCase("exact /etc rewritten", "/etc", "$ROOT/etc"),
            RewriteCase("/etc child rewritten", "/etc/passwd", "$ROOT/etc/passwd"),
            RewriteCase("/etc/pacman.conf rewritten", "/etc/pacman.conf", "$ROOT/etc/pacman.conf"),
            RewriteCase("/etc trailing slash rewritten", "/etc/", "$ROOT/etc/"),
            RewriteCase("exact /usr rewritten", "/usr", "$ROOT/usr"),
            RewriteCase("/usr/bin/bash rewritten", "/usr/bin/bash", "$ROOT/usr/bin/bash"),
            RewriteCase("/usr/local shim lib rewritten", "/usr/local/lib/libarchbox-shim.so", "$ROOT/usr/local/lib/libarchbox-shim.so"),
            RewriteCase("exact /var rewritten", "/var", "$ROOT/var"),
            RewriteCase("/var/log child rewritten", "/var/log/pacman.log", "$ROOT/var/log/pacman.log"),
            RewriteCase("exact /home rewritten", "/home", "$ROOT/home"),
            RewriteCase("/home/archbox rewritten", "/home/archbox", "$ROOT/home/archbox"),
            RewriteCase("exact /tmp rewritten", "/tmp", "$ROOT/tmp"),
            RewriteCase("/tmp child rewritten", "/tmp/foo", "$ROOT/tmp/foo"),
            // --- host devices: untouched ---
            RewriteCase("/dev/null untouched", "/dev/null", "/dev/null"),
            RewriteCase("/dev/zero untouched", "/dev/zero", "/dev/zero"),
            RewriteCase("/dev/urandom untouched", "/dev/urandom", "/dev/urandom"),
            RewriteCase("/dev/null trailing slash untouched", "/dev/null/", "/dev/null/"),
            RewriteCase("other /dev path untouched", "/dev/ptmx", "/dev/ptmx"),
            // --- .wayland-rt socket path: exempt wherever the segment appears ---
            RewriteCase(".wayland-rt dir untouched", "/.wayland-rt", "/.wayland-rt"),
            RewriteCase(".wayland-rt socket untouched", "/.wayland-rt/wayland-0", "/.wayland-rt/wayland-0"),
            RewriteCase(".wayland-rt under /tmp exempt (wins over rewrite)", "/tmp/.wayland-rt/wayland-0", "/tmp/.wayland-rt/wayland-0"),
            RewriteCase("host runtime dir untouched", RT, RT),
            RewriteCase("host wayland socket path untouched", "$RT/wayland-0", "$RT/wayland-0"),
            RewriteCase(".wayland-rtfoo under /tmp NOT exempt, rewritten", "/tmp/.wayland-rtfoo/wayland-0", "$ROOT/tmp/.wayland-rtfoo/wayland-0"),
            // --- rootfs-internal paths: untouched, never double-prefixed ---
            RewriteCase("ARCHBOX_ROOT itself untouched", ROOT, ROOT),
            RewriteCase("rootfs-internal /etc untouched", "$ROOT/etc/passwd", "$ROOT/etc/passwd"),
            RewriteCase("rootfs-internal /tmp untouched", "$ROOT/tmp/foo", "$ROOT/tmp/foo"),
            RewriteCase("root lookalike suffix untouched", "${ROOT}2/etc/passwd", "${ROOT}2/etc/passwd"),
            RewriteCase("root lookalike dash untouched", "$ROOT-old/etc/passwd", "$ROOT-old/etc/passwd"),
            // --- relative paths: untouched ---
            RewriteCase("empty string untouched", "", ""),
            RewriteCase("relative etc/passwd untouched", "etc/passwd", "etc/passwd"),
            RewriteCase("relative ./etc/passwd untouched", "./etc/passwd", "./etc/passwd"),
            RewriteCase("relative ../etc/passwd untouched", "../etc/passwd", "../etc/passwd"),
            RewriteCase("relative tmp/foo untouched", "tmp/foo", "tmp/foo"),
            RewriteCase("bare socket name untouched", "wayland-0", "wayland-0"),
            RewriteCase("relative foo/bar untouched", "foo/bar", "foo/bar"),
            RewriteCase("dot untouched", ".", "."),
            RewriteCase("dotdot untouched", "..", ".."),
            // --- other absolute paths: untouched (only etc/usr/var/home/tmp rewrite) ---
            RewriteCase("root slash untouched", "/", "/"),
            RewriteCase("storage untouched", "/storage/emulated/0", "/storage/emulated/0"),
            RewriteCase("/proc untouched", "/proc/self/cmdline", "/proc/self/cmdline"),
            RewriteCase("/sys untouched", "/sys/kernel", "/sys/kernel"),
            RewriteCase("/run not in rewrite list", "/run/user/1000", "/run/user/1000"),
            RewriteCase("/bin not in rewrite list (merged-usr via launcher)", "/bin/bash", "/bin/bash"),
            RewriteCase("host /data path untouched", "/data/data/com.archbox.app/cache/foo", "/data/data/com.archbox.app/cache/foo"),
            // --- prefix lookalikes: NOT rewritten (segment-boundary rule) ---
            RewriteCase("/etcfoo untouched", "/etcfoo", "/etcfoo"),
            RewriteCase("/etcfoo child untouched", "/etcfoo/passwd", "/etcfoo/passwd"),
            RewriteCase("/etc. untouched", "/etc.", "/etc."),
            RewriteCase("/et shorter prefix untouched", "/et/passwd", "/et/passwd"),
            RewriteCase("/usr2 untouched", "/usr2/bin", "/usr2/bin"),
            RewriteCase("/usrlocal untouched", "/usrlocal/bin", "/usrlocal/bin"),
            RewriteCase("/varfoo untouched", "/varfoo/log", "/varfoo/log"),
            RewriteCase("/homefoo untouched", "/homefoo/archbox", "/homefoo/archbox"),
            RewriteCase("/tmpfoo untouched", "/tmpfoo/bar", "/tmpfoo/bar"),
            RewriteCase("case mismatch /ETC untouched", "/ETC/passwd", "/ETC/passwd"),
            // --- double slash / dot segments: pure prefix, NO normalisation ---
            RewriteCase("leading double slash untouched", "//etc/passwd", "//etc/passwd"),
            RewriteCase("bare double slash untouched", "//", "//"),
            RewriteCase("inner double slash preserved", "/etc//passwd", "$ROOT/etc//passwd"),
            RewriteCase("dotdot segment preserved verbatim", "/etc/../usr/bin", "$ROOT/etc/../usr/bin"),
            RewriteCase("dotdot within guest prefix preserved", "/usr/../var/log", "$ROOT/usr/../var/log"),
            RewriteCase("dotdot escaping root preserved verbatim (no normalisation)", "/tmp/../../etc/passwd", "$ROOT/tmp/../../etc/passwd"),
            RewriteCase("dot segment preserved verbatim", "/etc/./passwd", "$ROOT/etc/./passwd"),
        )
    }
}

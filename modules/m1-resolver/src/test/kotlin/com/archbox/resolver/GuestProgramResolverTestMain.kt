package com.archbox.resolver

import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

/**
 * Self-contained test runner for [GuestProgramResolver] / [GuestPathNormalizer]:
 * JUnit5-STYLE test methods (one scenario per method on [GuestProgramResolverTest])
 * plus a plain `main()` runner object, so the logic can be verified with a bare
 * `kotlinc` invocation and NO Gradle / JUnit dependency:
 *
 *   kotlinc src/main/kotlin/com/archbox/resolver/*.kt \
 *           src/test/kotlin/com/archbox/resolver/*.kt -include-runtime -d resolver-test.jar
 *   java -jar resolver-test.jar        # entry point: GuestProgramResolverTestMain.main
 *
 * (With Gradle later, each `fun` on [GuestProgramResolverTest] maps 1:1 to a
 * `@Test` method; assert helpers below throw [AssertionError] like JUnit's.)
 *
 * Fixture tree built per test by [buildStandardRootfs] (simulated rootfs):
 *
 * ```
 * <rootfs>/usr/bin/bash          ELF e_machine=183 (AARCH64), +x
 * <rootfs>/usr/bin/hello         ELF AARCH64, +x
 * <rootfs>/usr/bin/wrong-arch    ELF e_machine=62 (x86-64), +x
 * <rootfs>/usr/bin/not-elf       plain text, +x
 * <rootfs>/usr/bin/noexec        ELF AARCH64, NOT +x
 * <rootfs>/usr/bin/tool          script "#!/usr/bin/bash --login", +x
 * <rootfs>/usr/bin/loop-a        script "#!/usr/bin/loop-b", +x
 * <rootfs>/usr/bin/loop-b        script "#!/usr/bin/loop-a", +x
 * <rootfs>/usr/bin/deep-1..4     script chain deep-1 -> deep-2 -> deep-3 -> deep-4 -> /usr/bin/bash
 * <rootfs>/bin                   symlink -> "usr/bin" (relative usrmerge link, as in Arch)
 * <rootfs>/home/archbox/.local/pkg/usr/bin/overlay-tool   ELF AARCH64, +x (overlay only)
 * ```
 *
 * Platform notes: symlink creation needs a POSIX host (or an admin/developer-mode
 * Windows host); symlink tests print SKIP instead of failing where the host
 * refuses. The `noexec` assertion assumes POSIX `canExecute()` semantics
 * (Linux/Android/WSL JVM); Windows `File.canExecute()` is not bit-faithful.
 * Production code under `src/main` uses `java.io.File` only — `java.nio.file`
 * appears ONLY here, to build fixtures and symlinks.
 */
class GuestProgramResolverTest {

    /** Number of tests skipped on this host (symlink support missing). Read by the runner. */
    var skippedCount: Int = 0
        private set

    // ---------------------------------------------------------------
    // GuestPathNormalizer
    // ---------------------------------------------------------------

    fun normalizerCollapsesAndRejectsEscapes() {
        assertEquals("/usr/bin/bash", GuestPathNormalizer.normalize("//usr///bin/./bash"))
        assertEquals("/usr/bin/bash", GuestPathNormalizer.normalize("/usr/bin/../bin/bash"))
        assertEquals("/usr/bin", GuestPathNormalizer.normalize("/usr/bin/"))
        assertEquals("/", GuestPathNormalizer.normalize("/"))
        assertEquals("/", GuestPathNormalizer.normalize("/usr/.."))
        assertEquals(null, GuestPathNormalizer.normalize("/../etc/passwd"))
        assertEquals(null, GuestPathNormalizer.normalize("/usr/../../etc/passwd"))
        assertEquals(null, GuestPathNormalizer.normalize("usr/bin/bash"))
        assertEquals(null, GuestPathNormalizer.normalize(""))
        assertEquals(null, GuestPathNormalizer.normalize("relative"))
    }

    // ---------------------------------------------------------------
    // /bin/bash via merged symlink
    // ---------------------------------------------------------------

    fun mergedSymlinkResolvesBinBashToUsrBinElf() {
        val root = buildStandardRootfs()
        try {
            if (!Files.isSymbolicLink(File(root, "bin").toPath())) {
                skip("merged symlink /bin -> usr/bin could not be created on this host")
                return
            }
            val resolution = GuestProgramResolver.resolve(root, "/bin/bash")
            val elf = assertIs<Resolution.ElfAarch64>(resolution)
            assertEquals("/bin/bash", elf.guestPath)
            // Canonical host file followed the usrmerge symlink into usr/bin...
            assertTrue(
                elf.hostFile.path.replace('\\', '/').endsWith("/usr/bin/bash"),
                "hostFile should be canonical <rootfs>/usr/bin/bash, was ${elf.hostFile.path}",
            )
            // ...and execGuest must be given the canonical guest spelling, not /bin/bash.
            assertEquals("/usr/bin/bash", elf.execGuestPath)
            assertFalse(elf.fromOverlay, "primary /bin/bash must not be marked fromOverlay")
            assertTrue(resolution.messageRuOrNull() == null, "successful resolution has no error message")
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------
    // Overlay fallback
    // ---------------------------------------------------------------

    fun overlayFallbackWrapsResultInFoundInOverlay() {
        val root = buildStandardRootfs()
        try {
            // overlay-tool exists ONLY under home/archbox/.local/pkg/usr/bin (see fixture comment).
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/overlay-tool")
            val found = assertIs<Resolution.FoundInOverlay>(resolution)
            assertEquals("/usr/bin/overlay-tool", found.guestPath)

            val elf = assertIs<Resolution.ElfAarch64>(found.inner)
            assertTrue(elf.fromOverlay, "overlay ELF must be marked fromOverlay")
            assertEquals(found.hostFile.path, elf.hostFile.path)
            // execGuest rebuilds <rootfs><programAbsPathInGuest>: only the overlay spelling exists on disk.
            assertEquals(
                "/home/archbox/.local/pkg/usr/bin/overlay-tool",
                elf.execGuestPath,
            )
            assertTrue(
                elf.hostFile.path.replace('\\', '/').endsWith("/home/archbox/.local/pkg/usr/bin/overlay-tool"),
                "hostFile should live in the overlay, was ${elf.hostFile.path}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------
    // Escape rejection (lexical + symlink)
    // ---------------------------------------------------------------

    fun lexicalEscapeIsRejected() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/../outside/evil")
            val error = assertIs<Resolution.Error>(resolution)
            val escapes = assertIs<ResolverError.EscapesRootfs>(error.error)
            assertEquals("/../outside/evil", escapes.guestPath)
            assertTrue(escapes.messageRu.contains("вне пределов rootfs"), "RU message expected: ${escapes.messageRu}")
        } finally {
            root.deleteRecursively()
        }
    }

    fun symlinkEscapeIsRejected() {
        val root = buildStandardRootfs()
        val outsideDir = Files.createTempDirectory("archbox-outside-").toFile()
        var link: File? = null
        try {
            val outsideElf = File(outsideDir, "evil")
            outsideElf.writeBytes(elfBytes(machine = 183))
            outsideElf.setExecutable(true)

            val evilLink = File(root, "usr/bin/evil-link")
            link = evilLink
            if (!trySymlink(outsideElf.absolutePath, evilLink)) {
                skip("host refuses symlink creation (need POSIX or Windows developer mode)")
                return
            }
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/evil-link")
            val error = assertIs<Resolution.Error>(resolution)
            val escapes = assertIs<ResolverError.EscapesRootfs>(error.error)
            assertEquals("/usr/bin/evil-link", escapes.guestPath)
            assertTrue(
                escapes.canonicalAttempt?.replace('\\', '/')?.endsWith("/evil") == true,
                "canonicalAttempt should name the outside target, was ${escapes.canonicalAttempt}",
            )
        } finally {
            // Delete the link itself first so cleanup can never walk through it to the outside file.
            link?.delete()
            outsideDir.deleteRecursively()
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------
    // Shebang handling
    // ---------------------------------------------------------------

    fun shebangScriptResolvesInterpreterWithSingleArg() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/tool")
            val script = assertIs<Resolution.ScriptWithInterpreter>(resolution)
            assertEquals("/usr/bin/tool", script.guestPath)
            assertEquals(listOf("--login"), script.interpGuestArgs)
            assertEquals("/usr/bin/bash", script.interpreterGuestPath)
            assertEquals("/usr/bin/bash", script.interpreterExecGuestPath)
            assertTrue(
                script.scriptHost.path.replace('\\', '/').endsWith("/usr/bin/tool"),
                "scriptHost should be <rootfs>/usr/bin/tool, was ${script.scriptHost.path}",
            )
            assertEquals(File(root, "usr/bin/bash").canonicalPath, script.interpHost.path)
        } finally {
            root.deleteRecursively()
        }
    }

    fun shebangLoopIsDetected() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/loop-a")
            val error = assertIs<Resolution.Error>(resolution)
            val loop = assertIs<ResolverError.InterpreterLoop>(error.error)
            assertEquals("/usr/bin/loop-a", loop.guestPath)
            assertEquals(
                listOf("/usr/bin/loop-a", "/usr/bin/loop-b", "/usr/bin/loop-a"),
                loop.chain,
            )
            assertTrue(loop.messageRu.contains("зациклена"), "RU message expected: ${loop.messageRu}")
        } finally {
            root.deleteRecursively()
        }
    }

    fun shebangChainDeeperThanMaxIsRejected() {
        val root = buildStandardRootfs()
        try {
            // deep-1 -> deep-2 -> deep-3 -> deep-4 -> bash : four script levels > MAX_SHEBANG_DEPTH (3).
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/deep-1")
            val error = assertIs<Resolution.Error>(resolution)
            val tooDeep = assertIs<ResolverError.InterpreterTooDeep>(error.error)
            assertEquals(3, tooDeep.maxDepth)
            assertTrue(
                tooDeep.chain.contains("/usr/bin/deep-4"),
                "chain should reach deep-4, was ${tooDeep.chain}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    fun relativeShebangInterpreterIsRejected() {
        val root = buildStandardRootfs()
        try {
            writeScript(root, "/usr/bin/reltool", "#!bash --noprofile")
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/reltool")
            val error = assertIs<Resolution.Error>(resolution)
            assertIs<ResolverError.BadShebang>(error.error)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------
    // ELF / permission / existence errors
    // ---------------------------------------------------------------

    fun wrongArchIsReportedWithMachine() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/wrong-arch")
            val error = assertIs<Resolution.Error>(resolution)
            val wrongArch = assertIs<ResolverError.ElfWrongArch>(error.error)
            assertEquals(62, wrongArch.machine)
        } finally {
            root.deleteRecursively()
        }
    }

    fun notElfIsRejected() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/not-elf")
            val error = assertIs<Resolution.Error>(resolution)
            assertIs<ResolverError.NotElf>(error.error)
        } finally {
            root.deleteRecursively()
        }
    }

    fun notExecutableReportsMode() {
        val root = buildStandardRootfs()
        try {
            val resolution = GuestProgramResolver.resolve(root, "/usr/bin/noexec")
            val error = assertIs<Resolution.Error>(resolution)
            val notExecutable = assertIs<ResolverError.NotExecutable>(error.error)
            assertFalse(
                notExecutable.mode.contains('x'),
                "mode triplet must show no x, was ${notExecutable.mode}",
            )
            assertEquals(3, notExecutable.mode.length)
        } finally {
            root.deleteRecursively()
        }
    }

    fun directoryAndRelativeAndMissingPathsAreReported() {
        val root = buildStandardRootfs()
        try {
            val dirError = assertIs<Resolution.Error>(GuestProgramResolver.resolve(root, "/usr/bin"))
            assertIs<ResolverError.IsDirectory>(dirError.error)

            val relativeError = assertIs<Resolution.Error>(GuestProgramResolver.resolve(root, "usr/bin/bash"))
            assertIs<ResolverError.NotAbsolutePath>(relativeError.error)

            val missingError = assertIs<Resolution.Error>(GuestProgramResolver.resolve(root, "/usr/bin/no-such-program"))
            val notFound = assertIs<ResolverError.NotFound>(missingError.error)
            assertTrue(
                notFound.overlayHostPath.replace('\\', '/').contains("/home/archbox/.local/pkg/usr/bin/no-such-program"),
                "overlay candidate should be named in NotFound, was ${notFound.overlayHostPath}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------
    // Fixture helpers
    // ---------------------------------------------------------------

    private fun skip(reason: String) {
        skippedCount++
        println("SKIP: $reason")
    }

    private fun trySymlink(target: String, link: File): Boolean = try {
        link.parentFile?.mkdirs()
        Files.createSymbolicLink(link.toPath(), target)
        true
    } catch (t: Throwable) {
        println("symlink(${link.path} -> $target) refused on this host: ${t.message}")
        false
    }

    /**
     * Builds the simulated rootfs described in the class KDoc.
     * Caller owns cleanup (`root.deleteRecursively()` in `finally`).
     */
    private fun buildStandardRootfs(): File {
        val root = Files.createTempDirectory("archbox-resolver-test-").toFile()

        writeElf(root, "/usr/bin/bash") // AARCH64 interpreter for script fixtures
        writeElf(root, "/usr/bin/hello")
        writeElf(root, "/usr/bin/wrong-arch", machine = 62)
        writeTextExec(root, "/usr/bin/not-elf")
        writeElf(root, "/usr/bin/noexec", executable = false)

        writeScript(root, "/usr/bin/tool", "#!/usr/bin/bash --login")
        writeScript(root, "/usr/bin/loop-a", "#!/usr/bin/loop-b")
        writeScript(root, "/usr/bin/loop-b", "#!/usr/bin/loop-a")
        writeScript(root, "/usr/bin/deep-1", "#!/usr/bin/deep-2")
        writeScript(root, "/usr/bin/deep-2", "#!/usr/bin/deep-3")
        writeScript(root, "/usr/bin/deep-3", "#!/usr/bin/deep-4")
        writeScript(root, "/usr/bin/deep-4", "#!/usr/bin/bash")

        // Pkg overlay: present ONLY here, never in the primary rootfs.
        writeElf(root, "/home/archbox/.local/pkg/usr/bin/overlay-tool")

        // Usrmerge: relative symlink bin -> usr/bin, exactly like an Arch rootfs.
        trySymlink("usr/bin", File(root, "bin"))
        return root
    }

    /** Minimal ELF header fixture: magic + class/data + e_machine at offset 18 (little-endian). */
    private fun elfBytes(machine: Int): ByteArray {
        val bytes = ByteArray(64)
        bytes[0] = 0x7F.toByte()
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2 // EI_CLASS: 64-bit
        bytes[5] = 1 // EI_DATA: little-endian
        bytes[18] = (machine and 0xFF).toByte()
        bytes[19] = ((machine shr 8) and 0xFF).toByte()
        return bytes
    }

    private fun writeElf(root: File, guestPath: String, machine: Int = 183, executable: Boolean = true): File {
        val file = File(root, guestPath.drop(1))
        file.parentFile?.mkdirs()
        file.writeBytes(elfBytes(machine))
        file.setExecutable(executable)
        return file
    }

    private fun writeTextExec(root: File, guestPath: String): File {
        val file = File(root, guestPath.drop(1))
        file.parentFile?.mkdirs()
        file.writeBytes("this is not an ELF and has no shebang\n".toByteArray(Charsets.UTF_8))
        file.setExecutable(true)
        return file
    }

    private fun writeScript(root: File, guestPath: String, firstLine: String): File {
        val file = File(root, guestPath.drop(1))
        file.parentFile?.mkdirs()
        file.writeBytes((firstLine + "\n# fixture body (never executed by the resolver)\n").toByteArray(Charsets.UTF_8))
        file.setExecutable(true)
        return file
    }
}

/** Convenience used only by tests: error message of an [Resolution.Error], else null. */
private fun Resolution.messageRuOrNull(): String? =
    (this as? Resolution.Error)?.error?.messageRu

// ---------------------------------------------------------------
// Tiny assert helpers (JUnit-style AssertionError, no JUnit needed)
// ---------------------------------------------------------------

private fun assertEquals(expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("expected <$expected> but was <$actual>")
}

private fun assertTrue(condition: Boolean, message: String = "expected condition to be true") {
    if (!condition) throw AssertionError(message)
}

private fun assertFalse(condition: Boolean, message: String = "expected condition to be false") {
    if (condition) throw AssertionError(message)
}

private inline fun <reified T> assertIs(value: Any?): T {
    if (value !is T) {
        throw AssertionError("expected ${T::class.simpleName} but was ${value?.javaClass?.simpleName}: $value")
    }
    return value
}

// ---------------------------------------------------------------
// main() runner: prints PASS/FAIL per test, exits non-zero on failure
// ---------------------------------------------------------------

/**
 * Entry point: `java -cp resolver-test.jar com.archbox.resolver.GuestProgramResolverTestMain`
 * (or simply `java -jar resolver-test.jar` for a kotlinc `-include-runtime` jar
 * built with `-main-class com.archbox.resolver.GuestProgramResolverTestMain`).
 */
object GuestProgramResolverTestMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val test = GuestProgramResolverTest()
        val tests: List<Pair<String, () -> Unit>> = listOf(
            "normalizerCollapsesAndRejectsEscapes" to test::normalizerCollapsesAndRejectsEscapes,
            "mergedSymlinkResolvesBinBashToUsrBinElf" to test::mergedSymlinkResolvesBinBashToUsrBinElf,
            "overlayFallbackWrapsResultInFoundInOverlay" to test::overlayFallbackWrapsResultInFoundInOverlay,
            "lexicalEscapeIsRejected" to test::lexicalEscapeIsRejected,
            "symlinkEscapeIsRejected" to test::symlinkEscapeIsRejected,
            "shebangScriptResolvesInterpreterWithSingleArg" to test::shebangScriptResolvesInterpreterWithSingleArg,
            "shebangLoopIsDetected" to test::shebangLoopIsDetected,
            "shebangChainDeeperThanMaxIsRejected" to test::shebangChainDeeperThanMaxIsRejected,
            "relativeShebangInterpreterIsRejected" to test::relativeShebangInterpreterIsRejected,
            "wrongArchIsReportedWithMachine" to test::wrongArchIsReportedWithMachine,
            "notElfIsRejected" to test::notElfIsRejected,
            "notExecutableReportsMode" to test::notExecutableReportsMode,
            "directoryAndRelativeAndMissingPathsAreReported" to test::directoryAndRelativeAndMissingPathsAreReported,
        )

        var failures = 0
        for ((name, body) in tests) {
            val skippedBefore = test.skippedCount
            try {
                body()
                val verdict = if (test.skippedCount > skippedBefore) "SKIP" else "PASS"
                println("$verdict $name")
            } catch (e: AssertionError) {
                failures++
                println("FAIL $name: ${e.message}")
            } catch (t: Throwable) {
                failures++
                println("FAIL $name (unexpected ${t.javaClass.simpleName}): ${t.message}")
                t.printStackTrace()
            }
        }

        if (failures > 0) {
            println("FAILED: $failures of ${tests.size} tests failed (${test.skippedCount} skipped)")
            exitProcess(1)
        }
        println("PASS ALL (${tests.size} tests, ${test.skippedCount} skipped)")
    }
}

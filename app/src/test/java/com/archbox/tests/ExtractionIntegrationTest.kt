package com.archbox.tests

import com.archbox.installer.ExtractionException
import com.archbox.installer.InstallerConfig
import com.archbox.installer.RootfsInstaller
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Integration test for the REAL extraction path:
 * [RootfsInstaller.extractTarXz] (public API) over a tiny in-memory-built
 * `.tar.xz` fixture, on plain JVM temp directories. No network, no
 * Android runtime: constructing `RootfsInstaller` and calling
 * `extractTarXz` touches neither the download seam nor `filesDir`
 * bookkeeping, so no seam/double is needed and nothing here is disabled.
 *
 * `commons-compress` (tar writing here, tar reading in production) and
 * `xz` are already app `implementation` dependencies
 * (`gradle/libs.versions.toml`: commons-compress 1.21, xz 1.7), so they
 * are on the unit-test classpath once these files are copied into
 * `app/src/test/java/com/archbox/tests/` (see README.md).
 *
 * The fixture mirrors the real proot-distro layout: everything wrapped
 * under a single top-level `archlinux-aarch64/` directory.
 */
class ExtractionIntegrationTest {

    /**
     * With the default `stripFirstComponent = true`, the wrapper directory
     * is dropped: files land at `etc/pacman.conf` and `usr/bin/bash`
     * directly under the destination, with contents intact.
     */
    @Test
    fun extractWithStripFirstComponentDropsTopLevelDirectory(@TempDir tempDir: File) {
        val archive = File(tempDir, "rootfs.tar.xz").also { writeTinyRootfsTarXz(it) }
        val destDir = File(tempDir, "dest-stripped")
        val installer = RootfsInstaller(
            filesDir = tempDir,
            config = InstallerConfig(stripFirstComponent = true),
        )

        val result = installer.extractTarXz(archive, destDir)

        // All fixture entries are counted (including the top-level dir
        // entry, which strips to "" and is skipped for writing).
        assertEquals(TINY_ARCHIVE_ENTRIES.toLong(), result.entriesExtracted)
        assertEquals(
            (PACMAN_CONF_CONTENT.toByteArray(Charsets.UTF_8).size +
                BASH_STUB_CONTENT.toByteArray(Charsets.UTF_8).size).toLong(),
            result.bytesWritten,
            "bytesWritten must be the sum of the two file payloads (dirs write 0 bytes)",
        )
        assertTrue(result.skippedSpecialEntries.isEmpty(), "no special entries in fixture")

        val pacmanConf = File(destDir, "etc/pacman.conf")
        assertTrue(pacmanConf.isFile, "etc/pacman.conf must be extracted under the destination")
        assertEquals(PACMAN_CONF_CONTENT, pacmanConf.readText())

        val bash = File(destDir, "usr/bin/bash")
        assertTrue(bash.isFile, "usr/bin/bash stub must be extracted under the destination")
        assertEquals(BASH_STUB_CONTENT, bash.readText())

        assertTrue(File(destDir, "etc").isDirectory)
        assertTrue(File(destDir, "usr/bin").isDirectory)

        // The wrapper directory itself must NOT appear in the destination.
        assertFalse(
            File(destDir, "archlinux-aarch64").exists(),
            "top-level wrapper directory must be stripped, not created",
        )
    }

    /**
     * With `stripFirstComponent = false` the archive layout is preserved
     * verbatim (flat-tarball mode): the wrapper stays.
     */
    @Test
    fun extractWithoutStripFirstComponentKeepsTopLevelDirectory(@TempDir tempDir: File) {
        val archive = File(tempDir, "rootfs.tar.xz").also { writeTinyRootfsTarXz(it) }
        val destDir = File(tempDir, "dest-flat")
        val installer = RootfsInstaller(
            filesDir = tempDir,
            config = InstallerConfig(stripFirstComponent = false),
        )

        val result = installer.extractTarXz(archive, destDir)

        assertEquals(TINY_ARCHIVE_ENTRIES.toLong(), result.entriesExtracted)
        val pacmanConf = File(destDir, "archlinux-aarch64/etc/pacman.conf")
        assertTrue(pacmanConf.isFile, "with stripping off, the wrapper directory must be kept")
        assertEquals(PACMAN_CONF_CONTENT, pacmanConf.readText())
        assertTrue(File(destDir, "archlinux-aarch64/usr/bin/bash").isFile)
        assertFalse(
            File(destDir, "etc/pacman.conf").exists(),
            "with stripping off, files must not be hoisted to the destination root",
        )
    }

    /**
     * Tar-slip guard through the real extractor: a `../` entry that
     * escapes the destination after stripping must be rejected with
     * [ExtractionException] (the canonical-path containment check), and
     * nothing may be written for it.
     */
    @Test
    fun extractRejectsPathTraversalEntry(@TempDir tempDir: File) {
        val archive = File(tempDir, "evil.tar.xz")
        writeTarXz(
            archive,
            entries = listOf(
                TarEntrySpec(
                    name = "archlinux-aarch64/../../evil.txt",
                    content = EVIL_CONTENT.toByteArray(Charsets.UTF_8),
                    mode = MODE_644,
                ),
            ),
        )
        val destDir = File(tempDir, "dest-evil")
        val installer = RootfsInstaller(
            filesDir = tempDir,
            config = InstallerConfig(stripFirstComponent = true),
        )

        assertThrows(ExtractionException::class.java) {
            installer.extractTarXz(archive, destDir)
        }
        assertFalse(File(destDir, "evil.txt").exists(), "traversal payload must not be written inside dest")
        assertFalse(File(tempDir, "evil.txt").exists(), "traversal payload must not escape the destination")
    }

    // ------------------------------------------------------------------
    // Tiny tar.xz fixture builder (commons-compress, same library the
    // production extractor reads with).
    // ------------------------------------------------------------------

    private class TarEntrySpec(
        val name: String,
        /** Null for directory entries (name should then end with '/'). */
        val content: ByteArray? = null,
        val mode: Int,
    )

    private fun writeTinyRootfsTarXz(target: File) {
        writeTarXz(
            target,
            entries = listOf(
                TarEntrySpec("archlinux-aarch64/", content = null, mode = MODE_755),
                TarEntrySpec("archlinux-aarch64/etc/", content = null, mode = MODE_755),
                TarEntrySpec(
                    "archlinux-aarch64/etc/pacman.conf",
                    content = PACMAN_CONF_CONTENT.toByteArray(Charsets.UTF_8),
                    mode = MODE_644,
                ),
                TarEntrySpec("archlinux-aarch64/usr/", content = null, mode = MODE_755),
                TarEntrySpec("archlinux-aarch64/usr/bin/", content = null, mode = MODE_755),
                TarEntrySpec(
                    "archlinux-aarch64/usr/bin/bash",
                    content = BASH_STUB_CONTENT.toByteArray(Charsets.UTF_8),
                    mode = MODE_755,
                ),
            ),
        )
    }

    private fun writeTarXz(target: File, entries: List<TarEntrySpec>) {
        FileOutputStream(target).use { rawOut ->
            XZCompressorOutputStream(BufferedOutputStream(rawOut)).use { xzOut ->
                TarArchiveOutputStream(xzOut).use { tar ->
                    for (spec in entries) {
                        val entry = TarArchiveEntry(spec.name)
                        entry.mode = spec.mode
                        // Directory entries generated from a trailing '/'
                        // name are recognised by TarArchiveEntry itself;
                        // file entries carry their payload size.
                        entry.size = spec.content?.size?.toLong() ?: 0L
                        tar.putArchiveEntry(entry)
                        if (spec.content != null) {
                            tar.write(spec.content)
                        }
                        tar.closeArchiveEntry()
                    }
                    // Closing the tar stream (via use) writes the EOF blocks.
                }
            }
        }
    }

    companion object {
        private const val PACMAN_CONF_CONTENT: String = "# stub pacman.conf for extractor test\n[options]\n"
        private const val BASH_STUB_CONTENT: String = "#!/bin/sh\n# stub bash for extractor test\n"
        private const val EVIL_CONTENT: String = "must never be extracted\n"

        /** 6 entries: top dir, etc/, pacman.conf, usr/, usr/bin/, bash. */
        private const val TINY_ARCHIVE_ENTRIES: Int = 6

        // Unix permission bits in decimal: 0o755 == 493, 0o644 == 420.
        // (Executed-bit outcomes are host-filesystem dependent — the
        // installer falls back to File flags where POSIX modes are
        // unsupported, e.g. Windows — so tests assert content/paths only.)
        private const val MODE_755: Int = 493
        private const val MODE_644: Int = 420
    }
}

package com.archbox.tests

import com.archbox.installer.normalizeArchiveName
import com.archbox.installer.stripFirstComponent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Pins the archive-name handling used by `RootfsInstaller.extractTarXz`:
 *
 * 1. [normalizeArchiveName] — backslashes become `/`, leading `./` and
 *    leading/trailing `/` are removed. Nothing else is normalised:
 *    duplicate inner slashes and `..` segments are left in place on
 *    purpose (the extractor's canonical-path containment check is the
 *    authority that rejects escapes).
 * 2. [stripFirstComponent] — drops everything up to and including the
 *    first `/`, i.e. the single top-level wrapper directory
 *    (`archlinux-aarch64/`) that proot-distro tarballs put around the
 *    whole rootfs. An entry without any `/` becomes "" (the extractor
 *    then skips it: that is how the top-level directory entry itself,
 *    which extracts to "", is dropped).
 *
 * Both functions are `internal` in `com.archbox.installer`; these tests
 * see them because they are copied into the app unit-test source set
 * (`app/src/test/java/com/archbox/tests/`, same Gradle module — see
 * README.md in this staging directory).
 *
 * Pure JVM string tests: no I/O, no network.
 */
class StripFirstComponentTest {

    // ------------------------------------------------------------------
    // stripFirstComponent
    // ------------------------------------------------------------------

    @Test
    fun stripsTopLevelWrapperDirectory() {
        assertEquals(
            "etc/pacman.conf",
            stripFirstComponent("archlinux-aarch64/etc/pacman.conf"),
        )
        assertEquals("usr/bin/bash", stripFirstComponent("archlinux-aarch64/usr/bin/bash"))
        assertEquals("etc", stripFirstComponent("archlinux-aarch64/etc"))
    }

    /** A single-segment name has nothing after the first component: "". */
    @Test
    fun singleSegmentBecomesEmpty() {
        assertEquals("", stripFirstComponent("etc"))
        assertEquals("", stripFirstComponent("archlinux-aarch64"))
    }

    @Test
    fun emptyStaysEmpty() {
        assertEquals("", stripFirstComponent(""))
    }

    /**
     * Only the FIRST segment is dropped; everything after it — including
     * deeper nesting — is preserved verbatim.
     */
    @Test
    fun nestedRemainderUnaffectedBeyondFirstComponent() {
        assertEquals("b/c/d", stripFirstComponent("a/b/c/d"))
        assertEquals("b", stripFirstComponent("a/b"))
        assertEquals("usr/lib/libfoo.so", stripFirstComponent("archlinux-aarch64/usr/lib/libfoo.so"))
    }

    /** Trailing-slash and bare-slash inputs collapse to "" (skipped entry). */
    @Test
    fun trailingSlashAndBareSlashBecomeEmpty() {
        assertEquals("", stripFirstComponent("a/"))
        assertEquals("", stripFirstComponent("archlinux-aarch64/"))
        assertEquals("", stripFirstComponent("/"))
    }

    // ------------------------------------------------------------------
    // normalizeArchiveName
    // ------------------------------------------------------------------

    @Test
    fun normalizeStripsLeadingDotSlash() {
        assertEquals("a/b", normalizeArchiveName("./a/b"))
        assertEquals("a", normalizeArchiveName("././a"))
        assertEquals("etc/pacman.conf", normalizeArchiveName("./etc/pacman.conf"))
    }

    @Test
    fun normalizeStripsLeadingAndTrailingSlashes() {
        assertEquals("a", normalizeArchiveName("/a/"))
        assertEquals("etc/pacman.conf", normalizeArchiveName("/etc/pacman.conf/"))
        assertEquals("a", normalizeArchiveName("a/"))
        assertEquals("", normalizeArchiveName("/"))
        assertEquals("", normalizeArchiveName(""))
    }

    /**
     * Documented non-normalisation: duplicate inner slashes are preserved
     * verbatim. `File` canonicalisation in the extractor resolves them
     * harmlessly; do not "fix" this without also updating this test.
     */
    @Test
    fun normalizePreservesInnerDoubleSlashes() {
        assertEquals("a//b", normalizeArchiveName("a//b"))
        assertEquals("etc//pacman.conf", normalizeArchiveName("etc//pacman.conf"))
    }

    /** Backslashes (Windows-created tars) become forward slashes. */
    @Test
    fun normalizeConvertsBackslashesToSlashes() {
        assertEquals("a/b/c", normalizeArchiveName("a\\b\\c"))
        assertEquals("etc/pacman.conf", normalizeArchiveName("etc\\pacman.conf"))
    }

    /**
     * Documented non-normalisation: `..` segments are left in place here.
     * Rejecting escapes is the extractor's canonical-path containment
     * check, not this function's job (see ExtractionIntegrationTest).
     */
    @Test
    fun normalizeLeavesDotDotSegmentsInPlace() {
        assertEquals("..", normalizeArchiveName(".."))
        assertEquals("../etc/pacman.conf", normalizeArchiveName("../etc/pacman.conf"))
        assertEquals("a/../../b", normalizeArchiveName("a/../../b"))
    }

    // ------------------------------------------------------------------
    // The extractor pipeline: normalize, then strip first component
    // (RootfsInstaller.stripFirstComponentIfNeeded, when the config
    // flag is enabled). This is the exact order extractTarXz applies.
    // ------------------------------------------------------------------

    private fun normalizeThenStrip(rawName: String): String =
        stripFirstComponent(normalizeArchiveName(rawName))

    @Test
    fun pipelineDropsWrapperAfterNormalization() {
        assertEquals("etc/pacman.conf", normalizeThenStrip("./archlinux-aarch64/etc/pacman.conf"))
        assertEquals("usr/bin/bash", normalizeThenStrip("/archlinux-aarch64/usr/bin/bash/"))
        assertEquals("etc/pacman.conf", normalizeThenStrip("archlinux-aarch64/etc/pacman.conf"))
    }

    /** The top-level directory entry itself normalises+strips to "" and is skipped. */
    @Test
    fun pipelineTopLevelDirectoryEntryBecomesEmpty() {
        assertEquals("", normalizeThenStrip("archlinux-aarch64/"))
        assertEquals("", normalizeThenStrip("./archlinux-aarch64/"))
        assertEquals("", normalizeThenStrip("/archlinux-aarch64"))
    }
}

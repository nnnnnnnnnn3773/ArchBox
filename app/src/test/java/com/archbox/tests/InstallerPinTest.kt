package com.archbox.tests

import com.archbox.installer.DEFAULT_ROOTFS_URL
import com.archbox.installer.InstallerConfig
import com.archbox.installer.PINNED_ROOTFS_SHA256_HEX
import com.archbox.installer.PINNED_ROOTFS_SIZE_BYTES
import com.archbox.installer.RootfsInstaller
import com.archbox.installer.UnpinnedChecksumException
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Pins the default Arch Linux ARM aarch64 rootfs download to the exact
 * ArchBox-built kde asset (ArchBox-rootfs release
 * `rootfs-202612311406-kde-arm24`) documented in
 * `modules/m1-rootfs-pin/PINNED_ROOTFS.md`.
 *
 * These expected values are intentionally hardcoded here (not derived from
 * the constants under test): if the pin in `RootfsInstaller.kt` drifts from
 * `PINNED_ROOTFS.md`, this test fails. When the pin is deliberately bumped,
 * update [EXPECTED_URL], [EXPECTED_SHA256_HEX] and [EXPECTED_SIZE_BYTES]
 * here in the same commit as the constants and `PINNED_ROOTFS.md`.
 *
 * Pure JVM: no network, no Android types.
 */
class InstallerPinTest {

    @Test
    fun defaultUrlIsThePinnedArchBoxAsset() {
        assertTrue(
            DEFAULT_ROOTFS_URL.startsWith(PINNED_URL_PREFIX),
            "DEFAULT_ROOTFS_URL must start with $PINNED_URL_PREFIX but was $DEFAULT_ROOTFS_URL",
        )
        assertEquals(EXPECTED_URL, DEFAULT_ROOTFS_URL)
        assertTrue(
            DEFAULT_ROOTFS_URL.endsWith("rootfs-kde.tar.xz"),
            "DEFAULT_ROOTFS_URL must name the ArchBox kde aarch64 asset: $DEFAULT_ROOTFS_URL",
        )
        // A moving "latest" URL would silently invalidate the pinned hash.
        assertFalse(
            DEFAULT_ROOTFS_URL.contains("latest"),
            "DEFAULT_ROOTFS_URL must be a versioned, immutable URL: $DEFAULT_ROOTFS_URL",
        )
    }

    @Test
    fun pinnedSha256MatchesExpectedConstantAndShape() {
        assertEquals(EXPECTED_SHA256_HEX, PINNED_ROOTFS_SHA256_HEX)
        assertEquals(64, PINNED_ROOTFS_SHA256_HEX.length)
        assertTrue(
            SHA256_LOWERCASE_HEX_REGEX.matches(PINNED_ROOTFS_SHA256_HEX),
            "PINNED_ROOTFS_SHA256_HEX must be 64 lowercase hex chars: $PINNED_ROOTFS_SHA256_HEX",
        )
        assertEquals(PINNED_ROOTFS_SHA256_HEX, PINNED_ROOTFS_SHA256_HEX.lowercase())
    }

    @Test
    fun pinnedSizeMatchesExpectedValue() {
        assertEquals(EXPECTED_SIZE_BYTES, PINNED_ROOTFS_SIZE_BYTES)
        assertEquals(EXPECTED_SIZE_BYTES, PINNED_ROOTFS_SIZE_BYTES)
        assertTrue(PINNED_ROOTFS_SIZE_BYTES > 0L)
    }

    @Test
    fun defaultConfigUsesThePins() {
        val config = InstallerConfig()

        assertEquals(DEFAULT_ROOTFS_URL, config.url)
        assertEquals(EXPECTED_URL, config.url)

        assertNotNull(config.pinnedSha256Hex, "InstallerConfig() default pinnedSha256Hex must be non-null")
        assertEquals(PINNED_ROOTFS_SHA256_HEX, config.pinnedSha256Hex)
        assertEquals(EXPECTED_SHA256_HEX, config.pinnedSha256Hex)
        assertTrue(
            SHA256_LOWERCASE_HEX_REGEX.matches(config.pinnedSha256Hex!!),
            "default pinnedSha256Hex must be 64 lowercase hex chars: ${config.pinnedSha256Hex}",
        )

        assertEquals(PINNED_ROOTFS_SIZE_BYTES, config.expectedSizeBytes)
        assertEquals(EXPECTED_SIZE_BYTES, config.expectedSizeBytes)

        // ArchBox tarballs wrap everything under rootfs-kde/.
        assertTrue(config.stripFirstComponent, "InstallerConfig.stripFirstComponent must default to true")
    }

    /**
     * The pinned defaults must be usable as-is: constructing a default
     * [InstallerConfig] must not throw. (With the old placeholder pin the
     * defaults were unusable; the pinned defaults remove that failure.)
     * Fail-closed behaviour is retained at install time for configs that
     * explicitly leave the checksum unpinned — see
     * [explicitlyUnpinnedConfigStillFailsClosedAtInstall].
     */
    @Test
    fun defaultConfigConstructsWithoutThrowing() {
        assertDoesNotThrow { InstallerConfig() }
    }

    /**
     * Install-time fail-closed check is still in force for an explicitly
     * unpinned config: [RootfsInstaller.install] must refuse before any
     * network traffic. `ensureChecksumPinned()` is the first step of
     * `install()`, so this never touches the network or the filesystem
     * beyond the (unused) temp filesDir.
     */
    @Test
    fun explicitlyUnpinnedConfigStillFailsClosedAtInstall(@TempDir tempDir: File) {
        val installer = RootfsInstaller(
            filesDir = tempDir,
            config = InstallerConfig(pinnedSha256Hex = null),
        )
        assertThrows(UnpinnedChecksumException::class.java) { installer.install() }
    }

    /** A malformed (non-64-hex) pin is rejected at construction time. */
    @Test
    fun malformedPinnedSha256IsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            InstallerConfig(pinnedSha256Hex = "not-hex")
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstallerConfig(pinnedSha256Hex = "dabc2382")
        }
    }

    companion object {
        private const val PINNED_URL_PREFIX: String =
            "https://github.com/nnnnnnnnnn3773/ArchBox-rootfs/releases/download/rootfs-202612311406-kde-arm24/"

        private const val EXPECTED_URL: String =
            "https://github.com/nnnnnnnnnn3773/ArchBox-rootfs/releases/download/rootfs-202612311406-kde-arm24/rootfs-kde.tar.xz"

        /** Verbatim from the "Primary pin" table in modules/m1-rootfs-pin/PINNED_ROOTFS.md. */
        private const val EXPECTED_SHA256_HEX: String =
            "c6ebcf27dfd72ee118b3ae9a8e8f5236f2def90dfa6bc056433aad4560ad1b29"

        private const val EXPECTED_SIZE_BYTES: Long = 925_795_592L

        private val SHA256_LOWERCASE_HEX_REGEX = Regex("[0-9a-f]{64}")
    }
}

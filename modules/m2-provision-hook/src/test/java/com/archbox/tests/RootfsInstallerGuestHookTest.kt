package com.archbox.tests

import com.archbox.installer.HttpConnection
import com.archbox.installer.HttpConnectionFactory
import com.archbox.installer.InstallerConfig
import com.archbox.installer.InstallerState
import com.archbox.installer.ProvisioningException
import com.archbox.installer.RootfsInstaller
import com.archbox.installer.SimpleCancellationToken
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Flow B guest-provisioning hook tests (staging copy — see
 * modules/m2-provision-hook/README-INTEGRATION.md and MANIFEST.md).
 *
 * Copy target in the app: app/src/test/java/com/archbox/tests/
 * RootfsInstallerGuestHookTest.kt. Self-contained: a fake HTTP factory serves
 * a tiny in-memory tar.xz (archlinux-aarch64/etc/pacman.conf, etc/, usr/bin/),
 * so no network and no Android types are involved; [RootfsInstaller] is
 * pointed at a JUnit temp dir via its existing constructor seams
 * ([InstallerConfig], [HttpConnectionFactory]).
 *
 * Seam dependence (which installer adjustments each case exercises):
 * - S1 `runBlocking` bridge for the suspend hook inside blocking install():
 *   every test here (the hook lambda is a plain suspend lambda; no runTest).
 * - S2 post-hook `cancellationToken.throwIfCancelled()` before the marker
 *   flip: only [tokenCancelledDuringHookReturningTrueStillAbortsBeforeFlip].
 * - S3 false -> synthesized [ProvisioningException] through the existing
 *   cleanupFailedGeneration/`InstallerState.Failed` path:
 *   [hookFalseKeepsPreviousMarkerAndDeletesNewGeneration].
 * - No seam adjustment: [hookNullBackCompatFlipsMarkerAsBefore] (default
 *   null hook) and [hookThrowsKeepsPreviousMarkerAndDeletesNewGeneration]
 *   (plain throw propagation) work against the pre-patch failure path too,
 *   apart from the presence of the hook field itself.
 */
class RootfsInstallerGuestHookTest {

    @TempDir
    lateinit var tempDir: File

    private val states = mutableListOf<InstallerState>()
    private val archiveBytes: ByteArray by lazy { buildTinyArchive() }
    private val http = FakeHttpConnectionFactory(archiveBytes)

    // ------------------------------------------------------------------
    // Hook cases
    // ------------------------------------------------------------------

    @Test
    fun hookTrueFlipsMarkerAfterHookSawProvisionedRootfsAndOldMarker() {
        val fh = FakeHook(result = true)
        val installer = newInstaller(fh)

        val result = installer.install()

        assertEquals(1, result.generation)
        assertEquals(1, installer.currentGeneration())
        assertEquals("1", installer.currentMarkerFile.readText().trim())
        assertTrue(File(installer.archrootDir, "gen-1.meta").isFile)
        assertTrue(states.lastOrNull() is InstallerState.Ready)

        // Hook fired exactly once, on the new generation dir, at a point where
        // file provisioning had run but neither meta nor `current` existed yet.
        assertEquals(1, fh.calls.size)
        assertEquals("gen-1", fh.calls.single().name)
        val (markerAtHook, metaAtHook, provisionedAtHook) = fh.snapshots.single()
        assertNull(markerAtHook, "current marker must not be flipped yet inside the hook")
        assertFalse(metaAtHook, "gen-N.meta must not be written yet inside the hook")
        assertTrue(provisionedAtHook, "Provisioner file steps must have run before the hook")
    }

    @Test
    fun hookFalseKeepsPreviousMarkerAndDeletesNewGeneration() {
        val first = installGen1()
        assertEquals("1", first.currentMarkerFile.readText().trim())

        val fh = FakeHook(result = false)
        val installer = newInstaller(fh)
        val ex = assertThrows(ProvisioningException::class.java) { installer.install() }
        assertTrue(ex.message.orEmpty().contains("returned false"), "msg: ${ex.message}")

        assertEquals("1", installer.currentMarkerFile.readText().trim())
        assertEquals(1, installer.currentGeneration())
        assertFalse(File(installer.archrootDir, "gen-2").exists(), "failed generation must be deleted")
        assertFalse(File(installer.archrootDir, "gen-2.meta").exists())
        assertTrue(File(installer.archrootDir, "gen-1").isDirectory, "previous generation stays intact")
        assertTrue(states.any { it is InstallerState.Failed }, "Failed state must be emitted: $states")

        val (markerAtHook, metaAtHook, _) = fh.snapshots.single()
        assertEquals("1", markerAtHook)
        assertFalse(metaAtHook)
    }

    @Test
    fun hookThrowsKeepsPreviousMarkerAndDeletesNewGeneration() {
        installGen1()

        val fh = FakeHook(failure = ProvisioningException("guest provisioning failed at step useradd"))
        val installer = newInstaller(fh)
        val ex = assertThrows(ProvisioningException::class.java) { installer.install() }
        assertEquals("guest provisioning failed at step useradd", ex.message)

        assertEquals("1", installer.currentMarkerFile.readText().trim())
        assertEquals(1, installer.currentGeneration())
        assertFalse(File(installer.archrootDir, "gen-2").exists())
        assertFalse(File(installer.archrootDir, "gen-2.meta").exists())
        assertTrue(states.any { it is InstallerState.Failed })
        assertEquals(1, fh.calls.size)
    }

    @Test
    fun hookNullBackCompatFlipsMarkerAsBefore() {
        // Default InstallerConfig.guestProvisioningHook == null: the factory
        // path in createArchBoxHost / RootfsInstaller(filesDir) is unchanged.
        val installer = newInstaller(hook = null)

        val result = installer.install()

        assertEquals(1, result.generation)
        assertEquals(1, installer.currentGeneration())
        assertTrue(states.lastOrNull() is InstallerState.Ready)
    }

    @Test
    fun hookThrowsCancellationKeepsPreviousMarkerAndDeletesNewGeneration() {
        installGen1()

        val fh = FakeHook(failure = CancellationException("guest hook cancelled"))
        val installer = newInstaller(fh)
        assertThrows(CancellationException::class.java) { installer.install() }

        assertEquals("1", installer.currentMarkerFile.readText().trim())
        assertEquals(1, installer.currentGeneration())
        assertFalse(File(installer.archrootDir, "gen-2").exists())
        assertTrue(states.any { it is InstallerState.Failed })
    }

    @Test
    fun tokenCancelledDuringHookReturningTrueStillAbortsBeforeFlip() {
        // Depends on seam S2 (post-hook throwIfCancelled): without it, a hook
        // that finishes `true` after the token fired would flip `current`.
        installGen1()

        val token = SimpleCancellationToken()
        val fh = FakeHook(result = true).apply { onInvoke = { token.cancel() } }
        val installer = newInstaller(fh)
        assertThrows(CancellationException::class.java) { installer.install(token) }

        assertEquals(1, fh.calls.size)
        assertEquals("1", installer.currentMarkerFile.readText().trim())
        assertEquals(1, installer.currentGeneration())
        assertFalse(File(installer.archrootDir, "gen-2").exists())
    }

    // ------------------------------------------------------------------
    // Harness
    // ------------------------------------------------------------------

    /** Installs a good gen-1 (hook returns true), then clears recorded states. */
    private fun installGen1(): RootfsInstaller {
        val installer = newInstaller(FakeHook(result = true))
        installer.install()
        assertEquals(1, installer.currentGeneration())
        states.clear()
        return installer
    }

    private fun newInstaller(hook: FakeHook?): RootfsInstaller {
        val installer = RootfsInstaller(
            filesDir = tempDir,
            config = InstallerConfig(
                url = "https://example.invalid/rootfs.tar.xz",
                // The TEST pins its own fake archive; production pinned
                // constants in RootfsInstaller.kt are untouched by this patch.
                pinnedSha256Hex = sha256Hex(archiveBytes),
                expectedSizeBytes = archiveBytes.size.toLong(),
                minFreeSpaceBytes = 0L,
                guestProvisioningHook = hook?.hook,
            ),
            httpConnectionFactory = http,
            stateListener = { states += it },
        )
        hook?.installer = installer
        return installer
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    /** Minimal proot-distro-shaped archive: top-level dir wrapper (stripped). */
    private fun buildTinyArchive(): ByteArray {
        val out = ByteArrayOutputStream()
        XZCompressorOutputStream(BufferedOutputStream(out)).use { xz ->
            TarArchiveOutputStream(xz).use { tar ->
                fun dir(name: String) {
                    // Explicit LF_DIR: a trailing '/' alone is not reliable.
                    val entry = TarArchiveEntry(name, TarConstants.LF_DIR)
                    entry.mode = 493 // 0o755
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                }
                fun file(name: String, content: ByteArray) {
                    val entry = TarArchiveEntry(name)
                    entry.mode = 420 // 0o644
                    entry.size = content.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(content)
                    tar.closeArchiveEntry()
                }
                dir("archlinux-aarch64/")
                dir("archlinux-aarch64/etc/")
                file("archlinux-aarch64/etc/pacman.conf", "[options]\n".toByteArray(Charsets.UTF_8))
                dir("archlinux-aarch64/usr/")
                dir("archlinux-aarch64/usr/bin/")
            }
        }
        return out.toByteArray()
    }
}

/**
 * Records every invocation plus a snapshot taken *inside* the hook:
 * (current-marker text or null, gen-N.meta exists, pacman.conf already
 * carries the Provisioner sandbox fix). [failure] is thrown verbatim;
 * [onInvoke] runs after the snapshot (used by the token-cancel case).
 */
private class FakeHook(
    var result: Boolean = true,
    var failure: Throwable? = null,
) {
    val calls = mutableListOf<File>()
    val snapshots = mutableListOf<Triple<String?, Boolean, Boolean>>()
    var installer: RootfsInstaller? = null
    var onInvoke: ((File) -> Unit)? = null

    val hook: suspend (File) -> Boolean = { rootfs ->
        calls += rootfs
        installer?.let { attached ->
            val marker = attached.currentMarkerFile
            val markerText = if (marker.isFile) marker.readText().trim() else null
            val metaExists = File(attached.archrootDir, "${rootfs.name}.meta").exists()
            val conf = File(rootfs, "etc/pacman.conf")
            val provisioned = conf.isFile && conf.readText().contains("DisableSandboxFilesystem")
            snapshots += Triple(markerText, metaExists, provisioned)
        }
        onInvoke?.invoke(rootfs)
        failure?.let { throw it }
        result
    }
}

private class FakeHttpConnectionFactory(private val body: ByteArray) : HttpConnectionFactory {
    var openCount: Int = 0
        private set

    override fun open(url: URL, rangeStart: Long?): HttpConnection {
        openCount++
        return object : HttpConnection {
            override val statusCode: Int = 200
            override val contentLength: Long = body.size.toLong()
            override val inputStream: InputStream
                get() = ByteArrayInputStream(body)

            override fun header(name: String): String? = null
            override fun disconnect() = Unit
        }
    }
}

package com.archbox.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Tests for the guest environment map handed to the native guest launcher.
 *
 * [ReferenceGuestEnv] below is a pure-Kotlin mirror, kept in this test
 * source set, of the production builder
 * `com.archbox.session.GuestEnv.build()` (modules/guest-session). It exists
 * so these tests are self-contained and do not depend on production source
 * layout. Production code MUST keep matching the semantics pinned here:
 * same keys, same default values, same XDG_RUNTIME_DIR exemption, and
 * `extra` applied last.
 */
class GuestEnvTest {

    private val env: Map<String, String> = ReferenceGuestEnv.build()

    @Test
    fun waylandDisplayIsBareSocketNameWayland0() {
        val display = env["WAYLAND_DISPLAY"]
        assertEquals("wayland-0", display)
        // A bare socket NAME, not a path: it is resolved inside XDG_RUNTIME_DIR.
        assertFalse(display!!.contains('/'), "WAYLAND_DISPLAY must not contain '/': $display")
        assertEquals(ReferenceFixtures.WAYLAND_DISPLAY_NAME, display)
    }

    @Test
    fun xdgRuntimeDirExemptionIsUnchanged() {
        val xdg = env["XDG_RUNTIME_DIR"]
        assertEquals(ReferenceFixtures.WAYLAND_RUNTIME_DIR, xdg)
        assertTrue(xdg!!.endsWith("/.wayland-rt"), "XDG_RUNTIME_DIR should end with /.wayland-rt: $xdg")
        // Exemption: the host runtime dir must NOT be prefixed with the rootfs.
        assertFalse(
            xdg.startsWith(ReferenceFixtures.ARCHBOX_ROOT),
            "XDG_RUNTIME_DIR must be passed through verbatim, not under ARCHBOX_ROOT: $xdg",
        )
        // The path rewriter must leave it (and the socket inside it) untouched.
        assertEquals(xdg, ReferencePathRewrite.rewrite(xdg, ReferenceFixtures.ARCHBOX_ROOT))
        assertEquals(
            "$xdg/wayland-0",
            ReferencePathRewrite.rewrite("$xdg/wayland-0", ReferenceFixtures.ARCHBOX_ROOT),
        )
        // And the socket the guest will open is $XDG_RUNTIME_DIR/$WAYLAND_DISPLAY.
        assertEquals(ReferenceFixtures.WAYLAND_SOCKET_PATH, "$xdg/${env["WAYLAND_DISPLAY"]}")
    }

    @Test
    fun ldPreloadShimPathIsSet() {
        val shim = env["LD_PRELOAD"]
        assertEquals(ReferenceFixtures.SHIM_PATH, shim)
        assertTrue(shim!!.startsWith("/"), "LD_PRELOAD must be absolute: $shim")
        assertTrue(shim.endsWith("/libarchbox-shim.so"), "LD_PRELOAD must name the shim .so: $shim")
    }

    @Test
    fun ldPreloadOmittedWhenShimNotConfigured() {
        assertNull(ReferenceGuestEnv.build(shimPath = null)["LD_PRELOAD"])
        assertNull(ReferenceGuestEnv.build(shimPath = "   ")["LD_PRELOAD"])
    }

    @Test
    fun homeIsUnderRootfs() {
        val home = env["HOME"]
        assertEquals("${ReferenceFixtures.ARCHBOX_ROOT}/home/archbox", home)
        assertTrue(
            home!!.startsWith("${ReferenceFixtures.ARCHBOX_ROOT}/"),
            "HOME must be under ARCHBOX_ROOT: $home",
        )
    }

    @Test
    fun homeInsideGuestWithoutLeadingSlashGivesSameHostPath() {
        val withSlash = ReferenceGuestEnv.build(homeInsideGuest = "/home/archbox")["HOME"]
        val withoutSlash = ReferenceGuestEnv.build(homeInsideGuest = "home/archbox")["HOME"]
        assertEquals(withSlash, withoutSlash)
        assertEquals(env["HOME"], withSlash)
    }

    @Test
    fun archboxRootAndTmpdirAreUnderRootfs() {
        assertEquals(ReferenceFixtures.ARCHBOX_ROOT, env["ARCHBOX_ROOT"])
        assertEquals("${ReferenceFixtures.ARCHBOX_ROOT}/tmp", env["TMPDIR"])
    }

    @Test
    fun guestRelativeConstantsAreNotPrefixedWithRootfs() {
        // Guest-view constants: the launcher/shim translates them later.
        // They must be exported verbatim, with no host rootfs prefix baked in.
        assertEquals("/usr/local/bin:/usr/bin:/bin", env["PATH"])
        assertEquals("C.UTF-8", env["LANG"])
        assertEquals(":0", env["DISPLAY"])
        for (entry in env["PATH"]!!.split(':')) {
            assertFalse(
                entry.startsWith(ReferenceFixtures.ARCHBOX_ROOT),
                "PATH entry must stay guest-relative: $entry",
            )
        }
    }

    /**
     * The env map and the path rewriter must agree: every host path in the
     * env is exactly what rewriting the corresponding guest path produces.
     */
    @Test
    fun envPathsAgreeWithPathRewriteReference() {
        val root = ReferenceFixtures.ARCHBOX_ROOT
        assertEquals(env["HOME"], ReferencePathRewrite.rewrite("/home/archbox", root))
        assertEquals(env["TMPDIR"], ReferencePathRewrite.rewrite("/tmp", root))
        assertEquals(env["ARCHBOX_ROOT"], ReferencePathRewrite.rewrite(root, root))
        for (entry in env["PATH"]!!.split(':')) {
            // /usr/* entries are rewritten by the shim; /bin is deliberately NOT
            // (merged-usr: the launcher resolves it inside the rootfs, see the
            // pinned "/bin not in rewrite list" case in PathRewriteTest).
            val expected = if (entry.startsWith("/usr/")) "$root$entry" else entry
            assertEquals(expected, ReferencePathRewrite.rewrite(entry, root), "PATH entry $entry")
        }
    }

    @Test
    fun extraOverridesBuiltInKeys() {
        val overridden = ReferenceGuestEnv.build(extra = mapOf("WAYLAND_DISPLAY" to "wayland-1"))
        assertEquals("wayland-1", overridden["WAYLAND_DISPLAY"])
        // Untouched keys keep their defaults.
        assertEquals(env["HOME"], overridden["HOME"])
        assertEquals(env["LD_PRELOAD"], overridden["LD_PRELOAD"])
    }

    @Test
    fun buildIsDeterministicWithNoBlankValues() {
        assertEquals(env, ReferenceGuestEnv.build())
        for ((key, value) in env) {
            assertTrue(key.isNotBlank() && value.isNotBlank(), "blank env entry: $key=$value")
        }
    }
}

/**
 * Pure mirror of production `GuestEnv.build()` (see class KDoc).
 * String-based (no java.io.File) so the expected values are identical on
 * any host JVM; production uses `File(...).absolutePath`, which for these
 * already-absolute fixture paths yields exactly the same strings.
 */
internal object ReferenceGuestEnv {

    const val DEFAULT_PATH: String = "/usr/local/bin:/usr/bin:/bin"
    const val DEFAULT_HOME_INSIDE_GUEST: String = "/home/archbox"
    const val DEFAULT_LANG: String = "C.UTF-8"
    const val DEFAULT_WAYLAND_DISPLAY: String = "wayland-0"
    const val DEFAULT_DISPLAY: String = ":0"

    fun homeOnHost(rootfs: String, homeInsideGuest: String): String {
        val normalized = homeInsideGuest.trim().trimStart('/', '\\')
        return if (normalized.isEmpty()) rootfs else "$rootfs/$normalized"
    }

    fun build(
        rootfs: String = ReferenceFixtures.ARCHBOX_ROOT,
        waylandRuntimeDir: String = ReferenceFixtures.WAYLAND_RUNTIME_DIR,
        homeInsideGuest: String = DEFAULT_HOME_INSIDE_GUEST,
        shimPath: String? = ReferenceFixtures.SHIM_PATH,
        display: String? = DEFAULT_DISPLAY,
        pulseServer: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val env = linkedMapOf<String, String>()
        env["PATH"] = DEFAULT_PATH
        env["HOME"] = homeOnHost(rootfs, homeInsideGuest)
        env["TMPDIR"] = "$rootfs/tmp"
        env["LANG"] = DEFAULT_LANG
        env["WAYLAND_DISPLAY"] = DEFAULT_WAYLAND_DISPLAY
        // EXEMPTION: absolute Android path, passed through untranslated.
        env["XDG_RUNTIME_DIR"] = waylandRuntimeDir
        shimPath?.takeIf { it.isNotBlank() }?.let { env["LD_PRELOAD"] = it }
        env["ARCHBOX_ROOT"] = rootfs
        display?.takeIf { it.isNotBlank() }?.let { env["DISPLAY"] = it }
        pulseServer?.takeIf { it.isNotBlank() }?.let { env["PULSE_SERVER"] = it }
        env.putAll(extra)
        return env
    }
}

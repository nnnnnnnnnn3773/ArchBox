package com.archbox.host

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.archbox.installer.InstallerConfig
import com.archbox.installer.RootfsInstaller
import com.archbox.shell.ArchBoxApp
import com.archbox.shell.DesktopPlaceholderContent
import com.archbox.shell.LinuxDestination
import com.archbox.shell.SettingsUiState
import com.archbox.shell.ShellTab
import com.archbox.shell.TerminalPlaceholderContent
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Revised `MainActivity` content: collects the [ArchBoxHost] flows with the
 * lifecycle and forwards every `ArchBoxApp` callback/slot.
 *
 * Revised activity usage (see README-INTEGRATION.md for the exact diff):
 * ```kotlin
 * class MainActivity : ComponentActivity() {
 *     private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }
 *
 *     override fun onCreate(savedInstanceState: Bundle?) {
 *         super.onCreate(savedInstanceState)
 *         enableEdgeToEdge()
 *         setContent {
 *             ArchBoxTheme {
 *                 MainActivityHost(host = host)
 *             }
 *         }
 *     }
 *
 *     override fun onDestroy() {
 *         if (!isChangingConfigurations) host.close()
 *         super.onDestroy()
 *     }
 * }
 * ```
 *
 * Defaults wire the install/settings callbacks to [host]. Every callback
 * and both content slots are caller-provided parameters so the main
 * session can plug the terminal module ([terminalContent],
 * [onClearTerminal]), the desktop module ([desktopSurfaceContent] plus the
 * four toolbar callbacks), a guest-session kill action, license screens,
 * etc., without touching this file. Passing a non-null override replaces
 * the host default for that callback only.
 *
 * Collection uses `collectAsStateWithLifecycle()`: it is available with the
 * app's existing dependencies (lifecycle 2.8.4 is declared in
 * `app/build.gradle.kts`, and `androidx.compose.ui:ui` carries a compile-scope
 * dependency on `lifecycle-runtime-compose`), so no dependency needs to be
 * added. If that transitive ever disappears, swap the three imports/calls
 * for `androidx.compose.runtime.collectAsState` — behaviour is identical
 * here because the host flows are `StateFlow`s with values ready immediately.
 *
 * Rootfs detection runs once per host entry via [LaunchedEffect]; the
 * blocking walk itself happens on the host's IO dispatcher inside
 * [ArchBoxHost.refreshRootfs].
 */
@Composable
fun MainActivityHost(
    host: ArchBoxHost,
    modifier: Modifier = Modifier,
    linuxDestination: LinuxDestination = LinuxDestination.Auto,
    initialTab: ShellTab = ShellTab.Start,
    onTabSelected: (ShellTab) -> Unit = {},
    onInstallOrOpenClick: (() -> Unit)? = null,
    onCancelInstall: (() -> Unit)? = null,
    onRetryInstall: (() -> Unit)? = null,
    onSettingsChange: ((SettingsUiState) -> Unit)? = null,
    onClearTerminal: () -> Unit = {},
    showTerminalClearButton: Boolean = true,
    onDesktopKeyboardClick: () -> Unit = {},
    onDesktopClipboardClick: () -> Unit = {},
    onDesktopFullscreenClick: () -> Unit = {},
    onDesktopKillClick: () -> Unit = {},
    onLicensesClick: () -> Unit = {},
    onThirdPartyNoticesClick: () -> Unit = {},
    terminalContent: @Composable () -> Unit = { TerminalPlaceholderContent() },
    desktopSurfaceContent: @Composable () -> Unit = { DesktopPlaceholderContent() },
) {
    val startState by host.startState.collectAsStateWithLifecycle()
    val installerState by host.installerState.collectAsStateWithLifecycle()
    val settingsState by host.settingsState.collectAsStateWithLifecycle()

    LaunchedEffect(host) {
        host.refreshRootfs()
    }

    ArchBoxApp(
        modifier = modifier,
        startState = startState,
        installerState = installerState,
        linuxDestination = linuxDestination,
        settingsState = settingsState,
        onSettingsChange = onSettingsChange ?: host::onSettingsChange,
        initialTab = initialTab,
        onTabSelected = onTabSelected,
        onInstallOrOpenClick = onInstallOrOpenClick ?: { host.onInstallOrOpenClick(); Unit },
        onCancelInstall = onCancelInstall ?: { host.cancelInstall(); Unit },
        onRetryInstall = onRetryInstall ?: { host.retryInstall(); Unit },
        onClearTerminal = onClearTerminal,
        showTerminalClearButton = showTerminalClearButton,
        onDesktopKeyboardClick = onDesktopKeyboardClick,
        onDesktopClipboardClick = onDesktopClipboardClick,
        onDesktopFullscreenClick = onDesktopFullscreenClick,
        onDesktopKillClick = onDesktopKillClick,
        onLicensesClick = onLicensesClick,
        onThirdPartyNoticesClick = onThirdPartyNoticesClick,
        terminalContent = terminalContent,
        desktopSurfaceContent = desktopSurfaceContent,
    )
}

/**
 * Builds a fully wired [ArchBoxHost] for the common case:
 * SharedPreferences settings, detection under
 * `<filesDir>/archroot` (the installer layout), and an install factory
 * whose engine reports into `host.onEngineInstallerState` — the wiring
 * [ArchBoxHost.startInstall] depends on.
 *
 * The factory is invoked lazily, on the host's IO dispatcher, by the first
 * `startInstall()` and captured by the already-initialised `host` below.
 *
 * [installerConfig] defaults to the installer's own defaults, which are
 * currently unpinned placeholders: until the main session pins the release
 * asset (URL + SHA-256 + size in one `InstallerConfig`), `startInstall()`
 * surfaces `Failed(UnpinnedChecksumException)` in the UI — the intended
 * fail-closed behaviour, not a host bug.
 */
fun createArchBoxHost(
    context: Context,
    installerConfig: InstallerConfig = InstallerConfig(),
): ArchBoxHost {
    val appContext = context.applicationContext
    // Indirection for the self-referencing factory: the listener needs the
    // host, but the host needs the factory. The reference is set below,
    // before the factory can ever be invoked (first startInstall()).
    val hostRef = AtomicReference<ArchBoxHost>()
    val host = ArchBoxHost(
        settingsStore = SharedPrefsArchBoxSettingsStore.create(appContext),
        archrootDir = File(appContext.filesDir, RootfsInstaller.ROOTFS_DIR_NAME),
        errorContext = appContext,
        installerFactory = {
            RootfsInstaller(
                filesDir = appContext.filesDir,
                config = installerConfig,
                stateListener = { engine -> hostRef.get().onEngineInstallerState(engine) },
            )
        },
    )
    hostRef.set(host)
    return host
}

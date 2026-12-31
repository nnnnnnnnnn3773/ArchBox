package com.archbox.shell

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassNavBar
import com.archbox.shell.theme.GlassNavItem

/**
 * Root navigation shell: a [Scaffold] whose floating glass bottom bar
 * switches between Start, Linux, Desktop and Settings.
 *
 * The shell is stateless with respect to app data — the host (usually
 * `MainActivity`) owns all state and passes it in, and reacts to callbacks.
 * See README-INTEGRATION.md for the full contract.
 *
 * Linux tab routing ([linuxDestination]):
 * - [LinuxDestination.Auto]: installer while an install is running, has
 *   failed, or no rootfs is installed yet; the terminal host otherwise.
 * - [LinuxDestination.Installer] / [LinuxDestination.Terminal]: pinned.
 *
 * @param startState device/rootfs state for the start screen.
 * @param installerState installer progress, or `null` when no install has
 *   been started in this session.
 * @param settingsState controlled settings state (host persists changes).
 * @param onSettingsChange receives every settings change.
 * @param terminalContent slot filled by the terminal module.
 * @param desktopSurfaceContent slot filled by the desktop module.
 * @param onInstallOrOpenClick primary Start-screen action (also navigates
 *   to the Linux tab).
 * @param onCancelInstall / [onRetryInstall] installer actions.
 * @param onClearTerminal forwarded to the terminal header (nullable via
 *   [showTerminalClearButton]).
 * @param onDesktopKeyboardClick / [onDesktopClipboardClick] /
 *   [onDesktopFullscreenClick] / [onDesktopKillClick] desktop toolbar.
 * @param onLicensesClick / [onThirdPartyNoticesClick] settings links.
 * @param onTabSelected notified after every tab change.
 */
@Composable
fun ArchBoxApp(
    modifier: Modifier = Modifier,
    startState: StartUiState = StartUiState(),
    installerState: InstallerUiState? = null,
    linuxDestination: LinuxDestination = LinuxDestination.Auto,
    settingsState: SettingsUiState = SettingsUiState(),
    onSettingsChange: (SettingsUiState) -> Unit = {},
    initialTab: ShellTab = ShellTab.Start,
    onTabSelected: (ShellTab) -> Unit = {},
    onInstallOrOpenClick: () -> Unit = {},
    onCancelInstall: () -> Unit = {},
    onRetryInstall: () -> Unit = {},
    onUpdateSystemClick: (() -> Unit)? = null,
    onClearTerminal: () -> Unit = {},
    showTerminalClearButton: Boolean = true,
    onDesktopKeyboardClick: () -> Unit = {},
    onDesktopClipboardClick: () -> Unit = {},
    onDesktopFullscreenClick: () -> Unit = {},
    onDesktopKillClick: () -> Unit = {},
    desktopSurfaceReady: Boolean = true,
    desktopErrorMessage: String? = null,
    desktopLaunchVisible: Boolean = false,
    onDesktopLaunchClick: () -> Unit = {},
    onDesktopRetryClick: () -> Unit = {},
    desktopPendingText: String? = null,
    desktopGpuDriver: GpuDriver = GpuDriver.Auto,
    onDesktopGpuDriverChange: (GpuDriver) -> Unit = {},
    installedDriverInfo: List<String> = emptyList(),
    driverDownloadStatus: String? = null,
    driverBrowser: DriverBrowserUi = DriverBrowserUi(),
    onOpenDriverBrowser: () -> Unit = {},
    onCloseDriverBrowser: () -> Unit = {},
    onDriverRepoPick: (String) -> Unit = {},
    onDriverRepoBack: () -> Unit = {},
    onDriverPick: (com.archbox.desktop.turnip.DriverInfo) -> Unit = {},
    onLicensesClick: () -> Unit = {},
    onThirdPartyNoticesClick: () -> Unit = {},
    terminalContent: @Composable () -> Unit = { TerminalPlaceholderContent() },
    desktopSurfaceContent: @Composable () -> Unit = { DesktopPlaceholderContent() },
) {
    var selectedTabName by rememberSaveable { mutableStateOf(initialTab.name) }
    val selectedTab = ShellTab.values()
        .firstOrNull { it.name == selectedTabName } ?: initialTab

    fun selectTab(tab: ShellTab) {
        selectedTabName = tab.name
        onTabSelected(tab)
    }

    val showInstaller = when (linuxDestination) {
        LinuxDestination.Installer -> true
        LinuxDestination.Terminal -> false
        LinuxDestination.Auto -> {
            val state = installerState
            !startState.rootfsInstalled ||
                state?.isActive == true ||
                state?.isError == true
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = Color.Transparent,
        bottomBar = {
            // Fullscreen desktop: while the guest desktop runs on the
            // Desktop tab the surface takes the whole screen; hide the
            // app nav pill (the host activity hides system bars too).
            if (!(selectedTab == ShellTab.Desktop && desktopSurfaceReady)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                GlassNavBar(
                    items = navItems(),
                    selectedIndex = selectedTab.ordinal,
                    onTabSelected = { index ->
                        ShellTab.values().getOrNull(index)?.let { selectTab(it) }
                    },
                )
            }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            ShellBackground()

            AnimatedContent(
                targetState = selectedTab,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                transitionSpec = {
                    fadeIn(animationSpec = tween(durationMillis = 180)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 120)) using
                        SizeTransform(clip = false)
                },
                label = "Shell destination",
            ) { tab ->
                when (tab) {
                    ShellTab.Start -> StartScreen(
                        state = startState,
                        onInstallOrOpenClick = {
                            selectTab(ShellTab.Linux)
                            onInstallOrOpenClick()
                        },
                        onUpdateSystemClick = onUpdateSystemClick?.let { cb ->
                            { selectTab(ShellTab.Linux); cb() }
                        },
                    )
                    ShellTab.Linux -> {
                        if (showInstaller) {
                            InstallerScreen(
                                state = installerState ?: InstallerUiState(),
                                onCancel = onCancelInstall,
                                onRetry = onRetryInstall,
                            )
                        } else {
                            TerminalScreen(
                                onClearClick = if (showTerminalClearButton) {
                                    onClearTerminal
                                } else {
                                    null
                                },
                                content = terminalContent,
                            )
                        }
                    }
                    ShellTab.Desktop -> DesktopScreen(
                        onKeyboardClick = onDesktopKeyboardClick,
                        onClipboardClick = onDesktopClipboardClick,
                        onFullscreenClick = onDesktopFullscreenClick,
                        onKillClick = onDesktopKillClick,
                        surfaceReady = desktopSurfaceReady,
                        desktopErrorMessage = desktopErrorMessage,
                        onDesktopRetryClick = onDesktopRetryClick,
                        desktopLaunchVisible = desktopLaunchVisible,
                        onDesktopLaunchClick = onDesktopLaunchClick,
                        desktopPendingText = desktopPendingText,
                        gpuDriver = desktopGpuDriver,
                        onGpuDriverChange = onDesktopGpuDriverChange,
                        installedDriverInfo = installedDriverInfo,
                        driverDownloadStatus = driverDownloadStatus,
                        driverBrowser = driverBrowser,
                        onOpenDriverBrowser = onOpenDriverBrowser,
                        onCloseDriverBrowser = onCloseDriverBrowser,
                        onDriverRepoPick = onDriverRepoPick,
                        onDriverRepoBack = onDriverRepoBack,
                        onDriverPick = onDriverPick,
                        surfaceContent = desktopSurfaceContent,
                    )
                    ShellTab.Settings -> SettingsScreen(
                        state = settingsState,
                        onStateChange = onSettingsChange,
                        onLicensesClick = onLicensesClick,
                        onThirdPartyNoticesClick = onThirdPartyNoticesClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun navItems(): List<GlassNavItem> = listOf(
    GlassNavItem(label = stringResource(R.string.shell_tab_start), icon = Icons.Filled.Home),
    GlassNavItem(label = stringResource(R.string.shell_tab_linux), icon = Icons.Filled.Terminal),
    GlassNavItem(label = stringResource(R.string.shell_tab_desktop), icon = Icons.Filled.DesktopWindows),
    GlassNavItem(label = stringResource(R.string.shell_tab_settings), icon = Icons.Filled.Settings),
)

/** Soft gradient backdrop with translucent colour blobs behind the glass. */
@Composable
private fun ShellBackground() {
    val topColor = MaterialTheme.colorScheme.background
    val bottomColor = MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(topColor, bottomColor),
                ),
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 48.dp, end = 24.dp)
                .size(300.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 32.dp, bottom = 120.dp)
                .size(260.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)),
        )
    }
}

@Preview(showBackground = true, name = "ArchBoxApp - start")
@Composable
private fun ArchBoxAppPreviewStart() {
    ArchBoxTheme {
        ArchBoxApp()
    }
}

@Preview(showBackground = true, name = "ArchBoxApp - linux (dark)")
@Composable
private fun ArchBoxAppPreviewLinuxDark() {
    ArchBoxTheme(darkTheme = true) {
        ArchBoxApp(
            startState = StartUiState(
                rootfsInstalled = true,
                rootfsSizeBytes = 1_240_000_000L,
                rootfsVersion = "2024.12.01",
            ),
            initialTab = ShellTab.Linux,
        )
    }
}

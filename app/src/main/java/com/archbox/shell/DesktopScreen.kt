package com.archbox.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassToolbarButton
import com.archbox.shell.theme.LocalGlassPalette
import com.archbox.shell.theme.liquidGlass

/**
 * Desktop destination. [surfaceContent] is the slot for the desktop surface
 * owned by the future desktop module (VNC / Wayland client view, …); the
 * shell draws a mock floating glass toolbar over it and reports taps via
 * the callbacks — it never talks to the desktop session itself.
 *
 * State UX (presentation only; [surfaceContent] stays composed underneath
 * the overlays so the host surface can still produce its first frame):
 * - [surfaceReady] `false`: pending overlay (spinner + "starting" text)
 *   and the toolbar is disabled.
 * - [desktopErrorMessage] non-`null`: timeout/failure overlay with the
 *   host-supplied message and a Retry button ([onDesktopRetryClick]);
 *   the toolbar is disabled.
 * - [surfaceReady] `true` and no error: surface visible, toolbar enabled
 *   (this is the default, so existing call sites behave as before).
 *
 * The new params sit before [surfaceContent] so it remains the last
 * (trailing-lambda) param; known call sites use named arguments.
 */
@Composable
fun DesktopScreen(
    modifier: Modifier = Modifier,
    title: String = "Desktop",
    subtitle: String = "Graphical Linux session",
    onKeyboardClick: () -> Unit = {},
    onClipboardClick: () -> Unit = {},
    onFullscreenClick: () -> Unit = {},
    onKillClick: () -> Unit = {},
    surfaceReady: Boolean = true,
    desktopErrorMessage: String? = null,
    onDesktopRetryClick: () -> Unit = {},
    desktopLaunchVisible: Boolean = false,
    onDesktopLaunchClick: () -> Unit = {},
    desktopPendingText: String? = null,
    gpuDriver: GpuDriver = GpuDriver.Auto,
    onGpuDriverChange: (GpuDriver) -> Unit = {},
    installedDriverInfo: List<String> = emptyList(),
    driverDownloadStatus: String? = null,
    driverBrowser: DriverBrowserUi = DriverBrowserUi(),
    onOpenDriverBrowser: () -> Unit = {},
    onCloseDriverBrowser: () -> Unit = {},
    onDriverRepoPick: (String) -> Unit = {},
    onDriverRepoBack: () -> Unit = {},
    onDriverPick: (com.archbox.desktop.turnip.DriverInfo) -> Unit = {},
    surfaceContent: @Composable () -> Unit = { DesktopPlaceholderContent() },
) {
    var showSettings by remember { mutableStateOf(false) }
    // Full-bleed desktop: no title block, no card window — the guest
    // surface fills the whole destination (toolbar and overlays float
    // over it). `title`/`subtitle` params are kept for source
    // compatibility with existing call sites and previews, but are not
    // rendered anymore.
    Box(modifier = modifier.fillMaxSize()) {
                surfaceContent()

                when {
                    desktopErrorMessage != null -> DesktopErrorContent(
                        message = desktopErrorMessage,
                        onRetryClick = onDesktopRetryClick,
                    )
                    desktopLaunchVisible -> DesktopLaunchContent(
                        onLaunchClick = onDesktopLaunchClick,
                        onSettingsClick = { showSettings = true },
                    )
                    !surfaceReady -> DesktopPendingContent(desktopPendingText)
                }

                if (showSettings && !driverBrowser.visible) {
                    DesktopSettingsDialog(
                        gpuDriver = gpuDriver,
                        onGpuDriverChange = onGpuDriverChange,
                        installedDriverInfo = installedDriverInfo,
                        driverDownloadStatus = driverDownloadStatus,
                        onDownloadDriverClick = onOpenDriverBrowser,
                        onDismiss = { showSettings = false },
                    )
                }
                if (driverBrowser.visible) {
                    DriverBrowserDialog(
                        state = driverBrowser,
                        onRepoPick = onDriverRepoPick,
                        onBack = onDriverRepoBack,
                        onDriverPick = onDriverPick,
                        onDismiss = onCloseDriverBrowser,
                    )
                }
    }
}

/** Driver browser (CronyX DriverResolver flow): repository list -> its zip drivers -> download. */
@Composable
private fun DriverBrowserDialog(
    state: DriverBrowserUi,
    onRepoPick: (String) -> Unit,
    onBack: () -> Unit,
    onDriverPick: (com.archbox.desktop.turnip.DriverInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = if (state.selectedRepo == null) {
                    stringResource(R.string.shell_desktop_drivers_repo_title)
                } else {
                    state.selectedRepo ?: ""
                },
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (state.selectedRepo == null) {
                    state.repos.forEach { repo ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !state.busy) { onRepoPick(repo.id) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = repo.title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                } else {
                    if (state.busy && state.drivers.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.size(8.dp))
                            Text("Загрузка списка…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    state.drivers.forEach { drv ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !state.busy) { onDriverPick(drv) }
                                .padding(vertical = 8.dp),
                        ) {
                            Column {
                                Text(
                                    text = drv.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "${drv.version} · ${(drv.size / 1048576.0).let { String.format("%.1f", it) }} MB",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                state.status?.let { status ->
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            if (state.selectedRepo != null) {
                androidx.compose.material3.TextButton(onClick = onBack, enabled = !state.busy) {
                    Text(stringResource(R.string.shell_desktop_drivers_back))
                }
            }
            androidx.compose.material3.TextButton(onClick = onDismiss, enabled = !state.busy) {
                Text(stringResource(R.string.shell_desktop_settings_close))
            }
        },
    )
}

/** Idle-state system settings: GPU driver used by the embedded Wayland compositor. */
@Composable
private fun DesktopSettingsDialog(
    gpuDriver: GpuDriver,
    onGpuDriverChange: (GpuDriver) -> Unit,
    installedDriverInfo: List<String>,
    driverDownloadStatus: String?,
    onDownloadDriverClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.shell_desktop_settings_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = stringResource(R.string.shell_desktop_settings_gpu_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                listOf(
                    GpuDriver.Auto to R.string.shell_desktop_settings_gpu_auto,
                    GpuDriver.Turnip to R.string.shell_desktop_settings_gpu_turnip,
                    GpuDriver.Software to R.string.shell_desktop_settings_gpu_software,
                ).forEach { (driver, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onGpuDriverChange(driver) }
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.RadioButton(
                            selected = gpuDriver == driver,
                            onClick = { onGpuDriverChange(driver) },
                        )
                        Text(
                            text = stringResource(label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                Spacer(modifier = Modifier.size(6.dp))
                Text(
                    text = stringResource(R.string.shell_desktop_settings_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.size(10.dp))
                Text(
                    text = stringResource(R.string.shell_desktop_drivers_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (installedDriverInfo.isEmpty()) {
                    Text(
                        text = stringResource(R.string.shell_desktop_drivers_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    installedDriverInfo.forEach { line ->
                        Text(
                            text = "• $line",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                driverDownloadStatus?.let { status ->
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(modifier = Modifier.size(8.dp))
                GlassButton(
                    text = stringResource(R.string.shell_desktop_drivers_download),
                    onClick = onDownloadDriverClick,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.shell_desktop_settings_close))
            }
        },
    )
}

/**
 * Floating glass toolbar mock for the desktop surface. The desktop module
 * may replace this later; until then the host app reacts to the callbacks.
 *
 * [enabled] `false` dims the toolbar and turns every tap into a no-op
 * (`GlassToolbarButton` has no enabled param of its own, so the guard
 * lives here). Appended after [modifier] with a `true` default.
 */
@Composable
fun DesktopGlassToolbar(
    onKeyboardClick: () -> Unit,
    onClipboardClick: () -> Unit,
    onFullscreenClick: () -> Unit,
    onKillClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = LocalGlassPalette.current
    val disabledClick: () -> Unit = {}
    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.38f)
            .liquidGlass(corner = 999.dp, containerColor = palette.strongContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        GlassToolbarButton(
            icon = Icons.Filled.Keyboard,
            label = stringResource(R.string.shell_desktop_toolbar_keys),
            onClick = if (enabled) onKeyboardClick else disabledClick,
            modifier = Modifier.weight(1f),
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.ContentPaste,
            label = stringResource(R.string.shell_desktop_toolbar_paste),
            onClick = if (enabled) onClipboardClick else disabledClick,
            modifier = Modifier.weight(1f),
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.Fullscreen,
            label = stringResource(R.string.shell_desktop_toolbar_fullscreen),
            onClick = if (enabled) onFullscreenClick else disabledClick,
            modifier = Modifier.weight(1f),
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.PowerSettingsNew,
            label = stringResource(R.string.shell_desktop_toolbar_kill),
            onClick = if (enabled) onKillClick else disabledClick,
            modifier = Modifier.weight(1f),
            tint = MaterialTheme.colorScheme.error,
        )
    }
}

/** First-frame pending state, drawn over the (already composed) surface. */
@Composable
private fun DesktopPendingContent(pendingText: String? = null, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.6f))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = pendingText ?: stringResource(R.string.shell_state_desktop_starting),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Timeout/failure state, drawn over the surface; Retry is host-handled. */
@Composable
private fun DesktopErrorContent(
    message: String,
    onRetryClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.75f))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Error,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = stringResource(R.string.shell_state_desktop_failed_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(16.dp))
        GlassButton(
            text = stringResource(R.string.shell_state_desktop_retry_button),
            onClick = onRetryClick,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Refresh,
        )
    }
}

/** Idle state: guest desktop not started yet; the Launch button starts it. */
@Composable
private fun DesktopLaunchContent(
    onLaunchClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.75f))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = stringResource(R.string.shell_desktop_launch_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = stringResource(R.string.shell_desktop_launch_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(16.dp))
        GlassButton(
            text = stringResource(R.string.shell_desktop_launch_button),
            onClick = onLaunchClick,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.PlayArrow,
        )
        Spacer(modifier = Modifier.size(10.dp))
        GlassButton(
            text = stringResource(R.string.shell_desktop_settings_button),
            onClick = onSettingsClick,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Login gate shown after the guest compositor starts, before the desktop is revealed. */
@Composable
private fun DesktopLoginContent(
    onLoginClick: () -> Unit,
    onCancelClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var password by remember { mutableStateOf("") }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.85f))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.AccountCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = "archbox",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = stringResource(R.string.shell_desktop_login_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(16.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text(stringResource(R.string.shell_desktop_login_password_label)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.size(16.dp))
        GlassButton(
            text = stringResource(R.string.shell_desktop_login_button),
            onClick = onLoginClick,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Login,
        )
        Spacer(modifier = Modifier.size(8.dp))
        GlassButton(
            text = stringResource(R.string.shell_desktop_login_cancel),
            onClick = onCancelClick,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ToolbarDivider() {
    val palette = LocalGlassPalette.current
    Box(
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .width(1.dp)
            .height(28.dp)
            .background(palette.border, RoundedCornerShape(999.dp)),
    )
}

/** Shown until the desktop module provides a real surface. */
@Composable
fun DesktopPlaceholderContent(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.DesktopWindows,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = stringResource(R.string.shell_desktop_placeholder_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = stringResource(R.string.shell_desktop_placeholder_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Preview(showBackground = true, name = "Desktop placeholder")
@Composable
private fun DesktopScreenPreview() {
    ArchBoxTheme {
        DesktopScreen()
    }
}

@Preview(showBackground = true, name = "Desktop - pending first frame")
@Composable
private fun DesktopScreenPreviewPending() {
    ArchBoxTheme {
        DesktopScreen(surfaceReady = false)
    }
}

@Preview(showBackground = true, name = "Desktop - failed to start")
@Composable
private fun DesktopScreenPreviewError() {
    ArchBoxTheme {
        DesktopScreen(
            desktopErrorMessage = "Timed out waiting for the first desktop frame.",
            onDesktopRetryClick = {},
        )
    }
}

@Preview(showBackground = true, name = "Desktop placeholder (dark)")
@Composable
private fun DesktopScreenPreviewDark() {
    ArchBoxTheme(darkTheme = true) {
        DesktopScreen()
    }
}

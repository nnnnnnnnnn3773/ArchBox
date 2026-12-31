package com.archbox.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassCard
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
    surfaceContent: @Composable () -> Unit = { DesktopPlaceholderContent() },
) {
    // Keep the String defaults for API compatibility; localize the known
    // EN defaults at display time (custom titles pass through unchanged).
    val resolvedTitle =
        if (title == "Desktop") stringResource(R.string.shell_desktop_title) else title
    val resolvedSubtitle =
        if (subtitle == "Graphical Linux session") {
            stringResource(R.string.shell_desktop_subtitle)
        } else {
            subtitle
        }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text(
                text = resolvedTitle,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = resolvedSubtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = 0.dp,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                surfaceContent()

                when {
                    desktopErrorMessage != null -> DesktopErrorContent(
                        message = desktopErrorMessage,
                        onRetryClick = onDesktopRetryClick,
                    )
                    desktopLaunchVisible -> DesktopLaunchContent(
                        onLaunchClick = onDesktopLaunchClick,
                    )
                    !surfaceReady -> DesktopPendingContent()
                }

                DesktopGlassToolbar(
                    onKeyboardClick = onKeyboardClick,
                    onClipboardClick = onClipboardClick,
                    onFullscreenClick = onFullscreenClick,
                    onKillClick = onKillClick,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                    enabled = surfaceReady && desktopErrorMessage == null && !desktopLaunchVisible,
                )
            }
        }
    }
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
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.ContentPaste,
            label = stringResource(R.string.shell_desktop_toolbar_paste),
            onClick = if (enabled) onClipboardClick else disabledClick,
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.Fullscreen,
            label = stringResource(R.string.shell_desktop_toolbar_fullscreen),
            onClick = if (enabled) onFullscreenClick else disabledClick,
        )
        ToolbarDivider()
        GlassToolbarButton(
            icon = Icons.Filled.PowerSettingsNew,
            label = stringResource(R.string.shell_desktop_toolbar_kill),
            onClick = if (enabled) onKillClick else disabledClick,
            tint = MaterialTheme.colorScheme.error,
        )
    }
}

/** First-frame pending state, drawn over the (already composed) surface. */
@Composable
private fun DesktopPendingContent(modifier: Modifier = Modifier) {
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
            text = stringResource(R.string.shell_state_desktop_starting),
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

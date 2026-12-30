package com.archbox.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassCard

/**
 * Placeholder host for the terminal view owned by the future terminal
 * module. The host module supplies [content] (typically its own terminal
 * composable); this screen only provides the chrome: header and a bounded
 * glass surface to fill.
 *
 * Important: [content] is disposed when the user leaves the Linux tab
 * (navigation swaps destinations). The terminal module should therefore
 * keep session state outside the composable (ViewModel / store) and rebind
 * it when composed again. See README-INTEGRATION.md.
 *
 * Exited state (presentation only): when the host passes a non-`null`
 * [terminalExitCode], a banner above the terminal shows the
 * session-ended text with the exit code plus a Restart button
 * ([onTerminalRestartClick]); the terminal [content] stays composed so
 * its final output remains visible. Both new params sit before [content]
 * so it remains the last (trailing-lambda) param and existing named
 * call sites are unaffected.
 */
@Composable
fun TerminalScreen(
    modifier: Modifier = Modifier,
    title: String = "Linux terminal",
    subtitle: String = "Arch Linux · rootfs",
    onClearClick: (() -> Unit)? = null,
    terminalExitCode: Int? = null,
    onTerminalRestartClick: () -> Unit = {},
    content: @Composable () -> Unit = { TerminalPlaceholderContent() },
) {
    // Keep the String defaults for API compatibility; localize the known
    // EN defaults at display time (custom titles pass through unchanged).
    val resolvedTitle =
        if (title == "Linux terminal") stringResource(R.string.shell_terminal_title) else title
    val resolvedSubtitle =
        if (subtitle == "Arch Linux · rootfs") {
            stringResource(R.string.shell_terminal_subtitle)
        } else {
            subtitle
        }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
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
            if (onClearClick != null) {
                IconButton(onClick = onClearClick) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.shell_terminal_clear_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        if (terminalExitCode != null) {
            TerminalExitedBanner(
                exitCode = terminalExitCode,
                onRestartClick = onTerminalRestartClick,
            )
        }

        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = 12.dp,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                content()
            }
        }
    }
}

/** Session-exited banner: ended text with the exit code plus Restart. */
@Composable
private fun TerminalExitedBanner(
    exitCode: Int,
    onRestartClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.shell_state_terminal_exited, exitCode),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            GlassButton(
                text = stringResource(R.string.shell_state_terminal_restart_button),
                onClick = onRestartClick,
                icon = Icons.Filled.Refresh,
            )
        }
    }
}

/** Shown until the terminal module provides a real terminal view. */
@Composable
fun TerminalPlaceholderContent(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(
            text = stringResource(R.string.shell_terminal_placeholder_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = stringResource(R.string.shell_terminal_placeholder_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Preview(showBackground = true, name = "Terminal - session exited")
@Composable
private fun TerminalScreenPreviewExited() {
    ArchBoxTheme {
        TerminalScreen(
            onClearClick = {},
            terminalExitCode = 0,
            onTerminalRestartClick = {},
        )
    }
}

@Preview(showBackground = true, name = "Terminal placeholder")
@Composable
private fun TerminalScreenPreview() {
    ArchBoxTheme {
        TerminalScreen(onClearClick = {})
    }
}

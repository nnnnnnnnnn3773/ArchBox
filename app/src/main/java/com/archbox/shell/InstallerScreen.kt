package com.archbox.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassCard

/**
 * Installer destination. Purely presentational: the host maps its installer
 * engine onto [InstallerUiState] and reacts to [onCancel] / [onRetry].
 *
 * State UX (presentation only, engine logic unchanged):
 * - Idle ([state] `null` or [InstallerPhase.Idle]): "Ready to install"
 *   headline plus a big in-screen Install button ([onInstallClick], which
 *   defaults to [onRetry] so existing wiring starts the install).
 * - Downloading / Verifying / Extracting: headline, big `%`, determinate or
 *   indeterminate progress bar, downloaded/total + speed rows (download),
 *   step list, and a Cancel button.
 * - Error: error card with a prominent full-width Retry button ([onRetry]).
 * - Done: large check plus an "Open Linux" button ([onOpenLinuxClick]);
 *   the host should switch to the terminal destination when it fires.
 *
 * New params are appended after [modifier] so existing positional call
 * sites keep their argument order; all of them have defaults.
 */
@Composable
fun InstallerScreen(
    state: InstallerUiState? = null,
    onCancel: () -> Unit = {},
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier,
    onInstallClick: () -> Unit = onRetry,
    onOpenLinuxClick: () -> Unit = {},
) {
    val effectiveState = state ?: InstallerUiState()
    val effectiveProgress = effectiveProgress(effectiveState)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = headlineFor(effectiveState.phase),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = subtitleFor(effectiveState.phase),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (effectiveState.phase == InstallerPhase.Idle) {
            GlassButton(
                text = stringResource(R.string.shell_state_installer_install_button),
                onClick = onInstallClick,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Download,
            )
        }

        if (effectiveState.isDone) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(48.dp),
                )
            }
            GlassButton(
                text = stringResource(R.string.shell_state_installer_open_linux_button),
                onClick = onOpenLinuxClick,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Terminal,
            )
        }

        if (effectiveState.isActive || effectiveState.isDone) {
            Text(
                text = if (effectiveState.phase == InstallerPhase.Extracting) {
                    stringResource(
                        R.string.shell_installer_extract_stats_format,
                        effectiveState.extractedEntries,
                        formatBytes(effectiveState.extractedBytes),
                    )
                } else {
                    stringResource(
                        R.string.shell_installer_percent_format,
                        (effectiveProgress * 100).toInt(),
                    )
                },
                style = MaterialTheme.typography.displayLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }

        ProgressBar(state = effectiveState, progress = effectiveProgress)

        StatsCard(state = effectiveState)

        if (effectiveState.isError) {
            ErrorCard(message = effectiveState.errorMessage, onRetry = onRetry)
        }

        StepsCard(steps = effectiveState.steps)

        if (effectiveState.isActive) {
            GlassButton(
                text = stringResource(R.string.shell_installer_cancel),
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Close,
            )
        }
    }
}

@Composable
private fun ProgressBar(state: InstallerUiState, progress: Float) {
    val showDeterminate = state.phase == InstallerPhase.Downloading ||
        state.isDone
    if (showDeterminate) {
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape),
        )
    } else if (state.isActive) {
        // Verifying has no meaningful percentage: indeterminate bar.
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape),
        )
    }
}

@Composable
private fun StatsCard(state: InstallerUiState) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = stringResource(R.string.shell_installer_progress_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            StatRow(
                label = stringResource(R.string.shell_installer_phase_label),
                value = phaseLabel(state.phase),
            )
            if (state.phase == InstallerPhase.Extracting) {
                StatRow(
                    label = stringResource(R.string.shell_installer_extracted_label),
                    value = formatBytes(state.extractedBytes),
                )
                StatRow(
                    label = stringResource(R.string.shell_installer_files_label),
                    value = state.extractedEntries.toString(),
                )
            } else if (state.phase == InstallerPhase.Downloading ||
                state.downloadedBytes > 0L ||
                state.totalBytes != null
            ) {
                val total = state.totalBytes
                StatRow(
                    label = stringResource(R.string.shell_installer_downloaded_label),
                    value = if (total != null) {
                        stringResource(
                            R.string.shell_installer_downloaded_of_format,
                            formatBytes(state.downloadedBytes),
                            formatBytes(total),
                        )
                    } else {
                        formatBytes(state.downloadedBytes)
                    },
                )
                StatRow(
                    label = stringResource(R.string.shell_installer_speed_label),
                    value = formatBytesPerSecond(state.downloadSpeedBytesPerSecond),
                )
                val speed = state.downloadSpeedBytesPerSecond
                if (total != null && speed != null && speed > 0L && total > state.downloadedBytes) {
                    val etaSeconds = (total - state.downloadedBytes) / speed
                    StatRow(
                        label = stringResource(R.string.shell_installer_eta_label),
                        value = stringResource(R.string.shell_installer_eta_value_format, etaSeconds),
                    )
                }
            }
        }
    }
}

private val defaultStepLabelsEn = listOf("Download rootfs", "Verify checksum", "Extract rootfs")

/**
 * The default step labels come from the non-Composable
 * [defaultInstallerStepsFor]; localize those known EN defaults at display
 * time. Host-supplied custom labels pass through unchanged.
 */
@Composable
private fun localizedStepLabel(step: InstallerStep, index: Int): String {
    if (step.label !in defaultStepLabelsEn || index !in 0..2) return step.label
    return stringResource(
        when (index) {
            0 -> R.string.shell_installer_step_download
            1 -> R.string.shell_installer_step_verify
            else -> R.string.shell_installer_step_extract
        },
    )
}

@Composable
private fun StepsCard(steps: List<InstallerStep>) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = stringResource(R.string.shell_installer_steps_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            steps.forEachIndexed { index, step ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StepIcon(stepState = step.state)
                    Text(
                        text = localizedStepLabel(step, index),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (step.state == InstallerStepState.Active) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        color = when (step.state) {
                            InstallerStepState.Failed ->
                                MaterialTheme.colorScheme.error
                            InstallerStepState.Pending ->
                                MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StepIcon(stepState: InstallerStepState) {
    Box(
        modifier = Modifier.size(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (stepState) {
            InstallerStepState.Done -> Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = stringResource(R.string.shell_installer_cd_done),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            InstallerStepState.Active -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
            InstallerStepState.Failed -> Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = stringResource(R.string.shell_installer_cd_failed),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(22.dp),
            )
            InstallerStepState.Pending -> Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
            )
        }
    }
}

@Composable
private fun ErrorCard(message: String?, onRetry: () -> Unit) {
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Error,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.shell_installer_error_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                text = message ?: stringResource(R.string.shell_installer_error_default),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            GlassButton(
                text = stringResource(R.string.shell_installer_retry),
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Refresh,
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun effectiveProgress(state: InstallerUiState): Float {
    if (state.isDone) return 1f
    val total = state.totalBytes
    if (state.phase == InstallerPhase.Downloading && total != null && total > 0L) {
        return (state.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }
    return state.progress.coerceIn(0f, 1f)
}

@Composable
private fun headlineFor(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle -> stringResource(R.string.shell_installer_headline_idle)
    InstallerPhase.Downloading -> stringResource(R.string.shell_installer_headline_downloading)
    InstallerPhase.Verifying -> stringResource(R.string.shell_installer_headline_verifying)
    InstallerPhase.Extracting -> stringResource(R.string.shell_installer_headline_extracting)
    InstallerPhase.Done -> stringResource(R.string.shell_installer_headline_done)
    InstallerPhase.Error -> stringResource(R.string.shell_installer_headline_error)
}

@Composable
private fun subtitleFor(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle -> stringResource(R.string.shell_installer_subtitle_idle)
    InstallerPhase.Downloading -> stringResource(R.string.shell_installer_subtitle_downloading)
    InstallerPhase.Verifying -> stringResource(R.string.shell_installer_subtitle_verifying)
    InstallerPhase.Extracting -> stringResource(R.string.shell_installer_subtitle_extracting)
    InstallerPhase.Done -> stringResource(R.string.shell_installer_subtitle_done)
    InstallerPhase.Error -> stringResource(R.string.shell_installer_subtitle_error)
}

@Composable
private fun phaseLabel(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle -> stringResource(R.string.shell_installer_phase_ready)
    InstallerPhase.Downloading -> stringResource(R.string.shell_installer_phase_downloading)
    InstallerPhase.Verifying -> stringResource(R.string.shell_installer_phase_verifying)
    InstallerPhase.Extracting -> stringResource(R.string.shell_installer_phase_extracting)
    InstallerPhase.Done -> stringResource(R.string.shell_installer_phase_done)
    InstallerPhase.Error -> stringResource(R.string.shell_installer_phase_error)
}

@Preview(showBackground = true, name = "Installer - idle (ready to install)")
@Composable
private fun InstallerScreenPreviewIdle() {
    ArchBoxTheme {
        InstallerScreen(state = InstallerUiState(phase = InstallerPhase.Idle))
    }
}

@Preview(showBackground = true, name = "Installer - done")
@Composable
private fun InstallerScreenPreviewDone() {
    ArchBoxTheme {
        InstallerScreen(
            state = InstallerUiState(phase = InstallerPhase.Done),
            onOpenLinuxClick = {},
        )
    }
}

@Preview(showBackground = true, name = "Installer - downloading")
@Composable
private fun InstallerScreenPreviewDownloading() {
    ArchBoxTheme {
        InstallerScreen(
            state = InstallerUiState(
                phase = InstallerPhase.Downloading,
                downloadedBytes = 420L * 1024L * 1024L,
                totalBytes = 900L * 1024L * 1024L,
                downloadSpeedBytesPerSecond = 8L * 1024L * 1024L,
            ),
            onCancel = {},
        )
    }
}

@Preview(showBackground = true, name = "Installer - error (dark)")
@Composable
private fun InstallerScreenPreviewError() {
    ArchBoxTheme(darkTheme = true) {
        InstallerScreen(
            state = InstallerUiState(
                phase = InstallerPhase.Error,
                errorMessage = "Checksum mismatch. The download may be corrupted.",
                failedStepIndex = 1,
                steps = defaultInstallerStepsFor(InstallerPhase.Error, failedStepIndex = 1),
            ),
            onRetry = {},
        )
    }
}

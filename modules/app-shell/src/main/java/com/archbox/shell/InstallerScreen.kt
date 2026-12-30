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
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassCard

/**
 * Installer destination. Purely presentational: the host maps its installer
 * engine onto [InstallerUiState] and reacts to [onCancel] / [onRetry].
 */
@Composable
fun InstallerScreen(
    state: InstallerUiState,
    onCancel: () -> Unit = {},
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val effectiveProgress = effectiveProgress(state)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = headlineFor(state.phase),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = subtitleFor(state.phase),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.isActive || state.isDone) {
            Text(
                text = "${(effectiveProgress * 100).toInt()}%",
                style = MaterialTheme.typography.displayLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }

        ProgressBar(state = state, progress = effectiveProgress)

        StatsCard(state = state)

        if (state.isError) {
            ErrorCard(message = state.errorMessage, onRetry = onRetry)
        }

        StepsCard(steps = state.steps)

        if (state.isActive) {
            GlassButton(
                text = "Cancel install",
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
        state.phase == InstallerPhase.Extracting ||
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
                text = "Progress",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            StatRow(label = "Phase", value = phaseLabel(state.phase))
            if (state.phase == InstallerPhase.Downloading ||
                state.downloadedBytes > 0L ||
                state.totalBytes != null
            ) {
                val total = state.totalBytes
                StatRow(
                    label = "Downloaded",
                    value = if (total != null) {
                        "${formatBytes(state.downloadedBytes)} of ${formatBytes(total)}"
                    } else {
                        formatBytes(state.downloadedBytes)
                    },
                )
                StatRow(
                    label = "Speed",
                    value = formatBytesPerSecond(state.downloadSpeedBytesPerSecond),
                )
            }
        }
    }
}

@Composable
private fun StepsCard(steps: List<InstallerStep>) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = "Steps",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            steps.forEach { step ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StepIcon(stepState = step.state)
                    Text(
                        text = step.label,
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
                contentDescription = "Done",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            InstallerStepState.Active -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
            InstallerStepState.Failed -> Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = "Failed",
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
                    text = "Install failed",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                text = message ?: "Something went wrong while installing Linux.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            GlassButton(
                text = "Retry install",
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

private fun headlineFor(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle -> "Install Linux"
    InstallerPhase.Downloading -> "Downloading Linux"
    InstallerPhase.Verifying -> "Verifying download"
    InstallerPhase.Extracting -> "Extracting Linux"
    InstallerPhase.Done -> "Linux is ready"
    InstallerPhase.Error -> "Install failed"
}

private fun subtitleFor(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle ->
        "Press Install on the start screen to begin. This only happens once."
    InstallerPhase.Downloading ->
        "Keep ArchBox open while the rootfs downloads."
    InstallerPhase.Verifying ->
        "Checking the download against its checksum."
    InstallerPhase.Extracting ->
        "Unpacking the root filesystem. This can take a few minutes."
    InstallerPhase.Done ->
        "Open the Linux tab to start using your terminal."
    InstallerPhase.Error ->
        "Nothing was changed on your device. You can try again."
}

private fun phaseLabel(phase: InstallerPhase): String = when (phase) {
    InstallerPhase.Idle -> "Ready"
    InstallerPhase.Downloading -> "Downloading"
    InstallerPhase.Verifying -> "Verifying"
    InstallerPhase.Extracting -> "Extracting"
    InstallerPhase.Done -> "Done"
    InstallerPhase.Error -> "Error"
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

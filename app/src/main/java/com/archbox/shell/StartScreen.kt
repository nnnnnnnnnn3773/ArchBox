package com.archbox.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassButton
import com.archbox.shell.theme.GlassCard

/**
 * Start destination: app title, device info, rootfs status and the primary
 * Install/Open action. Stateless — the host feeds [state] and handles
 * [onInstallOrOpenClick] (typically: switch to the Linux tab).
 */
@Composable
fun StartScreen(
    onInstallOrOpenClick: () -> Unit,
    modifier: Modifier = Modifier,
    state: StartUiState = StartUiState(),
    onUpdateSystemClick: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(R.string.shell_start_eyebrow),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(R.string.shell_start_title),
            style = MaterialTheme.typography.displayLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = stringResource(R.string.shell_start_tagline),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(8.dp))

        DeviceInfoCard(state = state)

        RootfsStatusCard(state = state)

        if (state.rootfsInstalled && state.installedComponents.isNotEmpty()) {
            ComponentsCard(state = state)
        }

        val showUpdateAsPrimary = state.rootfsInstalled &&
            state.rootfsUpdateAvailable &&
            onUpdateSystemClick != null
        GlassButton(
            text = stringResource(
                when {
                    showUpdateAsPrimary -> R.string.shell_start_update_button
                    state.rootfsInstalled -> R.string.shell_start_primary_open
                    else -> R.string.shell_start_primary_install
                },
            ),
            onClick = if (showUpdateAsPrimary) onUpdateSystemClick!! else onInstallOrOpenClick,
            modifier = Modifier.fillMaxWidth(),
            icon = if (showUpdateAsPrimary || !state.rootfsInstalled) {
                Icons.Filled.Download
            } else {
                Icons.Filled.Terminal
            },
        )

        if (showUpdateAsPrimary) {
            Text(
                text = stringResource(R.string.shell_start_update_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            GlassButton(
                text = stringResource(R.string.shell_start_primary_open),
                onClick = onInstallOrOpenClick,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Terminal,
            )
        }

        Text(
            text = if (state.rootfsInstalled) {
                stringResource(R.string.shell_start_note_installed)
            } else {
                stringResource(R.string.shell_start_note_not_installed)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!state.rootfsInstalled) {
            Text(
                text = stringResource(R.string.shell_state_start_storage_explainer),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DeviceInfoCard(state: StartUiState) {
    // "Unknown"/"Unknown device" fallbacks come from the non-Composable
    // StartUiState defaults; localize those known defaults at display time
    // (host-supplied values pass through unchanged).
    val unknownText = stringResource(R.string.shell_unknown)
    val unknownDeviceText = stringResource(R.string.shell_unknown_device)
    val androidVersionText = stringResource(
        R.string.shell_start_android_version,
        if (state.androidVersion == "Unknown") unknownText else state.androidVersion,
        state.androidSdk,
    )
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(
                icon = Icons.Filled.Smartphone,
                title = stringResource(R.string.shell_start_device_title),
            )
            InfoRow(
                label = stringResource(R.string.shell_start_device_model),
                value = if (state.deviceModel == "Unknown device") {
                    unknownDeviceText
                } else {
                    state.deviceModel
                },
            )
            InfoRow(
                label = stringResource(R.string.shell_start_device_android),
                value = androidVersionText,
            )
            InfoRow(
                label = stringResource(R.string.shell_start_device_architecture),
                value = if (state.abi == "Unknown") unknownText else state.abi,
            )
        }
    }
}

@Composable
private fun RootfsStatusCard(state: StartUiState) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.rootfsInstalled) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.shell_start_system_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            InfoRow(
                label = stringResource(R.string.shell_start_status_label),
                value = if (state.rootfsInstalled) {
                    stringResource(R.string.shell_start_status_installed)
                } else {
                    stringResource(R.string.shell_start_status_not_installed)
                },
            )
            if (state.rootfsInstalled) {
                InfoRow(
                    label = stringResource(R.string.shell_start_size_label),
                    value = state.rootfsSizeBytes?.let { formatBytes(it) }
                        ?: stringResource(R.string.shell_unknown),
                )
                InfoRow(
                    label = stringResource(R.string.shell_start_version_label),
                    value = state.rootfsVersion ?: stringResource(R.string.shell_unknown),
                )
            } else {
                Text(
                    text = stringResource(R.string.shell_start_no_system),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ComponentsCard(state: StartUiState) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.shell_start_components_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            state.installedComponents.forEach { component ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (component.present) {
                            Icons.Filled.CheckCircle
                        } else {
                            Icons.Filled.Close
                        },
                        contentDescription = null,
                        tint = if (component.present) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = component.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            state.installedPackageCount?.let { count ->
                Text(
                    text = stringResource(R.string.shell_start_package_count_format, count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CardHeader(icon: ImageVector, title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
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

@Preview(showBackground = true, name = "Start - not installed")
@Composable
private fun StartScreenPreviewNotInstalled() {
    ArchBoxTheme {
        StartScreen(
            onInstallOrOpenClick = {},
            state = StartUiState(
                rootfsInstalled = false,
                deviceModel = "Pixel 8",
                androidVersion = "15",
                androidSdk = 35,
                abi = "arm64-v8a",
            ),
        )
    }
}

@Preview(showBackground = true, name = "Start - installed (dark)")
@Composable
private fun StartScreenPreviewInstalledDark() {
    ArchBoxTheme(darkTheme = true) {
        StartScreen(
            onInstallOrOpenClick = {},
            state = StartUiState(
                rootfsInstalled = true,
                rootfsSizeBytes = 1_240_000_000L,
                rootfsVersion = "2024.12.01",
                deviceModel = "Pixel 8",
                androidVersion = "15",
                androidSdk = 35,
                abi = "arm64-v8a",
            ),
        )
    }
}

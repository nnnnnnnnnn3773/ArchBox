package com.archbox.shell

import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.shell.theme.GlassCard
import com.archbox.shell.theme.GlassSegmentedControl
import java.util.Locale
import kotlin.math.roundToInt

/** Visual range of the screen-scale slider, in multiples of the native resolution. */
val SCREEN_SCALE_RANGE: ClosedFloatingPointRange<Float> = 0.75f..1.5f

/**
 * Settings destination. Fully controlled: the host owns [state] and
 * persistence, and receives every change through [onStateChange].
 * License rows only fire callbacks — opening them (dialog, activity,
 * WebView, …) is the host's job.
 */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onStateChange: (SettingsUiState) -> Unit,
    modifier: Modifier = Modifier,
    onLicensesClick: () -> Unit = {},
    onThirdPartyNoticesClick: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.shell_settings_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )

        // Edition ---------------------------------------------------------
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle(text = stringResource(R.string.shell_settings_edition_title))
                val editionLabels = mapOf(
                    Edition.Full to stringResource(R.string.shell_settings_edition_full),
                    Edition.Lite to stringResource(R.string.shell_settings_edition_lite),
                )
                GlassSegmentedControl(
                    options = listOf(Edition.Full, Edition.Lite),
                    selected = state.edition,
                    onOptionSelected = { edition ->
                        onStateChange(state.copy(edition = edition))
                    },
                    label = { edition -> editionLabels.getValue(edition) },
                )
                Text(
                    text = editionDescription(state.edition),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // GPU driver --------------------------------------------------------
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle(text = stringResource(R.string.shell_settings_gpu_title))
                val gpuDriverLabels = mapOf(
                    GpuDriver.Auto to stringResource(R.string.shell_settings_gpu_auto),
                    GpuDriver.Turnip to stringResource(R.string.shell_settings_gpu_turnip),
                    GpuDriver.Software to stringResource(R.string.shell_settings_gpu_software),
                )
                GlassSegmentedControl(
                    options = listOf(GpuDriver.Auto, GpuDriver.Turnip, GpuDriver.Software),
                    selected = state.gpuDriver,
                    onOptionSelected = { driver ->
                        onStateChange(state.copy(gpuDriver = driver))
                    },
                    label = { driver -> gpuDriverLabels.getValue(driver) },
                )
                Text(
                    text = gpuDriverDescription(state.gpuDriver),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Screen scale ------------------------------------------------------
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle(text = stringResource(R.string.shell_settings_screen_scale_title))
                    Text(
                        text = formatScale(state.screenScale),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Slider(
                    value = state.screenScale.coerceIn(SCREEN_SCALE_RANGE),
                    onValueChange = { scale ->
                        onStateChange(state.copy(screenScale = scale))
                    },
                    valueRange = SCREEN_SCALE_RANGE,
                    steps = 14,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                )
                Text(
                    text = stringResource(R.string.shell_settings_screen_scale_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Language ------------------------------------------------------------
        // Real setting (m2-settings-lang): segmented control bound to
        // state.language. Unlike edition/gpuDriver, changing it makes the
        // host persist the choice and recreate the activity (see
        // MainActivityHost / SettingsLanguageStore in com.archbox.host) —
        // this screen itself only reports via onStateChange, as before.
        // Labels are stringResource() calls resolved here because
        // GlassSegmentedControl's `label` lambda is not @Composable.
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Language,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(22.dp),
                    )
                    SectionTitle(text = stringResource(R.string.shell_language_section))
                }
                val systemLabel = stringResource(R.string.shell_language_system)
                val russianLabel = stringResource(R.string.shell_language_russian)
                val englishLabel = stringResource(R.string.shell_language_english)
                GlassSegmentedControl(
                    options = listOf(AppLanguage.SYSTEM, AppLanguage.RUSSIAN, AppLanguage.ENGLISH),
                    selected = state.language,
                    onOptionSelected = { language ->
                        onStateChange(state.copy(language = language))
                    },
                    label = { language ->
                        when (language) {
                            AppLanguage.SYSTEM -> systemLabel
                            AppLanguage.RUSSIAN -> russianLabel
                            AppLanguage.ENGLISH -> englishLabel
                        }
                    },
                )
                Text(
                    text = stringResource(R.string.shell_language_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Links ---------------------------------------------------------------
        GlassCard(modifier = Modifier.fillMaxWidth(), contentPadding = 8.dp) {
            Column {
                LinkRow(
                    label = stringResource(R.string.shell_settings_licenses_label),
                    subtitle = stringResource(R.string.shell_settings_licenses_subtitle),
                    onClick = onLicensesClick,
                )
                LinkRow(
                    label = stringResource(R.string.shell_settings_third_party_label),
                    subtitle = stringResource(R.string.shell_settings_third_party_subtitle),
                    onClick = onThirdPartyNoticesClick,
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun LinkRow(label: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun editionDescription(edition: Edition): String = stringResource(
    when (edition) {
        Edition.Full -> R.string.shell_settings_edition_full_desc
        Edition.Lite -> R.string.shell_settings_edition_lite_desc
    },
)

@Composable
private fun gpuDriverDescription(driver: GpuDriver): String = stringResource(
    when (driver) {
        GpuDriver.Auto -> R.string.shell_settings_gpu_auto_desc
        GpuDriver.Turnip -> R.string.shell_settings_gpu_turnip_desc
        GpuDriver.Software -> R.string.shell_settings_gpu_software_desc
    },
)

/** `1.0f` -> `100%`, `1.25f` -> `125%`. */
private fun formatScale(scale: Float): String {
    val percent = (scale * 100f).roundToInt()
    return String.format(Locale.US, "%d%%", percent)
}

@Preview(showBackground = true, name = "Settings")
@Composable
private fun SettingsScreenPreview() {
    ArchBoxTheme {
        SettingsScreen(
            state = SettingsUiState(
                edition = Edition.Full,
                gpuDriver = GpuDriver.Auto,
                screenScale = 1.0f,
            ),
            onStateChange = {},
        )
    }
}

@Preview(showBackground = true, name = "Settings Lite/Turnip (dark)")
@Composable
private fun SettingsScreenPreviewDark() {
    ArchBoxTheme(darkTheme = true) {
        SettingsScreen(
            state = SettingsUiState(
                edition = Edition.Lite,
                gpuDriver = GpuDriver.Turnip,
                screenScale = 1.25f,
            ),
            onStateChange = {},
        )
    }
}

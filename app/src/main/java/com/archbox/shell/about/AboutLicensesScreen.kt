package com.archbox.shell.about

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.app.R

/**
 * Open-source licenses / about screen (m2-notif-about staging).
 *
 * Self-contained on purpose: no dependency on `com.archbox.shell.theme`
 * (GlassCard / LocalGlassPalette). The glass look is approximated with
 * [MaterialTheme.colorScheme] alone — translucent `surface` fill,
 * `outlineVariant` hairline border, 28.dp corners — so this file works
 * inside any MaterialTheme (ArchBoxTheme or the default).
 *
 * All user-visible text comes from `R.string.about_*` (EN in
 * `res/values/strings.xml`, RU in `res/values-ru/strings.xml`); there are
 * no hardcoded display strings. Only APIs available in Compose BOM
 * 2025.02.00 (the catalogued version in `gradle/libs.versions.toml`) are
 * used, and no new dependency is needed: the app already depends on
 * material-icons-core (`Icons.Filled.KeyboardArrowDown`).
 *
 * Wire it from `SettingsScreen(onLicensesClick = …)` either as a dialog
 * ([AboutDialog], simplest, no navigation/manifest change) or as a
 * full-screen destination ([AboutLicensesScreen]). See README-INTEGRATION.md.
 */
@Composable
fun AboutLicensesScreen(
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.about_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.about_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onClose != null) {
                TextButton(onClick = onClose) {
                    Text(text = stringResource(R.string.about_close))
                }
            }
        }
        AboutLicensesContent(modifier = Modifier.weight(1f))
    }
}

/**
 * Dialog alternative to [AboutLicensesScreen]: show it from the Settings
 * "Open-source licenses" / "Third-party notices" rows behind a boolean
 * state flag in the host. Needs no activity, navigation graph, or
 * manifest entry.
 */
@Composable
fun AboutDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        title = {
            Text(text = stringResource(R.string.about_title))
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp),
            ) {
                AboutLicensesContent(modifier = Modifier.fillMaxSize())
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.about_close))
            }
        },
    )
}

/**
 * Intro + component list. Requires a bounded height from the caller
 * (`weight(1f)` in a Column, `fillMaxSize()` inside a size-capped Box,
 * or an explicit height) because the list is a LazyColumn.
 */
@Composable
private fun AboutLicensesContent(modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = stringResource(R.string.about_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(LicenseComponents, key = { it.id }) { component ->
                LicenseRow(component = component)
            }
            item {
                Text(
                    text = stringResource(R.string.about_footer),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
            }
        }
    }
}

private data class LicenseComponent(
    val id: String,
    @StringRes val nameRes: Int,
    @StringRes val licenseRes: Int,
    @StringRes val detailRes: Int,
)

/**
 * Bundled components and their license summaries (see README-INTEGRATION.md
 * for how each summary was verified). The XZ row deliberately does not say
 * Apache-2.0: bundled XZ for Java 1.7 is public domain (0BSD from 1.10).
 */
private val LicenseComponents = listOf(
    LicenseComponent(
        id = "archbox",
        nameRes = R.string.about_archbox_name,
        licenseRes = R.string.about_archbox_license,
        detailRes = R.string.about_archbox_detail,
    ),
    LicenseComponent(
        id = "archlinux",
        nameRes = R.string.about_archlinux_name,
        licenseRes = R.string.about_archlinux_license,
        detailRes = R.string.about_archlinux_detail,
    ),
    LicenseComponent(
        id = "libwayland",
        nameRes = R.string.about_libwayland_name,
        licenseRes = R.string.about_libwayland_license,
        detailRes = R.string.about_libwayland_detail,
    ),
    LicenseComponent(
        id = "libffi",
        nameRes = R.string.about_libffi_name,
        licenseRes = R.string.about_libffi_license,
        detailRes = R.string.about_libffi_detail,
    ),
    LicenseComponent(
        id = "adrenotools",
        nameRes = R.string.about_adrenotools_name,
        licenseRes = R.string.about_adrenotools_license,
        detailRes = R.string.about_adrenotools_detail,
    ),
    LicenseComponent(
        id = "commons_compress",
        nameRes = R.string.about_commons_compress_name,
        licenseRes = R.string.about_commons_compress_license,
        detailRes = R.string.about_commons_compress_detail,
    ),
    LicenseComponent(
        id = "xz_java",
        nameRes = R.string.about_xz_java_name,
        licenseRes = R.string.about_xz_java_license,
        detailRes = R.string.about_xz_java_detail,
    ),
    LicenseComponent(
        id = "coroutines",
        nameRes = R.string.about_coroutines_name,
        licenseRes = R.string.about_coroutines_license,
        detailRes = R.string.about_coroutines_detail,
    ),
    LicenseComponent(
        id = "compose",
        nameRes = R.string.about_compose_name,
        licenseRes = R.string.about_compose_license,
        detailRes = R.string.about_compose_detail,
    ),
)

@Composable
private fun LicenseRow(
    component: LicenseComponent,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(component.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(28.dp)
    val toggleLabel = stringResource(
        if (expanded) R.string.about_collapse else R.string.about_expand,
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                shape = shape,
            )
            .clickable { expanded = !expanded }
            .semantics {
                role = Role.Button
                stateDescription = toggleLabel
            }
            .padding(16.dp),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(component.nameRes),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(component.licenseRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = toggleLabel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(22.dp)
                        .graphicsLayer { rotationZ = if (expanded) 180f else 0f },
                )
            }
            if (expanded) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(component.detailRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Preview(showBackground = true, name = "About licenses")
@Composable
private fun AboutLicensesScreenPreview() {
    MaterialTheme {
        AboutLicensesScreen()
    }
}

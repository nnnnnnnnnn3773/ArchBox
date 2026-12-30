package com.archbox.shell

// Localization note: this file is the non-Composable state/API layer and
// intentionally contains no stringResource calls (it has no Context/Compose
// scope, and its signatures/defaults are used by the host app). The EN
// defaults defined here ("Unknown device", "Open Linux"/"Install Linux",
// the default installer step labels, "English (system default)") are
// localized at the Composable display sites in StartScreen /
// InstallerScreen / SettingsScreen through the shell_* resources. Keep
// those display-site mappings in sync if any default below changes.
// Logic in this file is unchanged by the localization staging copy.

import android.os.Build
import java.util.Locale

/** Top-level destinations shown in the floating glass bottom bar. */
enum class ShellTab {
    Start,
    Linux,
    Desktop,
    Settings,
}

/**
 * Which host the Linux tab shows.
 *
 * [Auto] is the normal app behaviour; the other values exist for tests,
 * previews and for hosts that want to drive navigation themselves.
 */
enum class LinuxDestination {
    /** Installer while installing / on error / before the rootfs exists, otherwise terminal. */
    Auto,

    /** Always show [InstallerScreen] on the Linux tab. */
    Installer,

    /** Always show [TerminalScreen] on the Linux tab. */
    Terminal,
}

/**
 * Everything [StartScreen] needs. All values come from the host app except
 * the device fields, which default to [Build] so previews and the real app
 * show the same information.
 *
 * `rootfsSizeBytes == null` means "installed, size unknown" (or unknown yet).
 */
data class StartUiState(
    val rootfsInstalled: Boolean = false,
    val rootfsSizeBytes: Long? = null,
    val rootfsVersion: String? = null,
    val deviceModel: String = Build.MODEL ?: "Unknown device",
    val androidVersion: String = Build.VERSION.RELEASE ?: "Unknown",
    val androidSdk: Int = Build.VERSION.SDK_INT,
    val abi: String = Build.SUPPORTED_ABIS.firstOrNull() ?: "Unknown",
) {
    /** Primary action label for the big glass button on the start screen. */
    val primaryActionLabel: String
        get() = if (rootfsInstalled) "Open Linux" else "Install Linux"
}

/** Lifecycle phase of a rootfs install, as presented by the future installer module. */
enum class InstallerPhase {
    Idle,
    Downloading,
    Verifying,
    Extracting,
    Done,
    Error,
}

enum class InstallerStepState {
    Pending,
    Active,
    Done,
    Failed,
}

data class InstallerStep(
    val label: String,
    val state: InstallerStepState = InstallerStepState.Pending,
)

/**
 * Local UI-state contract for [InstallerScreen].
 *
 * Deliberately defined in this module so the shell has no dependency on the
 * installer engine. The host maps its own domain state onto this type; see
 * README-INTEGRATION.md for the suggested mapping.
 *
 * [progress] is the 0f..1f progress of the *current* phase (download
 * progress while [InstallerPhase.Downloading], extract progress while
 * [InstallerPhase.Extracting]). When total/downloaded byte counts are known
 * during download, the screen derives progress from them instead.
 */
data class InstallerUiState(
    val phase: InstallerPhase = InstallerPhase.Idle,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val downloadSpeedBytesPerSecond: Long? = null,
    val errorMessage: String? = null,
    val failedStepIndex: Int? = null,
    val steps: List<InstallerStep> = defaultInstallerStepsFor(phase, failedStepIndex),
) {
    val isActive: Boolean
        get() = phase == InstallerPhase.Downloading ||
            phase == InstallerPhase.Verifying ||
            phase == InstallerPhase.Extracting

    val isDone: Boolean
        get() = phase == InstallerPhase.Done

    val isError: Boolean
        get() = phase == InstallerPhase.Error
}

/** Default Download / Verify / Extract step list for a given [phase]. */
fun defaultInstallerStepsFor(
    phase: InstallerPhase,
    failedStepIndex: Int? = null,
): List<InstallerStep> {
    val labels = listOf("Download rootfs", "Verify checksum", "Extract rootfs")
    return labels.mapIndexed { index, label ->
        val state = when (phase) {
            InstallerPhase.Idle -> InstallerStepState.Pending
            InstallerPhase.Downloading ->
                if (index == 0) InstallerStepState.Active else InstallerStepState.Pending
            InstallerPhase.Verifying -> when (index) {
                0 -> InstallerStepState.Done
                1 -> InstallerStepState.Active
                else -> InstallerStepState.Pending
            }
            InstallerPhase.Extracting ->
                if (index < 2) InstallerStepState.Done else InstallerStepState.Active
            InstallerPhase.Done -> InstallerStepState.Done
            InstallerPhase.Error -> when {
                failedStepIndex != null && index == failedStepIndex ->
                    InstallerStepState.Failed
                failedStepIndex != null && index < failedStepIndex ->
                    InstallerStepState.Done
                failedStepIndex == null && index == 0 ->
                    InstallerStepState.Failed
                else -> InstallerStepState.Pending
            }
        }
        InstallerStep(label = label, state = state)
    }
}

enum class Edition {
    Full,
    Lite,
}

enum class GpuDriver {
    Auto,
    Turnip,
    Software,
}

/**
 * Controlled settings state for [SettingsScreen]. The host owns persistence
 * (DataStore, preferences, …) and writes changes back through
 * `onStateChange`; see README-INTEGRATION.md.
 */
data class SettingsUiState(
    val edition: Edition = Edition.Full,
    val gpuDriver: GpuDriver = GpuDriver.Auto,
    val screenScale: Float = 1.0f,
    val languageLabel: String = "English (system default)",
)

/** Human-readable byte size, e.g. `1.15 GB`. Negative input renders as `Unknown`. */
fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "Unknown"
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIndex = -1
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    return String.format(Locale.US, "%.2f %s", value, units[unitIndex])
}

/** Human-readable throughput, e.g. `4.20 MB/s`. Null/negative renders as `—`. */
fun formatBytesPerSecond(bytesPerSecond: Long?): String {
    if (bytesPerSecond == null || bytesPerSecond < 0L) return "—"
    return "${formatBytes(bytesPerSecond)}/s"
}

package com.archbox.shell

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
/** One driver repository in the in-app driver browser (CronyX DriverResolver list). */
data class DriverRepoItem(val id: String, val title: String)

/** State of the in-app Turnip driver browser: repositories -> their zip assets -> download. */
data class DriverBrowserUi(
    val visible: Boolean = false,
    val repos: List<DriverRepoItem> = emptyList(),
    val selectedRepo: String? = null,
    val drivers: List<com.archbox.desktop.turnip.DriverInfo> = emptyList(),
    val busy: Boolean = false,
    val status: String? = null,
)

/** One named guest component and whether its binary exists in the rootfs. */
data class ComponentStatus(
    val name: String,
    val present: Boolean,
)

data class StartUiState(
    val rootfsInstalled: Boolean = false,
    val rootfsSizeBytes: Long? = null,
    val rootfsVersion: String? = null,
    /** True when the installed generation's meta SHA-256 differs from the pinned asset. */
    val rootfsUpdateAvailable: Boolean = false,
    /** Key guest binaries present in the installed rootfs (empty when not installed). */
    val installedComponents: List<ComponentStatus> = emptyList(),
    /** Package count from the guest pacman local db, null when unknown. */
    val installedPackageCount: Int? = null,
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
    /** Extraction progress (entries / bytes written); 0 outside the Extracting phase. */
    val extractedEntries: Long = 0L,
    val extractedBytes: Long = 0L,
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
 * App-language choice shown by [SettingsScreen]'s language segmented control
 * (m2-settings-lang).
 *
 * Entry **names** are the persisted form (the host stores them verbatim, e.g.
 * under SharedPreferences key `language`) — do not rename entries after
 * release without a migration. Prefer adding entries over renaming/reordering.
 */
enum class AppLanguage {
    /** Follow the Android system language (no override). This is the default. */
    SYSTEM,

    /** Russian (`ru`), regardless of the system language. */
    RUSSIAN,

    /** English (`en`), regardless of the system language. */
    ENGLISH,
}

/** BCP-47 language tag for explicit choices; `null` for [AppLanguage.SYSTEM]. */
fun AppLanguage.localeTag(): String? = when (this) {
    AppLanguage.SYSTEM -> null
    AppLanguage.RUSSIAN -> "ru"
    AppLanguage.ENGLISH -> "en"
}

/**
 * Controlled settings state for [SettingsScreen]. The host owns persistence
 * (DataStore, preferences, …) and writes changes back through
 * `onStateChange`; see README-INTEGRATION.md.
 *
 * [language] (m2-settings-lang) is a real, persisted setting, appended last
 * with default [AppLanguage.SYSTEM] so every existing `copy(...)` call and
 * named-argument construction compiles unchanged. The host persists
 * `language.name` under prefs key `language` (see `SettingsLanguageStore`
 * in `com.archbox.host`) and recreates the activity when it changes.
 *
 * [languageLabel] is retained for source compatibility with existing call
 * sites and previews. It is display-only legacy state: [SettingsScreen] no
 * longer renders it, and the host may eventually drop it in a follow-up
 * (removing it now would break `sanitizeSettings`/store code in the host).
 */
data class SettingsUiState(
    val edition: Edition = Edition.Full,
    val gpuDriver: GpuDriver = GpuDriver.Auto,
    val screenScale: Float = 1.0f,
    val languageLabel: String = "English (system default)",
    val language: AppLanguage = AppLanguage.SYSTEM,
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

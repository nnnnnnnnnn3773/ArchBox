package com.archbox.host

import android.content.Context
import android.content.SharedPreferences
import com.archbox.app.R
import com.archbox.installer.InstallerException
import com.archbox.installer.MessageKey
import com.archbox.installer.InstallerState as EngineInstallerState
import com.archbox.installer.RootfsInstaller
import com.archbox.installer.SimpleCancellationToken
import com.archbox.shell.Edition
import com.archbox.shell.GpuDriver
import com.archbox.shell.InstallerPhase
import com.archbox.shell.InstallerStep
import com.archbox.shell.InstallerStepState
import com.archbox.shell.InstallerUiState
import com.archbox.shell.SCREEN_SCALE_RANGE
import com.archbox.shell.SettingsUiState
import com.archbox.shell.StartUiState
import com.archbox.shell.defaultInstallerStepsFor
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------
// Settings persistence
// ---------------------------------------------------------------------------

/** Persistence seam for [SettingsUiState]; the production impl is [SharedPrefsArchBoxSettingsStore]. */
interface ArchBoxSettingsStore {
    fun load(): SettingsUiState
    fun save(state: SettingsUiState)
}

private fun sanitizeScreenScale(scale: Float): Float =
    if (scale.isNaN() || scale.isInfinite()) 1.0f else scale.coerceIn(SCREEN_SCALE_RANGE)

private fun sanitizeSettings(state: SettingsUiState): SettingsUiState = state.copy(
    screenScale = sanitizeScreenScale(state.screenScale),
    languageLabel = state.languageLabel.takeIf { it.isNotBlank() } ?: SettingsUiState().languageLabel,
)

/**
 * [SharedPreferences]-backed [ArchBoxSettingsStore].
 *
 * Persists enum **names** (never ordinals, so reordering the shell enums
 * cannot silently change a user's setting) and the screen-scale float:
 *
 * | Key            | Stored value                | Fallback on missing/unknown |
 * |----------------|-----------------------------|-----------------------------|
 * | `edition`      | `Edition.name`              | [Edition.Full]              |
 * | `gpu_driver`   | `GpuDriver.name`            | [GpuDriver.Auto]            |
 * | `screen_scale` | [SettingsUiState.screenScale], clamped to [SCREEN_SCALE_RANGE] | `1.0f` |
 *
 * `languageLabel` is display-only in the shell contract (the app follows the
 * system locale) and is intentionally not persisted.
 *
 * Threading: [load] is a cheap in-memory read after the first write
 * (SharedPreferences loads its map once); [save] uses `apply()` (async disk
 * write). Both are safe to call from any thread, including main.
 */
class SharedPrefsArchBoxSettingsStore(
    private val prefs: SharedPreferences,
) : ArchBoxSettingsStore {

    override fun load(): SettingsUiState {
        val edition = prefs.getString(KEY_EDITION, null)
            ?.let { name -> Edition.values().firstOrNull { it.name == name } }
            ?: Edition.Full
        val gpuDriver = prefs.getString(KEY_GPU_DRIVER, null)
            ?.let { name -> GpuDriver.values().firstOrNull { it.name == name } }
            ?: GpuDriver.Auto
        val storedScale = prefs.getFloat(KEY_SCREEN_SCALE, DEFAULT_SCREEN_SCALE)
        return SettingsUiState(
            edition = edition,
            gpuDriver = gpuDriver,
            screenScale = sanitizeScreenScale(storedScale),
        )
    }

    override fun save(state: SettingsUiState) {
        val sanitized = sanitizeSettings(state)
        prefs.edit()
            .putString(KEY_EDITION, sanitized.edition.name)
            .putString(KEY_GPU_DRIVER, sanitized.gpuDriver.name)
            .putFloat(KEY_SCREEN_SCALE, sanitized.screenScale)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "archbox_settings"
        const val KEY_EDITION = "edition"
        const val KEY_GPU_DRIVER = "gpu_driver"
        const val KEY_SCREEN_SCALE = "screen_scale"
        const val DEFAULT_SCREEN_SCALE = 1.0f

        fun create(context: Context): SharedPrefsArchBoxSettingsStore =
            SharedPrefsArchBoxSettingsStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            )
    }
}

// ---------------------------------------------------------------------------
// Rootfs detection
// ---------------------------------------------------------------------------

/** Result of [RootfsDetector.detect]. [sizeBytes] is `null` when unknown (walk capped or partial). */
data class RootfsDetection(
    val installed: Boolean,
    val rootfsDir: File? = null,
    val generation: Int? = null,
    val sizeBytes: Long? = null,
    val version: String? = null,
)

/**
 * Detects an installed rootfs from a plain [File] — either the installer's
 * `archroot` directory or a generation/rootfs directory itself.
 *
 * Installer layout (`archrootDir`, preferred — see the installer README):
 * ```
 * <filesDir>/archroot/
 *   current        marker file: current generation number (atomic rename)
 *   gen-<n>.meta
 *   gen-<n>/       extracted + provisioned rootfs
 * ```
 * Detection rules:
 * 1. `current` marker present + parses to a generation whose `gen-<n>/`
 *    directory exists and contains the required guest paths ([REQUIRED_ROOTFS_PATHS],
 *    existing lexically with `NOFOLLOW_LINKS` so guest-absolute symlinks such
 *    as `bin -> usr/bin` count without being resolved on the host)
 *    => installed. A stale/corrupt marker or missing generation => **not**
 *    installed, even if orphan `gen-*` directories remain on disk.
 * 2. Otherwise, if the candidate itself is a rootfs-shaped directory (same
 *    required paths) => installed (legacy/direct layout). The generation is
 *    parsed from a `gen-<n>` directory name when present.
 * 3. Otherwise => not installed.
 *
 * Size: iterative walk that never follows symlinks (a guest symlink is not
 * descended into and its target size is not counted), capped at
 * [maxWalkEntries] entries. Exceeding the cap, or hitting an unreadable
 * directory, yields `sizeBytes = null` ("installed, size unknown" in the
 * shell contract) rather than a partial, misleading sum.
 *
 * Version: `VERSION_ID` from `<rootfs>/etc/os-release` when present,
 * falling back to `"gen-<n>"`.
 *
 * Threading: every function here performs blocking file I/O. Call off the
 * main thread — [ArchBoxHost.refreshRootfs] already dispatches to IO.
 */
object RootfsDetector {

    /** Mirrors `RootfsInstaller.CURRENT_MARKER_NAME`. */
    const val CURRENT_MARKER_NAME = "current"

    /** Mirrors the installer's default `InstallerConfig.requiredRootfsPaths`. */
    val REQUIRED_ROOTFS_PATHS: List<String> = listOf("etc", "usr/bin", "etc/pacman.conf")

    /** Upper bound on entries visited by the size walk before reporting "unknown". */
    const val DEFAULT_MAX_WALK_ENTRIES = 20_000

    private val GENERATION_REGEX = Regex("gen-(\\d+)")

    fun detect(
        candidate: File?,
        maxWalkEntries: Int = DEFAULT_MAX_WALK_ENTRIES,
        includeSize: Boolean = true,
    ): RootfsDetection {
        require(maxWalkEntries >= 0) { "maxWalkEntries must be >= 0" }
        if (candidate == null) return RootfsDetection(installed = false)
        val resolved = resolveRootfsDir(candidate) ?: return RootfsDetection(installed = false)
        val (rootfsDir, generation) = resolved
        return RootfsDetection(
            installed = true,
            rootfsDir = rootfsDir,
            generation = generation,
            sizeBytes = if (includeSize) walkSizeLimited(rootfsDir, maxWalkEntries) else null,
            version = readVersion(rootfsDir, generation),
        )
    }

    /** Cheap marker/resolve check without the size walk. Still blocking file I/O — keep off main. */
    fun isInstalled(candidate: File?): Boolean =
        candidate != null && resolveRootfsDir(candidate) != null

    /**
     * Iterative, symlink-safe size walk. Returns `null` when [root] is not a
     * directory, the entry cap is exceeded, or any directory is unreadable.
     */
    fun walkSizeLimited(root: File, maxWalkEntries: Int = DEFAULT_MAX_WALK_ENTRIES): Long? {
        require(maxWalkEntries >= 0) { "maxWalkEntries must be >= 0" }
        if (maxWalkEntries == 0 || !root.isDirectory) return null
        var totalBytes = 0L
        var entries = 0
        var incomplete = false
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeAt(stack.lastIndex)
            val children = try {
                dir.listFiles()
            } catch (e: SecurityException) {
                null
            }
            if (children == null) {
                incomplete = true
                continue
            }
            for (child in children) {
                entries++
                if (entries > maxWalkEntries) return null
                // Never follow guest symlinks: do not descend, do not count targets.
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    val length = try {
                        child.length()
                    } catch (e: SecurityException) {
                        incomplete = true
                        0L
                    }
                    totalBytes += length.coerceAtLeast(0L)
                }
            }
        }
        return if (incomplete) null else totalBytes
    }

    private fun resolveRootfsDir(candidate: File): Pair<File, Int?>? {
        val marker = File(candidate, CURRENT_MARKER_NAME)
        if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            val generation = try {
                marker.readText().trim().toIntOrNull()
            } catch (e: IOException) {
                null
            } catch (e: SecurityException) {
                null
            } ?: return null
            if (generation < 0) return null
            val generationDir = File(candidate, "gen-$generation")
            return if (generationDir.isDirectory && hasRequiredPaths(generationDir)) {
                generationDir to generation
            } else {
                null
            }
        }
        if (candidate.isDirectory && hasRequiredPaths(candidate)) {
            val generation = GENERATION_REGEX.matchEntire(candidate.name)
                ?.groupValues?.get(1)?.toIntOrNull()
            return candidate to generation
        }
        return null
    }

    private fun hasRequiredPaths(rootfsDir: File): Boolean =
        REQUIRED_ROOTFS_PATHS.all { relativePath ->
            val path = File(rootfsDir, relativePath).toPath()
            Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)
        }

    private fun readVersion(rootfsDir: File, generation: Int?): String? {
        val osRelease = File(rootfsDir, "etc/os-release")
        if (Files.isRegularFile(osRelease.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            try {
                for (line in osRelease.readLines()) {
                    if (line.startsWith("VERSION_ID=")) {
                        val value = line.removePrefix("VERSION_ID=").trim().trim('"')
                        if (value.isNotBlank()) return value
                    }
                }
            } catch (e: IOException) {
                // Fall through to the generation fallback.
            } catch (e: SecurityException) {
                // Fall through to the generation fallback.
            }
        }
        return generation?.let { "gen-$it" }
    }
}

// ---------------------------------------------------------------------------
// Installer engine -> shell mapping (pure)
// ---------------------------------------------------------------------------

/**
 * Pure mapping from the installer engine's [EngineInstallerState] onto the
 * shell's [InstallerUiState]. Speed smoothing and the "provisioning was
 * seen" flag live in [ArchBoxHost]; this object only translates one event,
 * given [previous] (for byte counts carried across phases) and the current
 * smoothed [downloadSpeedBytesPerSecond].
 *
 * See README-INTEGRATION.md for the full mapping table.
 */
object InstallerUiStateMapper {

    fun map(
        engine: EngineInstallerState,
        previous: InstallerUiState?,
        downloadSpeedBytesPerSecond: Long? = null,
        provisioningSeen: Boolean = false,
        // Optional localization seams (EN fallback identical when null):
        // [ArchBoxHost] passes resource-backed resolvers; pure callers/tests
        // keep the historical hardcoded English below.
        resolveError: ((Throwable) -> String?)? = null,
        provisioningLabelFor: ((String?) -> String)? = null,
    ): InstallerUiState = when (engine) {
        EngineInstallerState.Idle -> InstallerUiState(phase = InstallerPhase.Idle)

        is EngineInstallerState.Downloading -> InstallerUiState(
            phase = InstallerPhase.Downloading,
            progress = engine.fraction?.coerceIn(0f, 1f) ?: 0f,
            downloadedBytes = engine.downloadedBytes.coerceAtLeast(0L),
            totalBytes = engine.totalBytes.takeIf { it > 0L },
            downloadSpeedBytesPerSecond = downloadSpeedBytesPerSecond?.coerceAtLeast(0L),
            steps = defaultInstallerStepsFor(InstallerPhase.Downloading, failedStepIndex = null),
        )

        is EngineInstallerState.Verifying -> {
            val total = engine.totalBytes.takeIf { it > 0L } ?: previous?.totalBytes
            val downloaded = previous?.downloadedBytes?.takeIf { it > 0L }
                ?: engine.verifiedBytes.coerceAtLeast(0L)
            val progress = if (total != null && total > 0L) {
                (engine.verifiedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            InstallerUiState(
                phase = InstallerPhase.Verifying,
                progress = progress,
                downloadedBytes = downloaded,
                totalBytes = total,
                steps = defaultInstallerStepsFor(InstallerPhase.Verifying, failedStepIndex = null),
            )
        }

        is EngineInstallerState.Extracting -> InstallerUiState(
            phase = InstallerPhase.Extracting,
            // The engine reports entries, not a total, so no honest fraction
            // exists; the shell renders this phase determinate at 0% with the
            // step spinner carrying the "in progress" signal (see README).
            progress = 0f,
            downloadedBytes = previous?.downloadedBytes ?: 0L,
            totalBytes = previous?.totalBytes,
            steps = buildSteps(
                phase = InstallerPhase.Extracting,
                provisioning = provisioningSeen,
                provisioningLabelFor = provisioningLabelFor,
            ),
        )

        is EngineInstallerState.Provisioning -> InstallerUiState(
            // The shell has no Provisioning phase; provisioning is presented
            // as the tail of Extracting with an extra active step.
            phase = InstallerPhase.Extracting,
            progress = 0f,
            downloadedBytes = previous?.downloadedBytes ?: 0L,
            totalBytes = previous?.totalBytes,
            steps = buildSteps(
                phase = InstallerPhase.Extracting,
                provisioning = true,
                provisioningStep = engine.step,
                provisioningLabelFor = provisioningLabelFor,
            ),
        )

        is EngineInstallerState.Ready -> InstallerUiState(
            phase = InstallerPhase.Done,
            progress = 1f,
            downloadedBytes = engine.result.downloadedBytes.coerceAtLeast(0L),
            totalBytes = engine.result.totalBytes.takeIf { it > 0L } ?: previous?.totalBytes,
            steps = buildSteps(
                phase = InstallerPhase.Done,
                provisioning = provisioningSeen,
                provisioningLabelFor = provisioningLabelFor,
            ),
        )

        is EngineInstallerState.Failed -> {
            val failedStepIndex = failedStepIndexFor(previous, provisioningSeen)
            val message = resolveError?.invoke(engine.error)
                ?: if (engine.error is CancellationException) {
                    "Installation cancelled."
                } else {
                    engine.error.message?.takeIf { it.isNotBlank() }
                        ?: engine.error.javaClass.simpleName
                }
            InstallerUiState(
                phase = InstallerPhase.Error,
                progress = previous?.progress ?: 0f,
                downloadedBytes = previous?.downloadedBytes ?: 0L,
                totalBytes = previous?.totalBytes,
                errorMessage = message,
                failedStepIndex = failedStepIndex,
                steps = buildSteps(
                    phase = InstallerPhase.Error,
                    failedStepIndex = failedStepIndex,
                    provisioning = provisioningSeen,
                    provisioningLabelFor = provisioningLabelFor,
                ),
            )
        }
    }

    private fun failedStepIndexFor(previous: InstallerUiState?, provisioningSeen: Boolean): Int =
        when {
            provisioningSeen -> 3
            else -> when (previous?.phase) {
                InstallerPhase.Downloading -> 0
                InstallerPhase.Verifying -> 1
                InstallerPhase.Extracting -> 2
                else -> 0
            }
        }

    /**
     * The shell's default 3 steps (Download / Verify / Extract), plus a 4th
     * "Provision rootfs" step once provisioning has been seen. During
     * provisioning the Extract step is marked Done and the provision step
     * Active (labelled with the current engine step).
     */
    private fun buildSteps(
        phase: InstallerPhase,
        failedStepIndex: Int? = null,
        provisioning: Boolean = false,
        provisioningStep: String? = null,
        provisioningLabelFor: ((String?) -> String)? = null,
    ): List<InstallerStep> {
        val base = defaultInstallerStepsFor(phase, failedStepIndex).toMutableList()
        if (!provisioning) return base
        if (phase == InstallerPhase.Extracting) {
            base[2] = InstallerStep(label = base[2].label, state = InstallerStepState.Done)
        }
        val provisionState = when {
            phase == InstallerPhase.Done -> InstallerStepState.Done
            phase == InstallerPhase.Error && failedStepIndex == 3 -> InstallerStepState.Failed
            phase == InstallerPhase.Error -> InstallerStepState.Pending
            else -> InstallerStepState.Active
        }
        base += InstallerStep(
            label = provisioningLabelFor?.invoke(provisioningStep)
                ?: provisioningLabel(provisioningStep),
            state = provisionState,
        )
        return base
    }

    /** EN fallback labels (used when no resource resolver is supplied). */
    private fun provisioningLabel(step: String?): String = when (step) {
        // Step names emitted by the installer's Provisioner (Provisioner.STEP_*).
        "pacman-conf" -> "Provision rootfs: pacman configuration"
        "mirrorlist" -> "Provision rootfs: mirrorlist"
        "mask-hwdb-hook" -> "Provision rootfs: hwdb hook"
        "sudoers" -> "Provision rootfs: sudoers"
        "guest-commands" -> "Provision rootfs: guest commands"
        null, "" -> "Provision rootfs"
        else -> "Provision rootfs: $step"
    }
}

// ---------------------------------------------------------------------------
// Host controller
// ---------------------------------------------------------------------------

/**
 * Compose-friendly host controller between the shell (`ArchBoxApp`), the
 * installer engine and [SharedPreferences]. It owns every piece of state
 * the shell renders and exposes them as [StateFlow]s for
 * `collectAsStateWithLifecycle()` in the UI:
 *
 * - [startState] — device fields default from the shell; `rootfsInstalled` /
 *   size / version come from [RootfsDetector] via [refreshRootfs].
 * - [installerState] — `null` until an install is started (or the engine
 *   emits its first state), then the mapped [InstallerUiState].
 * - [settingsState] — loaded from [settingsStore] at construction, persisted
 *   on every [onSettingsChange].
 *
 * Exactly one detection candidate should be supplied: [archrootDir] (the
 * installer's `filesDir/archroot`, preferred) or [rootfsDir] (a generation
 * directory directly). With neither, rootfs detection is a no-op and
 * [startState] keeps its previous installed/size/version values.
 *
 * Installing: supply [installerFactory], which must build the engine with
 * `stateListener = host::onEngineInstallerState` (see `createArchBoxHost`
 * in MainActivityHost.kt, which does this for you). [startInstall] runs the
 * blocking `RootfsInstaller.install` on [ioDispatcher] under a
 * [SimpleCancellationToken]; [cancelInstall] cancels it cooperatively.
 * With no factory, [startInstall] returns `false` and the caller drives the
 * engine itself via [onEngineInstallerState].
 *
 * Threading:
 * - All `on*` methods and flow updates are safe from any thread. Engine
 *   callbacks arrive on the installer's background thread; `StateFlow`
 *   assignment is thread-safe and Compose collects on main.
 * - [refreshRootfs] is `suspend` and performs its file I/O on
 *   [ioDispatcher]; call it from a `LaunchedEffect`/`lifecycleScope`.
 * - [startInstall] only launches a coroutine — never blocks the caller.
 * - The constructor reads settings once (cheap SharedPreferences map read).
 *   It performs **no** disk walk.
 *
 * Ownership: the host owns a [CoroutineScope]. The owner (Activity/ViewModel)
 * must call [close] when finished for good — not on configuration changes
 * (see README-INTEGRATION.md).
 */
class ArchBoxHost(
    private val settingsStore: ArchBoxSettingsStore,
    private val archrootDir: File? = null,
    private val rootfsDir: File? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val installerFactory: (() -> RootfsInstaller)? = null,
    private val maxRootfsWalkEntries: Int = RootfsDetector.DEFAULT_MAX_WALK_ENTRIES,
    /**
     * Optional context used only to resolve localized installer error/step
     * strings (`R.string.engine_*`) at the UI boundary. Null keeps the
     * historical EN fallback behavior exactly (pure callers/tests).
     * `createArchBoxHost` passes the application context.
     */
    private val errorContext: Context? = null,
) {
    init {
        require(maxRootfsWalkEntries > 0) { "maxRootfsWalkEntries must be > 0" }
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _startState = MutableStateFlow(StartUiState())
    val startState: StateFlow<StartUiState> = _startState.asStateFlow()

    private val _installerState = MutableStateFlow<InstallerUiState?>(null)
    val installerState: StateFlow<InstallerUiState?> = _installerState.asStateFlow()

    private val _settingsState = MutableStateFlow(sanitizeSettings(settingsStore.load()))
    val settingsState: StateFlow<SettingsUiState> = _settingsState.asStateFlow()

    // Download-speed tracker; all fields below are guarded by speedLock.
    private val speedLock = Any()
    private var hasSpeedSample = false
    private var lastDownloadedBytes = 0L
    private var lastSampleAtMs = 0L
    private var smoothedSpeedBytesPerSecond: Long? = null
    private var provisioningSeen = false

    // Install-run guard; all fields below are guarded by installLock.
    private val installLock = Any()
    private var installActive = false
    private var installToken: SimpleCancellationToken? = null

    @Volatile
    private var closed = false

    /** True while a [startInstall] coroutine is running. */
    val isInstalling: Boolean
        get() = synchronized(installLock) { installActive }

    // -- Settings -----------------------------------------------------------

    /** Shell `onSettingsChange` target: updates the flow and persists (enum names + scale float). */
    fun onSettingsChange(newState: SettingsUiState) {
        val sanitized = sanitizeSettings(newState)
        _settingsState.value = sanitized
        settingsStore.save(sanitized)
    }

    // -- Rootfs detection ---------------------------------------------------

    /** Re-detects the rootfs on [ioDispatcher] and republishes [startState]. No-op with no candidate. */
    suspend fun refreshRootfs() {
        val candidate = archrootDir ?: rootfsDir ?: return
        val detection = withContext(ioDispatcher) {
            RootfsDetector.detect(candidate, maxWalkEntries = maxRootfsWalkEntries)
        }
        _startState.update { previous ->
            previous.copy(
                rootfsInstalled = detection.installed,
                rootfsSizeBytes = if (detection.installed) detection.sizeBytes else null,
                rootfsVersion = if (detection.installed) detection.version else null,
            )
        }
    }

    /** Fire-and-forget [refreshRootfs] on the host scope (used after the engine reports Ready). */
    fun refreshRootfsAsync() {
        if (closed) return
        scope.launch { refreshRootfs() }
    }

    // -- Installer engine ---------------------------------------------------

    /**
     * Engine entry point: wire as
     * `RootfsInstaller(..., stateListener = host::onEngineInstallerState)`,
     * or call from a polling loop over `installer.state`. Safe from any
     * thread (the engine emits on its install thread). Mapping, speed
     * smoothing and the provisioning flag are updated atomically under a
     * lock; on Ready the start state is flipped to installed immediately
     * and an IO refresh fills in size/version.
     */
    fun onEngineInstallerState(engine: EngineInstallerState) {
        val uiState = synchronized(speedLock) {
            val speed = if (engine is EngineInstallerState.Downloading) {
                updateDownloadSpeedLocked(engine.downloadedBytes)
            } else {
                null
            }
            val provisioningForMap = provisioningSeen || engine is EngineInstallerState.Provisioning
            val ctx = errorContext
            val mapped = InstallerUiStateMapper.map(
                engine = engine,
                previous = _installerState.value,
                downloadSpeedBytesPerSecond = speed,
                provisioningSeen = provisioningForMap,
                resolveError = ctx?.let { c -> { t -> resolveInstallerError(c, t) } },
                provisioningLabelFor = ctx?.let { c -> { s -> resolveProvisioningLabel(c, s) } },
            )
            val terminal = engine is EngineInstallerState.Ready ||
                engine is EngineInstallerState.Failed ||
                engine === EngineInstallerState.Idle
            provisioningSeen = if (terminal) false else provisioningForMap
            if (terminal) resetSpeedLocked()
            mapped
        }
        _installerState.value = uiState
        if (engine is EngineInstallerState.Ready) {
            _startState.update { previous ->
                previous.copy(rootfsInstalled = true, rootfsSizeBytes = null, rootfsVersion = null)
            }
            refreshRootfsAsync()
        }
    }

    /**
     * Starts an install on the host scope (IO). Returns `false` when no
     * [installerFactory] was supplied, an install is already running, or the
     * host is closed. The engine is expected to emit through
     * [onEngineInstallerState]; terminal `Failed` states are also mapped
     * here if the factory throws before the engine could emit.
     */
    fun startInstall(): Boolean {
        if (closed) return false
        val factory = installerFactory ?: return false
        val token = SimpleCancellationToken()
        synchronized(installLock) {
            if (installActive) return false
            installActive = true
            installToken = token
        }
        synchronized(speedLock) {
            resetSpeedLocked()
            provisioningSeen = false
        }
        _installerState.value = InstallerUiState(phase = InstallerPhase.Downloading)
        scope.launch {
            try {
                val installer = factory()
                withContext(ioDispatcher) { installer.install(token) }
            } catch (e: CancellationException) {
                // install() emits Failed(CancellationException) before rethrowing;
                // only map here if that never reached us (e.g. factory threw).
                if (_installerState.value?.isError != true) {
                    onEngineInstallerState(EngineInstallerState.Failed(e))
                }
            } catch (t: Throwable) {
                if (_installerState.value?.isError != true) {
                    onEngineInstallerState(EngineInstallerState.Failed(t))
                }
            } finally {
                synchronized(installLock) {
                    installActive = false
                    if (installToken === token) installToken = null
                }
            }
        }
        return true
    }

    /** Retry is a fresh install (the engine builds a new generation and resumes any `.part` download). */
    fun retryInstall(): Boolean = startInstall()

    /**
     * Cooperative cancel: the engine checks the token between download
     * chunks, hash chunks, tar entries and provisioning steps, then emits
     * `Failed(CancellationException)`. Returns `false` when nothing is running.
     */
    fun cancelInstall(): Boolean {
        val token = synchronized(installLock) { installToken } ?: return false
        token.cancel()
        return true
    }

    /**
     * Shell primary-action target. When a rootfs is already installed this is
     * a no-op besides the shell's own switch to the Linux tab (the terminal
     * slot owns opening the session); otherwise it starts the install.
     * Returns whether an install was started.
     */
    fun onInstallOrOpenClick(): Boolean {
        if (_startState.value.rootfsInstalled) return false
        return startInstall()
    }

    /** Cancels the install token and the host scope. Call once, when the host is discarded for good. */
    fun close() {
        closed = true
        val token = synchronized(installLock) { installToken }
        token?.cancel()
        scope.cancel()
    }

    // -- Speed tracker (call only under speedLock) --------------------------

    private fun resetSpeedLocked() {
        hasSpeedSample = false
        lastDownloadedBytes = 0L
        lastSampleAtMs = 0L
        smoothedSpeedBytesPerSecond = null
    }

    /**
     * EMA-smoothed download speed (alpha 0.3) from successive
     * [EngineInstallerState.Downloading] samples. The first sample, a byte
     * regression (resume/restart) or a non-positive time delta yields the
     * previous smoothed value (or `null` before any measurable interval).
     */
    private fun updateDownloadSpeedLocked(downloadedBytes: Long): Long? {
        val now = clockMs()
        if (!hasSpeedSample || downloadedBytes < lastDownloadedBytes) {
            hasSpeedSample = true
            lastDownloadedBytes = downloadedBytes
            lastSampleAtMs = now
            smoothedSpeedBytesPerSecond = null
            return null
        }
        val deltaMs = now - lastSampleAtMs
        if (deltaMs <= 0L) return smoothedSpeedBytesPerSecond
        val deltaBytes = downloadedBytes - lastDownloadedBytes
        val instantaneous = deltaBytes * 1000L / deltaMs
        val previous = smoothedSpeedBytesPerSecond
        val smoothed = if (previous == null) {
            instantaneous
        } else {
            (previous * 7L + instantaneous * 3L) / 10L
        }
        smoothedSpeedBytesPerSecond = smoothed
        lastDownloadedBytes = downloadedBytes
        lastSampleAtMs = now
        return smoothed
    }
}

// ---------------------------------------------------------------------------
// Engine message localization (Android boundary)
// ---------------------------------------------------------------------------

/**
 * Localized installer error for the UI, or null to keep the EN fallback in
 * [InstallerUiStateMapper]: cancellation → `engine_install_cancelled`;
 * [InstallerException] with a [MessageKey] → its `R.string.engine_*` twin
 * ([engineStringResFor]); anything else → null (pass-through EN message).
 */
private fun resolveInstallerError(context: Context, error: Throwable): String? = when {
    error is CancellationException ->
        context.getString(R.string.engine_install_cancelled)
    error is InstallerException -> {
        val res = engineStringResFor(error.messageKey) ?: return null
        context.getString(res, *error.messageArgs.toTypedArray())
    }
    else -> null
}

/** Localized "Provision rootfs: …" step label ([InstallerUiStateMapper] EN fallback when no context). */
private fun resolveProvisioningLabel(context: Context, step: String?): String = when (step) {
    // Step names emitted by the installer's Provisioner (Provisioner.STEP_*).
    "pacman-conf" -> context.getString(R.string.engine_provision_step_pacman_conf)
    "mirrorlist" -> context.getString(R.string.engine_provision_step_mirrorlist)
    "mask-hwdb-hook" -> context.getString(R.string.engine_provision_step_hwdb)
    "sudoers" -> context.getString(R.string.engine_provision_step_sudoers)
    "guest-commands" -> context.getString(R.string.engine_provision_step_guest_commands)
    null, "" -> context.getString(R.string.engine_provision_step_generic)
    else -> context.getString(R.string.engine_provision_step_unknown, step)
}

/**
 * [MessageKey] → `R.string.engine_*` for every key an [InstallerException]
 * can carry (installer exceptions only; provision-warning/runner keys are
 * resolved by their own consumers — see MANIFEST.md). Keep in sync with
 * `EngineMessages` EN/RU tables and `res/values{,-ru}/strings.xml`.
 */
private fun engineStringResFor(key: MessageKey?): Int? = when (key) {
    MessageKey.UNPINNED_CHECKSUM -> R.string.engine_unpinned_checksum
    MessageKey.INSUFFICIENT_SPACE -> R.string.engine_insufficient_space
    MessageKey.CHECKSUM_MISMATCH -> R.string.engine_checksum_mismatch
    MessageKey.SIZE_MISMATCH -> R.string.engine_size_mismatch
    MessageKey.INVALID_ROOTFS_URL -> R.string.engine_invalid_rootfs_url
    MessageKey.DOWNLOAD_UNSUPPORTED_SCHEME -> R.string.engine_download_unsupported_scheme
    MessageKey.DOWNLOAD_OPEN_FAILED -> R.string.engine_download_open_failed
    MessageKey.DOWNLOAD_CONTENT_RANGE -> R.string.engine_download_content_range
    MessageKey.DOWNLOAD_RANGE_REJECTED -> R.string.engine_download_range_rejected
    MessageKey.DOWNLOAD_UNEXPECTED_HTTP -> R.string.engine_download_unexpected_http
    MessageKey.DOWNLOAD_INTERRUPTED -> R.string.engine_download_interrupted
    MessageKey.DOWNLOAD_INCOMPLETE -> R.string.engine_download_incomplete
    MessageKey.HASH_FILE_MISSING -> R.string.engine_hash_file_missing
    MessageKey.ARCHIVE_MISSING -> R.string.engine_archive_missing
    MessageKey.EXTRACTION_FAILED -> R.string.engine_extraction_failed
    MessageKey.EXTRACTION_METADATA_FAILED -> R.string.engine_extraction_metadata_failed
    MessageKey.EXTRACTION_GENERATION_PARSE -> R.string.engine_extraction_generation_parse
    MessageKey.TAR_ENTRY_ESCAPES -> R.string.engine_tar_entry_escapes
    MessageKey.TAR_DIR_SYMLINK_CONFLICT -> R.string.engine_tar_dir_symlink_conflict
    MessageKey.TAR_DIR_CREATE_FAILED -> R.string.engine_tar_dir_create_failed
    MessageKey.TAR_SYMLINK_NO_TARGET -> R.string.engine_tar_symlink_no_target
    MessageKey.TAR_ENTRY_TRUNCATED -> R.string.engine_tar_entry_truncated
    MessageKey.TAR_HARDLINK_NO_TARGET -> R.string.engine_tar_hardlink_no_target
    MessageKey.TAR_HARDLINK_EMPTY_TARGET -> R.string.engine_tar_hardlink_empty_target
    MessageKey.TAR_HARDLINK_TARGET_ESCAPES -> R.string.engine_tar_hardlink_target_escapes
    MessageKey.TAR_HARDLINK_TARGET_MISSING -> R.string.engine_tar_hardlink_target_missing
    MessageKey.TAR_ENTRY_NO_PARENT -> R.string.engine_tar_entry_no_parent
    MessageKey.TAR_ENTRY_DIR_CONFLICT -> R.string.engine_tar_entry_dir_conflict
    MessageKey.ROOTFS_INCOMPLETE -> R.string.engine_rootfs_incomplete
    MessageKey.WRITE_NO_PARENT -> R.string.engine_write_no_parent
    MessageKey.PROVISION_ROOTFS_MISSING -> R.string.engine_provision_rootfs_missing
    MessageKey.PROVISION_STEP_FAILED -> R.string.engine_provision_step_failed
    // Provision-warning / runner keys: not carried by InstallerException
    // instances reaching this mapper; their consumers resolve them (the
    // R.string twins still ship in values/values-ru). Null keeps EN.
    MessageKey.PROVISION_PACMAN_CONF_NOT_REGULAR,
    MessageKey.PROVISION_PACMAN_CONF_MISSING,
    MessageKey.PROVISION_HWDB_NOT_FOUND,
    MessageKey.PROVISION_HWDB_NONE_MASKED,
    MessageKey.PROVISION_ARCHBOX_ROOT_OVERRIDDEN,
    MessageKey.PROVISION_WORKDIR_ESCAPES,
    MessageKey.PROVISION_EXECUTOR_TIMEOUT,
    MessageKey.PROVISION_NO_RESULT -> null
    null -> null
}

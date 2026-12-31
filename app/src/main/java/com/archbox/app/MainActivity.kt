package com.archbox.app

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.archbox.ManualLoader
import com.archbox.desktop.DesktopHost
import com.archbox.desktop.DesktopKeyForwardingHandle
import com.archbox.desktop.GuestDesktopStarter
import com.archbox.desktop.registerKeyForwarding
import com.archbox.desktop.turnip.AdrenotoolsDrivers
import com.archbox.desktop.turnip.GpuProbe
import com.archbox.desktop.turnip.selectTurnip
import com.archbox.host.ArchBoxHost
import com.archbox.host.MainActivityHost
import com.archbox.host.RootfsDetector
import com.archbox.host.createArchBoxHost
import com.archbox.installer.RootfsInstaller
import com.archbox.locale.AppLocale
import com.archbox.session.GuestEnv
import com.archbox.session.adapter.GuestExecException
import com.archbox.session.adapter.NativeGuestLauncher
import com.archbox.shell.ShellTab
import com.archbox.shell.TerminalPlaceholderContent
import com.archbox.shell.theme.ArchBoxTheme
import com.archbox.terminal.GuestArgvBuilder
import com.archbox.terminal.TermSession
import com.archbox.terminal.host.GuestPtyLauncher as ShellGuestPtyLauncher
import com.archbox.terminal.host.GuestShellSpec
import com.archbox.terminal.host.TerminalHost
import com.archbox.terminal.host.TerminalSessionFactory
import com.archbox.wayland.WaylandSession
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ArchBoxTerm"

// Merged-usr Arch Linux: bash is /usr/bin/bash (do not use /bin/bash).
private const val GUEST_PROGRAM_ABS_PATH = "/usr/bin/bash"
private val GUEST_PROGRAM_ARGS = listOf("-l")
private const val INITIAL_COLS = 80
private const val INITIAL_ROWS = 24
private const val WAYLAND_RUNTIME_DIR_NAME = ".wayland-rt"

// ArchBox entry point. State/installer wiring lives in com.archbox.host.
// This activity additionally owns the ONE guest terminal session and the
// guest desktop (Wayland) session, plugging both into MainActivityHost slots.
class MainActivity : ComponentActivity() {
    private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }

    @Volatile
    private var terminalSessionRef: TermSession? = null

    // --- Desktop (Wayland) state, from modules/m2-desktop-main ---
    @Volatile
    private var desktopSession: WaylandSession? = null
    private val desktopPid = AtomicInteger(NO_PID)
    private val desktopStartInFlight = AtomicBoolean(false)
    @Volatile
    private var desktopLauncher: NativeGuestLauncher? = null
    private var keyForwardingHandle: DesktopKeyForwardingHandle? = null
    @Volatile
    private var desktopFullscreen: Boolean = false

    // --- Desktop launch UI state (explicit Launch button, not auto-start) ---
    private val desktopRunningState = mutableStateOf(false)
    private val desktopStartingState = mutableStateOf(false)
    private val desktopErrorState = mutableStateOf<String?>(null)
    private val desktopPendingTextState = mutableStateOf<String?>(null)
    private val driverReadyState = mutableStateOf(false)
    private val driverPathState = mutableStateOf("")
    private val driverLibraryState = mutableStateOf("")
    private val installedDriversState = mutableStateOf<List<String>>(emptyList())
    private val driverStatusState = mutableStateOf<String?>(null)
    private val driverDownloadInFlight = AtomicBoolean(false)
    private val driverBrowserState = mutableStateOf(com.archbox.shell.DriverBrowserUi())
    private val selectedTabState = mutableStateOf(ShellTab.Start)
    @Volatile
    private var pendingDesktopEnv: Map<String, String>? = null
    @Volatile
    private var desktopStarterCalled = false
    @Volatile
    private var desktopForceLabwc = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.applyToContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Manual key registration (DesktopHost composed with
        // autoRegisterKeyboard=false below; second registration would throw).
        keyForwardingHandle = registerKeyForwarding(this) { desktopSession }
        // System Back leaves the fullscreen desktop (no on-screen Kill
        // button): stop the guest desktop, bars and app nav return.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (desktopRunningState.value || desktopStartingState.value) {
                    killGuestDesktop()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        setContent {
            ArchBoxTheme {
                val activity = this@MainActivity
                val startState by host.startState.collectAsStateWithLifecycle()
                val settingsState by host.settingsState.collectAsStateWithLifecycle()

                var terminalSession by remember { mutableStateOf<TermSession?>(null) }
                val onClearTerminal: () -> Unit = { /* no-op: TermSession has no clear() yet */ }

                LaunchedEffect(startState.rootfsInstalled) {
                    if (!startState.rootfsInstalled || terminalSession != null) {
                        return@LaunchedEffect
                    }
                    try {
                        val started = withContext(Dispatchers.IO) {
                            startGuestShell(filesDir)
                        }
                        terminalSession = started
                        terminalSessionRef = started
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.e(TAG, "failed to start guest shell; keeping placeholder", t)
                        terminalSession = null
                    }
                }

                // Desktop tab opened: pick up an already installed Turnip
                // driver (no network) so the compositor can use it. No
                // auto-start and no auto-download here — the user starts
                // the system or downloads the driver from System settings.
                LaunchedEffect(activity.selectedTabState.value) {
                    if (activity.selectedTabState.value != ShellTab.Desktop) return@LaunchedEffect
                    val drivers = AdrenotoolsDrivers(filesDir)
                    val (installed, ready) = withContext(Dispatchers.IO) {
                        val list = drivers.enumerateInstalled().map { id ->
                            val d = drivers.resolveCompositorDriver()?.takeIf { it.id == id }
                            if (d != null) "${d.name} (${d.version})" else drivers.getDriverName(id)
                        }
                        val drv = drivers.resolveCompositorDriver()
                        list to drv
                    }
                    activity.installedDriversState.value = installed
                    if (ready != null && !activity.driverReadyState.value) {
                        activity.driverPathState.value = ready.driverPath
                        activity.driverLibraryState.value = ready.libraryName
                        activity.driverReadyState.value = true
                    }
                }

                // Death watcher: if the guest desktop process exits on its
                // own (crash, backend failure), surface the error instead of
                // an eternal black "running" surface. Kill clears pid +
                // running first, so user kills don't trip this.
                LaunchedEffect(activity.desktopRunningState.value) {
                    while (activity.desktopRunningState.value) {
                        delay(3000)
                        if (!activity.desktopRunningState.value) break
                        if (!activity.isGuestDesktopAlive()) {
                            activity.desktopRunningState.value = false
                            withContext(Dispatchers.IO) { activity.reapGuestDesktop() }
                            if (!activity.desktopForceLabwc) {
                                // KWin nested aborted: fall back once to the
                                // plain labwc desktop instead of an error.
                                activity.desktopForceLabwc = true
                                activity.desktopErrorState.value = null
                                activity.launchGuestDesktop()
                            } else {
                                activity.desktopErrorState.value =
                                    activity.getString(R.string.shell_state_desktop_exited)
                            }
                            break
                        }
                    }
                }

                // Fullscreen desktop: while the guest desktop runs on the
                // Desktop tab, hide the system bars (ArchBoxApp hides the
                // app nav pill in the same state). Leaving the tab or
                // stopping the desktop brings the bars back.
                LaunchedEffect(
                    activity.desktopRunningState.value,
                    activity.selectedTabState.value,
                ) {
                    val immersive = activity.desktopRunningState.value &&
                        activity.selectedTabState.value == ShellTab.Desktop
                    val controller = WindowCompat.getInsetsController(
                        activity.window,
                        activity.window.decorView,
                    )
                    if (immersive) {
                        controller.systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                    } else {
                        controller.show(WindowInsetsCompat.Type.systemBars())
                    }
                }

                // Landscape while the desktop runs: the guest output is
                // 1920x1080, so portrait would vertically stretch it.
                LaunchedEffect(
                    activity.desktopRunningState.value,
                    activity.selectedTabState.value,
                ) {
                    val landscape = activity.desktopRunningState.value &&
                        activity.selectedTabState.value == ShellTab.Desktop
                    activity.requestedOrientation =
                        if (landscape) {
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        } else {
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                }

                MainActivityHost(
                    host = host,
                    onClearTerminal = onClearTerminal,
                    terminalContent = {
                        val session = terminalSession
                        if (session != null) {
                            TerminalHost(
                                session = session,
                                onClear = onClearTerminal,
                                owned = false,
                            )
                        } else {
                            TerminalPlaceholderContent()
                        }
                    },
                    desktopSurfaceContent = {
                        // Host compositor may attach only once the Turnip
                        // driver is staged: its driverPath/libraryName are
                        // captured at first layout (WaylandSession.attach).
                        if (activity.driverReadyState.value) {
                            DesktopHost(
                                activity = activity,
                                sessionStarter = { env ->
                                    activity.pendingDesktopEnv = env
                                    activity.desktopStarterCalled = true
                                },
                                driverPath = activity.driverPathState.value,
                                libraryName = activity.driverLibraryState.value,
                                autoRegisterKeyboard = false,
                                onSessionReady = { session ->
                                    activity.desktopSession = session
                                    if (session != null && !activity.desktopStarterCalled) {
                                        activity.desktopRunningState.value = true
                                    }
                                },
                            )
                        } else {
                            Box(modifier = Modifier.fillMaxSize())
                        }
                    },
                    onDesktopKeyboardClick = { activity.toggleDesktopKeyboard() },
                    onDesktopClipboardClick = { activity.refreshDesktopClipboard() },
                    onDesktopFullscreenClick = { activity.toggleDesktopFullscreen() },
                    onDesktopKillClick = { activity.killGuestDesktop() },
                    desktopSurfaceReady = activity.driverReadyState.value &&
                        activity.desktopRunningState.value,
                    desktopErrorMessage = activity.desktopErrorState.value,
                    desktopLaunchVisible = !activity.desktopRunningState.value &&
                        !activity.desktopStartingState.value &&
                        activity.desktopErrorState.value == null,
                    desktopPendingText = activity.desktopPendingTextState.value,
                    onDesktopLaunchClick = { activity.launchGuestDesktop() },
                    onDesktopRetryClick = { activity.launchGuestDesktop() },
                    desktopGpuDriver = settingsState.gpuDriver,
                    onDesktopGpuDriverChange = { driver ->
                        host.onSettingsChange(settingsState.copy(gpuDriver = driver))
                    },
                    installedDriverInfo = activity.installedDriversState.value,
                    driverDownloadStatus = activity.driverStatusState.value,
                    driverBrowser = activity.driverBrowserState.value,
                    onOpenDriverBrowser = { activity.openDriverBrowser() },
                    onCloseDriverBrowser = { activity.driverBrowserState.value = com.archbox.shell.DriverBrowserUi() },
                    onDriverRepoPick = { repo -> activity.loadDriverRepo(repo) },
                    onDriverRepoBack = { activity.driverBrowserBack() },
                    onDriverPick = { driver -> activity.downloadPickedDriver(driver) },
                    onTabSelected = { activity.selectedTabState.value = it },
                )
            }
        }
    }

    override fun onDestroy() {
        keyForwardingHandle?.close()
        keyForwardingHandle = null
        if (!isChangingConfigurations) {
            host.close()
            val session = terminalSessionRef
            terminalSessionRef = null
            if (session != null) {
                Thread(
                    { runCatching { session.close() } },
                    "archpty-main-close-${session.pid}",
                ).apply { isDaemon = true }.start()
            }
        }
        super.onDestroy()
    }

    // --- Guest desktop starter (from modules/m2-desktop-main) ---

    private fun startGuestDesktop(envFromDesktopHost: Map<String, String>) {
        if (!desktopStartInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "guest desktop start already in flight; ignoring duplicate starter call")
            return
        }
        desktopStartingState.value = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val currentPid = desktopPid.get()
                val existingLauncher = desktopLauncher
                if (currentPid > 0 && existingLauncher != null && existingLauncher.isAlive(currentPid)) {
                    Log.i(TAG, "guest desktop already running pid=$currentPid; not starting a second one")
                    desktopRunningState.value = true
                    return@launch
                }
                val archrootDir = File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME)
                val rootfsDir = RootfsDetector.detect(archrootDir, includeSize = false).rootfsDir
                if (rootfsDir == null) {
                    Log.w(TAG, "guest desktop not started: no usable rootfs under $archrootDir")
                    desktopErrorState.value = getString(R.string.shell_state_desktop_no_rootfs)
                    return@launch
                }
                val usePlasma = prepareKdePlasma(rootfsDir)
                val launcher = existingLauncher ?: NativeGuestLauncher(
                    rootfs = rootfsDir,
                    onStdout = { pid, chunk ->
                        Log.d(TAG, "guest[$pid] stdout: ${chunk.toString(Charsets.UTF_8).trimEnd()}")
                    },
                    onStderr = { pid, chunk ->
                        Log.w(TAG, "guest[$pid] stderr: ${chunk.toString(Charsets.UTF_8).trimEnd()}")
                    },
                    closeStdinOnExec = true,
                    readerBufferSize = 2048,
                    logger = { message -> Log.w(TAG, message) },
                ).also { desktopLauncher = it }

                // Wait for the embedded compositor to open its wayland-0
                // socket before starting the guest compositor (CronyX does
                // the same via WaylandSession.awaitReady).
                if (!WaylandSession.awaitReady(20_000)) {
                    Log.w(TAG, "host wayland compositor did not become ready in time")
                    desktopErrorState.value = getString(R.string.shell_state_desktop_exec_failed)
                    return@launch
                }

                val baseEnv = GuestEnv(
                    rootfs = rootfsDir,
                    waylandRuntimeDir = GuestDesktopStarter.runtimeDir(filesDir),
                    display = null,
                ).build() + envFromDesktopHost + GuestDesktopStarter.env(filesDir)
                val mergedEnv = if (usePlasma) {
                    // KDE Plasma session: /usr/local/bin/archbox-desktop (in
                    // the image) owns the GPU/session env (Zink branch,
                    // GALLIUM_THREAD=0, session bus, startplasma-wayland).
                    // The app only passes the socket contract + DroidDeck
                    // selection knobs through, and drops the labwc/wlroots
                    // leftovers from the base env.
                    baseEnv.filterKeys {
                        !it.startsWith("WLR_") &&
                            it != "LIBGL_ALWAYS_SOFTWARE" && it != "QT_QUICK_BACKEND"
                    } + mapOf(
                        "XDG_SESSION_TYPE" to "wayland",
                        "XDG_CURRENT_DESKTOP" to "KDE",
                        "XDG_SESSION_DESKTOP" to "KDE",
                        "DESKTOP_SESSION" to "plasma",
                        "KDE_FULL_SESSION" to "true",
                        "KDE_SESSION_VERSION" to "6",
                        "KDE_APPLICATIONS_AS_SCOPE" to "0",
                        "QT_QPA_PLATFORM" to "wayland;xcb",
                        "QT_FORCE_STDERR_LOGGING" to "1",
                        "GDK_BACKEND" to "wayland,x11",
                        // Explicit render node selection (DroidDeck does the
                        // same on the launcher side): the guest /dev/dri node
                        // is a symlink to the host DRM render node.
                        "KWIN_RENDER_NODES" to "/dev/dri/renderD128",
                        // KWin's QPA plugin refuses to load unless
                        // applicationFilePath() ends with "kwin_wayland"
                        // (it doesn't under manual-map: /proc/self/exe is the
                        // Android app) -> force its own QPA unconditionally.
                        "KWIN_FORCE_OWN_QPA" to "1",
                        "DD_DESKTOP" to "1",
                        "DD_WIDTH" to "1920",
                        "DD_HEIGHT" to "1080",
                        "PATH" to "/usr/local/bin:/usr/bin:/bin",
                    )
                } else {
                    baseEnv
                }

                val argv = if (usePlasma) {
                    // Image-owned session entry point (DroidDeck's
                    // droiddeck-desktop analogue): env + PipeWire +
                    // archbox-session-bus -> startplasma-wayland, which
                    // orchestrates plasma_session/kwin/shell itself.
                    listOf("/usr/bin/bash", "/usr/local/bin/archbox-desktop")
                } else {
                    listOf("/usr/bin/labwc")
                }
                val pid = launcher.exec(argv = argv, env = mergedEnv, cwd = null)
                desktopPid.set(pid)
                desktopRunningState.value = true
                desktopErrorState.value = null
                Log.i(TAG, "guest desktop started pid=$pid rootfs=${rootfsDir.absolutePath}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: GuestExecException) {
                Log.e(TAG, "guest desktop exec failed: ${e.message}", e)
                desktopErrorState.value = getString(R.string.shell_state_desktop_exec_failed)
            } catch (t: Throwable) {
                Log.e(TAG, "guest desktop start failed: ${t.message}", t)
                desktopErrorState.value = getString(R.string.shell_state_desktop_exec_failed)
            } finally {
                desktopStartingState.value = false
                desktopStartInFlight.set(false)
            }
        }
    }

    /**
     * KDE Plasma availability check. Everything else (session-bus script,
     * kwin_wayland_wrapper shim, dbus config, /tmp dirs, splash handling) is
     * owned by the image: /usr/local/bin/archbox-desktop and friends ship in
     * the rootfs overlay. Returns true when Plasma can be started; false ->
     * caller falls back to labwc.
     */
    private fun prepareKdePlasma(rootfsDir: File): Boolean {
        if (desktopForceLabwc) return false
        val startPlasma = File(rootfsDir, "usr/bin/startplasma-wayland")
        val kwin = File(rootfsDir, "usr/bin/kwin_wayland")
        val desktopScript = File(rootfsDir, "usr/local/bin/archbox-desktop")
        return startPlasma.isFile && kwin.isFile && desktopScript.isFile
    }


    private fun isGuestDesktopAlive(): Boolean {
        val pid = desktopPid.get()
        // Unknown pid (activity recreated mid-session; the guest from the
        // previous instance may still be alive on the same host session):
        // assume alive instead of falsely declaring death.
        if (pid <= 0) return true
        val launcher = desktopLauncher ?: return true
        return try {
            launcher.isAlive(pid)
        } catch (t: Throwable) {
            false
        }
    }

    /** Reaps the guest desktop child and returns its decoded exit status, or -1 when unavailable. */
    private fun reapGuestDesktop(): Int {
        val pid = desktopPid.get()
        if (pid <= 0) return -1
        desktopPid.set(NO_PID)
        return try {
            ManualLoader.waitGuest(pid.toLong())
        } catch (t: Throwable) {
            -1
        }
    }

    private fun launchGuestDesktop() {
        if (desktopStartingState.value) return
        desktopErrorState.value = null
        // Software driver choice = skip host Turnip (system Vulkan; usually
        // fails with dmabuf-less Adreno, kept as explicit opt-out only).
        val gpuMode = host.settingsState.value.gpuDriver
        if (driverReadyState.value) {
            startGuestDesktop(pendingDesktopEnv ?: GuestDesktopStarter.env(filesDir))
            return
        }
        desktopStartingState.value = true
        lifecycleScope.launch {
            try {
                val ready = withContext(Dispatchers.IO) { prepareHostDriver(gpuMode) }
                if (!ready) return@launch
                startGuestDesktop(pendingDesktopEnv ?: GuestDesktopStarter.env(filesDir))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "desktop driver prepare failed: ${t.message}", t)
                desktopErrorState.value = getString(
                    R.string.shell_state_desktop_driver_failed,
                    t.message ?: t.javaClass.simpleName,
                )
                desktopStartingState.value = false
                desktopPendingTextState.value = null
            }
        }
    }

    // --- In-app Turnip driver browser (CronyX DriverResolver scheme):
    // repositories -> release zip assets -> download & install. ---

    private fun openDriverBrowser() {
        val resolver = com.archbox.desktop.turnip.DriverResolver(cacheDir)
        driverBrowserState.value = com.archbox.shell.DriverBrowserUi(
            visible = true,
            repos = resolver.repositories.map {
                com.archbox.shell.DriverRepoItem(it, resolver.displayName(it))
            },
        )
    }

    private fun driverBrowserBack() {
        val cur = driverBrowserState.value
        driverBrowserState.value = cur.copy(selectedRepo = null, drivers = emptyList(), busy = false, status = null)
    }

    private fun loadDriverRepo(repo: String) {
        val cur = driverBrowserState.value
        if (cur.busy) return
        driverBrowserState.value = cur.copy(selectedRepo = repo, drivers = emptyList(), busy = true, status = null)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val list = com.archbox.desktop.turnip.DriverResolver(cacheDir).fetchDrivers(repo)
                driverBrowserState.value = driverBrowserState.value.copy(
                    drivers = list,
                    busy = false,
                    status = if (list.isEmpty()) "В репозитории нет zip-драйверов" else null,
                )
            } catch (t: Throwable) {
                driverBrowserState.value = driverBrowserState.value.copy(
                    busy = false,
                    status = getString(R.string.shell_state_desktop_driver_failed, t.message ?: t.javaClass.simpleName),
                )
            }
        }
    }

    private fun downloadPickedDriver(driver: com.archbox.desktop.turnip.DriverInfo) {
        if (driverDownloadInFlight.compareAndSet(false, true)) {
            driverBrowserState.value = driverBrowserState.value.copy(
                busy = true,
                status = getString(R.string.shell_desktop_driver_downloading),
            )
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val resolver = com.archbox.desktop.turnip.DriverResolver(cacheDir)
                    val zip = resolver.download(driver) { pct ->
                        driverBrowserState.value = driverBrowserState.value.copy(
                            status = "Загрузка драйвера: $pct%",
                        )
                    }
                    val drivers = AdrenotoolsDrivers(filesDir)
                    val id = drivers.installDriver(zip, driver.name)
                    zip.delete()
                    if (id == null) {
                        throw java.io.IOException("архив не подходит как драйвер (нет meta.json/ELF aarch64)")
                    }
                    val installed = drivers.resolveCompositorDriver()
                    driverBrowserState.value = driverBrowserState.value.copy(
                        busy = false,
                        status = "Установлен: ${drivers.getDriverName(id)}",
                    )
                    if (installed != null) {
                        driverPathState.value = installed.driverPath
                        driverLibraryState.value = installed.libraryName
                        driverReadyState.value = true
                    }
                    installedDriversState.value = drivers.enumerateInstalled().map { did ->
                        val d = drivers.resolveCompositorDriver()?.takeIf { it.id == did }
                        if (d != null) "${d.name} (${d.version})" else drivers.getDriverName(did)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "driver install failed: ${t.message}", t)
                    driverBrowserState.value = driverBrowserState.value.copy(
                        busy = false,
                        status = getString(R.string.shell_state_desktop_driver_failed, t.message ?: t.javaClass.simpleName),
                    )
                } finally {
                    driverDownloadInFlight.set(false)
                }
            }
        }
    }

    /**
     * Stages the host Turnip driver for the embedded compositor (CronyX scheme):
     * probe GL renderer -> selectTurnip -> AdrenotoolsDrivers.ensureAuto downloads a
     * driver zip from the CronyX repositories into filesDir/turnip/ and installs it.
     * Returns true when the compositor may attach (driver staged or software mode).
     */
    private fun prepareHostDriver(gpuMode: com.archbox.shell.GpuDriver): Boolean {
        if (gpuMode == com.archbox.shell.GpuDriver.Software) {
            driverPathState.value = ""
            driverLibraryState.value = ""
            driverReadyState.value = true
            return true
        }
        val renderer = GpuProbe.renderer()
        val choice = selectTurnip(renderer, android.os.Build.SOC_MODEL ?: "")
        if (choice.kind == com.archbox.desktop.turnip.TurnipChoice.Kind.SOFTWARE_FALLBACK) {
            // Non-Adreno: no host Turnip exists; let the compositor use its fallback.
            driverPathState.value = ""
            driverLibraryState.value = ""
            driverReadyState.value = true
            return true
        }
        val drivers = AdrenotoolsDrivers(filesDir)
        val installed = drivers.resolveCompositorDriver()
        val drv = installed ?: drivers.ensureAuto(cacheDir) { label, pct ->
            desktopPendingTextState.value = "Загрузка драйвера Turnip… $pct% ($label)"
        }
        driverPathState.value = drv.driverPath
        driverLibraryState.value = drv.libraryName
        driverReadyState.value = true
        desktopPendingTextState.value = null
        return true
    }

    private fun toggleDesktopKeyboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "keyboard toggle ignored: no attached desktop session")
            return
        }
        session.onUserToggledKeyboard()
    }

    private fun refreshDesktopClipboard() {
        val session = desktopSession
        if (session == null) {
            Log.w(TAG, "clipboard refresh ignored: no attached desktop session")
            return
        }
        session.onResume()
    }

    private fun toggleDesktopFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (!desktopFullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = true
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            desktopFullscreen = false
        }
    }

    private fun killGuestDesktop() {
        val pid = desktopPid.get()
        if (pid <= 0) {
            Log.w(TAG, "kill ignored: no guest desktop pid stored")
            return
        }
        val rc = try {
            ManualLoader.killGuest(pid.toLong(), SIGTERM)
        } catch (t: Throwable) {
            Log.e(TAG, "killGuest(pid=$pid, SIGTERM) threw ${t.javaClass.simpleName}: ${t.message}", t)
            return
        }
        if (rc == 0) {
            desktopPid.set(NO_PID)
            desktopRunningState.value = false
            Log.i(TAG, "sent SIGTERM to guest desktop pid=$pid")
        } else {
            Log.e(TAG, "killGuest(pid=$pid) failed rc=$rc errno=${runCatching { ManualLoader.lastError() }.getOrDefault(-1)}")
        }
    }

    private companion object {
        const val NO_PID = -1
        const val SIGTERM = 15
    }
}

private fun startGuestShell(filesDir: File): TermSession? {
    val rootfs = RootfsInstaller(filesDir).currentRootfsDir()
    if (rootfs == null || !rootfs.isDirectory) {
        Log.w(TAG, "no current rootfs; keeping placeholder")
        return null
    }
    val bashOnHost = File(rootfs, GUEST_PROGRAM_ABS_PATH.trimStart('/'))
    if (!bashOnHost.exists()) {
        Log.e(TAG, "guest bash missing at $bashOnHost; keeping placeholder")
        return null
    }
    val guestEnv = GuestEnv(
        rootfs = rootfs,
        waylandRuntimeDir = File(filesDir, WAYLAND_RUNTIME_DIR_NAME),
    ).build()
    val cwd = File(rootfs, "home/archbox")
    cwd.mkdirs()
    val factory = TerminalSessionFactory(
        guestPtyLauncher = GuestShellPtyLauncher(rootfs),
    )
    return factory.startShell(
        env = guestEnv,
        cols = INITIAL_COLS,
        rows = INITIAL_ROWS,
        cwd = cwd.absolutePath,
    )
}

private class GuestShellPtyLauncher(
    private val rootfs: File,
) : ShellGuestPtyLauncher {

    override fun prepare(
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        cwd: String,
    ): GuestShellSpec {
        val spec = GuestArgvBuilder.build(
            rootfsPath = rootfs.absolutePath,
            guestProgramAbsPath = GUEST_PROGRAM_ABS_PATH,
            args = GUEST_PROGRAM_ARGS,
            env = env,
            cwdHostPath = cwd,
        )
        return GuestShellSpec(
            command = spec.argv,
            env = env,
            cwd = cwd,
        )
    }
}

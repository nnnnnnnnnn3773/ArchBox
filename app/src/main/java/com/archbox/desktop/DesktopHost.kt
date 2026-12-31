package com.archbox.desktop

import android.graphics.Color
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.archbox.wayland.WaylandCompositor
import com.archbox.wayland.WaylandSession
import java.io.File

/** Default compositor output size. Matches the fixed 1920x1080 input space inside [WaylandSession]. */
const val DESKTOP_OUTPUT_WIDTH = 1920
const val DESKTOP_OUTPUT_HEIGHT = 1080
const val DESKTOP_REFRESH_HZ = 60f

/** Log directory name under `filesDir`, passed to the native compositor via [WaylandSession.Config.logDir]. */
const val DESKTOP_LOG_DIR_NAME = "wayland-logs"

/**
 * Hosts one embedded Wayland session as the surface slot of
 * `DesktopScreen` / `ArchBoxApp` (`desktopSurfaceContent`).
 *
 * Wiring summary (see README-INTEGRATION.md for the full contract):
 *
 * - A single [WaylandSession] is created per `activity` and [WaylandSession.attach]
 *   is called exactly once, on the first layout pass that gives the container a
 *   non-zero size. Recomposition never re-attaches; [WaylandSession.attach]
 *   itself also ignores repeat calls while attached.
 * - [WaylandSession.Host] callbacks are forwarded to the lambda parameters,
 *   always on the UI thread (the Java session marshals them there first).
 * - Touch: the container's touch listener is the *only* forwarder. Reading
 *   `WaylandSession.attach` shows it installs its own
 *   `WaylandTextInput.SurfaceInputView` (a plain `SurfaceView` with no
 *   `onTouchEvent` override, not clickable, focusable only in IME text mode),
 *   so touches on that child are not consumed and bubble to this container.
 *   Forwarding here therefore cannot double-send; do not add a second
 *   Compose `pointerInput` detector or a listener on the child view.
 * - Keyboard: registered once with [registerKeyForwarding] for the lifetime
 *   of this composition (unless [autoRegisterKeyboard] is false and the host
 *   activity overrides `dispatchKeyEvent` itself — pick one path, see
 *   [DesktopEvdevKeys.forwardKeyEvent]).
 * - Lifecycle: leaving composition (tab switch, rotation with activity
 *   recreation) calls [WaylandSession.detach] by default — the guest and the
 *   native compositor keep running, and returning re-attaches with
 *   `reattach = true`. Set [endSessionOnDispose] (or call
 *   `WaylandSession.end()` from the toolbar Kill action via [onSessionReady])
 *   to terminate the session for real.
 *
 * @param activity host activity; also supplies `filesDir` for logs/runtime dir.
 * @param sessionStarter called once when a *fresh* native session is attached
 *   (not on re-attach of a still-running background session) with
 *   [GuestDesktopStarter.env] so the host can start the guest compositor
 *   (labwc/weston) through its own launcher, merging [env] last. Expected to
 *   be non-blocking: launch on an IO dispatcher / lifecycle scope.
 * @param driverPath Vulkan driver path passed to the native compositor.
 *   Empty (default) selects the system Vulkan driver — see the dmabuf
 *   black-screen warning in README-INTEGRATION.md before expecting GPU
 *   clients to present.
 * @param libraryName Vulkan ICD library name; empty with the default driver.
 * @param outputWidth/outputHeight native output size in pixels.
 * @param refreshHz output refresh rate hint handed to the native compositor.
 * @param endSessionOnDispose true: dispose calls [WaylandSession.end];
 *   false (default): dispose calls [WaylandSession.detach] only.
 * @param autoRegisterKeyboard true (default): [registerKeyForwarding] is
 *   installed automatically. False when the host activity overrides
 *   `dispatchKeyEvent` and calls [DesktopEvdevKeys.forwardKeyEvent] itself.
 * @param onSessionReady receives the live session after attach (for toolbar
 *   actions: `onUserToggledKeyboard()`, `onResume()` clipboard refresh,
 *   `end()` on Kill) and `null` on dispose.
 */
@Composable
fun DesktopHost(
    activity: ComponentActivity,
    sessionStarter: (env: Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
    driverPath: String = "",
    libraryName: String = "",
    outputWidth: Int = DESKTOP_OUTPUT_WIDTH,
    outputHeight: Int = DESKTOP_OUTPUT_HEIGHT,
    refreshHz: Float = DESKTOP_REFRESH_HZ,
    endSessionOnDispose: Boolean = false,
    autoRegisterKeyboard: Boolean = true,
    onPointerLockChanged: (locked: Boolean) -> Unit = {},
    onFirstFrame: () -> Unit = {},
    onFirstFrameTimeout: () -> Unit = {},
    onPointerUnlockedAt: (x: Int, y: Int) -> Unit = { _, _ -> },
    onSessionReady: (session: WaylandSession?) -> Unit = {},
) {
    // Latest lambdas, so the long-lived WaylandSession.Host below never
    // captures a stale composition.
    val sessionStarterState by rememberUpdatedState(sessionStarter)
    val onPointerLockChangedState by rememberUpdatedState(onPointerLockChanged)
    val onFirstFrameState by rememberUpdatedState(onFirstFrame)
    val onFirstFrameTimeoutState by rememberUpdatedState(onFirstFrameTimeout)
    val onPointerUnlockedAtState by rememberUpdatedState(onPointerUnlockedAt)
    val onSessionReadyState by rememberUpdatedState(onSessionReady)
    val endSessionOnDisposeState by rememberUpdatedState(endSessionOnDispose)

    val holder = remember { DesktopHostHolder() }

    val session = remember(activity) {
        WaylandSession(
            activity,
            object : WaylandSession.Host {
                override fun onPointerLockChanged(locked: Boolean) {
                    onPointerLockChangedState(locked)
                }

                override fun onFirstFrame() {
                    onFirstFrameState()
                }

                override fun onFirstFrameTimeout() {
                    onFirstFrameTimeoutState()
                }

                override fun onPointerUnlockedAt(x: Int, y: Int) {
                    onPointerUnlockedAtState(x, y)
                }
            },
        )
    }

    DisposableEffect(activity, session, autoRegisterKeyboard) {
        val keyHandle: DesktopKeyForwardingHandle =
            if (autoRegisterKeyboard) {
                registerKeyForwarding(activity) { if (holder.attached) session else null }
            } else {
                DesktopKeyForwardingHandle { }
            }
        onDispose {
            keyHandle.close()
            holder.attached = false
            if (endSessionOnDisposeState) session.end() else session.detach()
            onSessionReadyState(null)
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            FrameLayout(context).apply {
                val container = this
                setBackgroundColor(Color.BLACK)
                // Single touch-forwarding point (see KDoc): the session's own
                // SurfaceInputView child does not consume touches, so events
                // reach this listener exactly once. rawX/rawY are forwarded
                // verbatim; WaylandSession.sendTouch subtracts the surface
                // origin itself.
                setOnTouchListener { _, event -> forwardTouchEvent(session, event) }
                // Attach on first layout with a real size: surface creation
                // (and native start) happens against a laid-out view.
                addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    if (!holder.attached && right > left && bottom > top) {
                        holder.attached = true
                        // Attach after the layout pass: adding the SurfaceView
                        // to this container from inside onLayout left it 0x0
                        // (requestLayout dropped during layout), so no surface
                        // was ever created and the compositor never started.
                        container.post {
                            val reattach = WaylandSession.hasActiveSession()
                            val cfg = desktopConfig(
                                filesDir = activity.filesDir,
                                driverPath = driverPath,
                                libraryName = libraryName,
                                outputWidth = outputWidth,
                                outputHeight = outputHeight,
                                refreshHz = refreshHz,
                            )
                            session.attach(container, 0, cfg, reattach)
                            // Fresh session only: on re-attach the guest process
                            // and native compositor survived detach(), so the
                            // guest must NOT be started a second time. Attach
                            // first so the Wayland socket exists (or is about to)
                            // when the guest process starts looking for it.
                            if (!reattach) {
                                sessionStarterState(GuestDesktopStarter.env(activity.filesDir))
                            }
                            onSessionReadyState(session)
                        }
                    }
                }
            }
        },
    )
}

/** Mutable per-composition attach flag shared by the layout listener and the key forwarder. */
private class DesktopHostHolder {
    var attached: Boolean = false
}

/**
 * Builds the [WaylandSession.Config] used by [DesktopHost].
 *
 * Deliberate choices:
 * - `zeroCopy = false`: zero-copy presents a single client dmabuf directly
 *   as the Android surface layer, bypassing scene composition. With several
 *   overlapping guest windows (labwc managing multiple clients) the
 *   compositor must composite/copy into the output instead — that is the
 *   always-correct multi-window path. Revisit only for a measured
 *   single-window fullscreen workload.
 * - `scaleMode = SCALE_FIT`: letterboxed centred output; touch mapping in
 *   the Java session mirrors this mode, so finger and picture stay aligned.
 * - `ubwc` / `noRenderNode` keep the Java defaults (`true` / `false`).
 * - `fpsLimit = 0`: no artificial cap; pacing comes from Choreographer vsync
 *   inside the session.
 */
fun desktopConfig(
    filesDir: File,
    driverPath: String = "",
    libraryName: String = "",
    outputWidth: Int = DESKTOP_OUTPUT_WIDTH,
    outputHeight: Int = DESKTOP_OUTPUT_HEIGHT,
    refreshHz: Float = DESKTOP_REFRESH_HZ,
): WaylandSession.Config = WaylandSession.Config().apply {
    this.driverPath = driverPath
    this.libraryName = libraryName
    logDir = File(filesDir, DESKTOP_LOG_DIR_NAME)
    zeroCopy = false
    scaleMode = WaylandCompositor.SCALE_STRETCH
    this.outputWidth = outputWidth
    this.outputHeight = outputHeight
    this.refreshHz = refreshHz
    fpsLimit = 0
    hideShell = false
}

/**
 * Forwards one container touch event to [WaylandSession.sendTouch].
 *
 * Action mapping follows the Java contract: 0 = down, 1 = move, 2 = up.
 * [MotionEvent.ACTION_CANCEL] is reported as up so the guest never sees a
 * stuck pressed button when a gesture is stolen (e.g. tab switch).
 * `rawX`/`rawY` are used on purpose: the session converts screen
 * coordinates to surface coordinates itself.
 *
 * Only the primary pointer is tracked. Secondary pointers
 * (`ACTION_POINTER_DOWN`/`ACTION_POINTER_UP`), hover and outside events
 * return false and are not forwarded — mouse/stylus/pointer-lock motion is
 * a separate path (`sendPointerMove`/`sendPointerButton`/`sendPointerDelta`
 * on the session handed out via `onSessionReady`).
 */
fun forwardTouchEvent(session: WaylandSession?, event: MotionEvent): Boolean {
    if (session == null) return false
    val action = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> 0
        MotionEvent.ACTION_MOVE -> 1
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
        else -> return false
    }
    return session.sendTouch(action, event.rawX, event.rawY)
}

/**
 * Android `KeyEvent` -> Linux evdev (`input-event-codes.h`, `KEY_*`) mapping
 * and forwarding to [WaylandSession.sendKey].
 *
 * Letter/digit/punct positions are US-layout positions, as in every evdev
 * keymap: the codes name *physical* keys. Non-US layouts and composed text
 * belong to the IME text path (`WaylandTextInput` commit/preedit), not here.
 */
object DesktopEvdevKeys {

    /** evdev codes for `KEYCODE_A..KEYCODE_Z`, in order. e.g. A=30, B=48, Q=16. */
    private val LETTER_EVDEV = intArrayOf(
        30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
        49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44,
    )

    /** evdev codes for `KEYCODE_0..KEYCODE_9`, in order ('1'=2 .. '9'=10, '0'=11). */
    private val DIGIT_EVDEV = intArrayOf(11, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    /**
     * Subset mapping for common keys. Letters use the contiguous Android
     * range `KEYCODE_A..KEYCODE_Z`, digits `KEYCODE_0..KEYCODE_9`, and
     * F1..F10 are contiguous on both sides (F11/F12 jump in evdev).
     * Numpad digits are listed explicitly: their evdev block is grouped by
     * keypad row (KP7=71..KP9, KP4=75.., KP1=79.., KP0=82), not numerically.
     *
     * Deliberately unmapped (return `false`, host keeps default handling):
     * `KEYCODE_BACK` (shell back navigation wins outside the guest's needs;
     * hardware Escape arrives as `KEYCODE_ESCAPE` and is mapped), volume,
     * power, media and phone keys.
     */
    val KEYCODE_TO_EVDEV: Map<Int, Int> = buildMap {
        for (i in 0..25) put(KeyEvent.KEYCODE_A + i, LETTER_EVDEV[i])
        for (d in 0..9) put(KeyEvent.KEYCODE_0 + d, DIGIT_EVDEV[d])
        for (i in 0..9) put(KeyEvent.KEYCODE_F1 + i, 59 + i) // KEY_F1..KEY_F10
        put(KeyEvent.KEYCODE_F11, 87)
        put(KeyEvent.KEYCODE_F12, 88)

        put(KeyEvent.KEYCODE_NUMPAD_0, 82)
        put(KeyEvent.KEYCODE_NUMPAD_1, 79)
        put(KeyEvent.KEYCODE_NUMPAD_2, 80)
        put(KeyEvent.KEYCODE_NUMPAD_3, 81)
        put(KeyEvent.KEYCODE_NUMPAD_4, 75)
        put(KeyEvent.KEYCODE_NUMPAD_5, 76)
        put(KeyEvent.KEYCODE_NUMPAD_6, 77)
        put(KeyEvent.KEYCODE_NUMPAD_7, 71)
        put(KeyEvent.KEYCODE_NUMPAD_8, 72)
        put(KeyEvent.KEYCODE_NUMPAD_9, 73)
        put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 55)
        put(KeyEvent.KEYCODE_NUMPAD_ADD, 78)
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 74)
        put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 98)
        put(KeyEvent.KEYCODE_NUMPAD_DOT, 83)
        put(KeyEvent.KEYCODE_NUMPAD_ENTER, 96)

        put(KeyEvent.KEYCODE_ESCAPE, 1)
        put(KeyEvent.KEYCODE_TAB, 15)
        put(KeyEvent.KEYCODE_SPACE, 57)
        put(KeyEvent.KEYCODE_ENTER, 28)
        put(KeyEvent.KEYCODE_DEL, 14) // Android DEL is the Backspace key
        put(KeyEvent.KEYCODE_FORWARD_DEL, 111)
        put(KeyEvent.KEYCODE_INSERT, 110)
        put(KeyEvent.KEYCODE_MOVE_HOME, 102)
        put(KeyEvent.KEYCODE_MOVE_END, 107)
        put(KeyEvent.KEYCODE_PAGE_UP, 104)
        put(KeyEvent.KEYCODE_PAGE_DOWN, 109)
        put(KeyEvent.KEYCODE_DPAD_UP, 103)
        put(KeyEvent.KEYCODE_DPAD_DOWN, 108)
        put(KeyEvent.KEYCODE_DPAD_LEFT, 105)
        put(KeyEvent.KEYCODE_DPAD_RIGHT, 106)
        put(KeyEvent.KEYCODE_CAPS_LOCK, 58)
        put(KeyEvent.KEYCODE_SHIFT_LEFT, 42)
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54)
        put(KeyEvent.KEYCODE_CTRL_LEFT, 29)
        put(KeyEvent.KEYCODE_CTRL_RIGHT, 97)
        put(KeyEvent.KEYCODE_ALT_LEFT, 56)
        put(KeyEvent.KEYCODE_ALT_RIGHT, 100)
        put(KeyEvent.KEYCODE_META_LEFT, 125)
        put(KeyEvent.KEYCODE_META_RIGHT, 126)
        put(KeyEvent.KEYCODE_MENU, 139)
        put(KeyEvent.KEYCODE_NUM_LOCK, 69)
        put(KeyEvent.KEYCODE_SCROLL_LOCK, 70)

        put(KeyEvent.KEYCODE_GRAVE, 41)
        put(KeyEvent.KEYCODE_MINUS, 12)
        put(KeyEvent.KEYCODE_EQUALS, 13)
        put(KeyEvent.KEYCODE_LEFT_BRACKET, 26)
        put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27)
        put(KeyEvent.KEYCODE_BACKSLASH, 43)
        put(KeyEvent.KEYCODE_SEMICOLON, 39)
        put(KeyEvent.KEYCODE_APOSTROPHE, 40)
        put(KeyEvent.KEYCODE_COMMA, 51)
        put(KeyEvent.KEYCODE_PERIOD, 52)
        put(KeyEvent.KEYCODE_SLASH, 53)
    }

    /**
     * Fallback for keys missing from [KEYCODE_TO_EVDEV]: resolve the printed
     * character and map its US base position. [KeyEvent.unicodeChar] already
     * accounts for the event's `metaState` (shift is applied by Android), so
     * `A` and `a` both land on the `A` key position; the shift key itself
     * travels as its own down/up event for hardware keyboards. Ctrl/Alt
     * combos yield control characters with `unicodeChar == 0` and are caught
     * by the keycode table first, so they never reach this fallback wrongly.
     *
     * Soft-IME text must not be synthesised through here: characters arriving
     * via `InputConnection.commitText` go to the guest as text
     * (`WaylandTextInput`), and re-synthesising keys for them would double.
     */
    fun evdevCodeForUnicodeChar(unicodeChar: Int): Int? = when {
        unicodeChar in 'a'.code..'z'.code -> LETTER_EVDEV[unicodeChar - 'a'.code]
        unicodeChar in 'A'.code..'Z'.code -> LETTER_EVDEV[unicodeChar - 'A'.code]
        unicodeChar in '0'.code..'9'.code -> DIGIT_EVDEV[unicodeChar - '0'.code]
        unicodeChar == ' '.code -> 57
        unicodeChar == '\n'.code || unicodeChar == '\r'.code -> 28
        unicodeChar == '\t'.code -> 15
        unicodeChar == 127 -> 14 // DEL from unicodeChar is Backspace
        unicodeChar == '-'.code -> 12
        unicodeChar == '='.code -> 13
        unicodeChar == '['.code -> 26
        unicodeChar == ']'.code -> 27
        unicodeChar == ';'.code -> 39
        unicodeChar == '\''.code -> 40
        unicodeChar == '`'.code -> 41
        unicodeChar == '\\'.code -> 43
        unicodeChar == ','.code -> 51
        unicodeChar == '.'.code -> 52
        unicodeChar == '/'.code -> 53
        else -> null
    }

    /** Keycode table first, unicode/metaState fallback second. Null = not forwarded. */
    fun evdevCodeFor(event: KeyEvent): Int? =
        KEYCODE_TO_EVDEV[event.keyCode] ?: evdevCodeForUnicodeChar(event.unicodeChar)

    /**
     * Forwards one key event to [session] via [WaylandSession.sendKey].
     * Returns true when the event was consumed by the guest (caller should
     * not handle it further), false when it should keep propagating.
     *
     * - Only ACTION_DOWN/ACTION_UP are forwarded (`pressed` = down).
     * - Auto-repeat downs (`repeatCount > 0`) are consumed but not resent;
     *   repetition is the guest `wl_keyboard` repeat behaviour's job.
     * - Event source is intentionally not filtered: the IME path synthesises
     *   events with `SOURCE_UNKNOWN` (e.g. `GuestInputConnection`
     *   performEditorAction sends Enter through `activity.dispatchKeyEvent`)
     *   and those must reach the guest.
     *
     * Host activities that override `dispatchKeyEvent` themselves call this
     * first and return true on consumption:
     *
     * ```kotlin
     // in MainActivity, with the session published by DesktopHost.onSessionReady
     override fun dispatchKeyEvent(event: KeyEvent): Boolean =
         DesktopEvdevKeys.forwardKeyEvent(desktopSession, event) || super.dispatchKeyEvent(event)
     ```
     * In that case pass `autoRegisterKeyboard = false` to [DesktopHost] and do
     * not also call [registerKeyForwarding]. (Consumption semantics make an
     * accidental double registration harmless in the current implementation:
     * whichever hook consumes the event stops the other from seeing it.)
     *
     * Note: [WaylandSession.sendKey] no-ops while the session is detached,
     * but this function still reports consumption for a mapped key. Callers
     * with a possibly-detached session should pass null while inactive, as
     * [DesktopHost] does.
     */
    fun forwardKeyEvent(session: WaylandSession?, event: KeyEvent): Boolean {
        if (session == null) return false
        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val evdev = evdevCodeFor(event) ?: return false
        if (pressed && event.repeatCount > 0) return true
        session.sendKey(evdev, pressed)
        return true
    }
}

/**
 * Installs key forwarding on [activity] without a subclass `dispatchKeyEvent`
 * override, returning a handle whose [DesktopKeyForwardingHandle.close]
 * restores the previous state. This is the hook [DesktopHost] uses; call it
 * manually only when hosting a [WaylandSession] outside [DesktopHost].
 *
 * Two entry paths are covered, and consumption guarantees single-send:
 *
 * 1. Framework input: a [Window.Callback] wrapper intercepts
 *    `dispatchKeyEvent` before the activity. It must be installed before the
 *    window is added to the window manager to affect this path — [DesktopHost]
 *    installs it during first composition in `onCreate`, which precedes that
 *    in the stock `ComponentActivity.setContent` flow.
 * 2. IME-synthesised keys: `WaylandTextInput.GuestInputConnection` calls
 *    `activity.dispatchKeyEvent(...)` directly, which bypasses the window
 *    callback. Those events reach the decor view via
 *    `superDispatchKeyEvent`, so a decor-view `OnKeyListener` forwards them.
 *    The same listener also catches framework-delivered keys if the window
 *    callback wrapper was installed too late to be captured.
 *
 * In both paths a mapped, forwarded event is consumed (`true`), so the other
 * path never sees it. Unmapped keys fall through to the previous callback /
 * focused view unchanged.
 *
 * Limitations: installs at most once per activity (see `require` in the
 * implementation; close the previous handle first). The decor-view listener
 * slot is overwritten while registered — do not set your own decor-view
 * `OnKeyListener` at the same time. On close, the previous window callback is
 * restored only if the wrapper is still installed; the decor listener is
 * cleared.
 */
fun registerKeyForwarding(
    activity: ComponentActivity,
    sessionProvider: () -> WaylandSession?,
): DesktopKeyForwardingHandle {
    val window = activity.window
    val previousCallback = window?.callback
    require(previousCallback !is ForwardingWindowCallback) {
        "Desktop key forwarding already registered on this activity; " +
            "close the previous DesktopKeyForwardingHandle first."
    }

    var wrapper: ForwardingWindowCallback? = null
    if (previousCallback != null) {
        wrapper = ForwardingWindowCallback(previousCallback) { event ->
            DesktopEvdevKeys.forwardKeyEvent(sessionProvider(), event)
        }
        window?.callback = wrapper
    }

    val decorView = window?.decorView
    val decorListener = View.OnKeyListener { _, _, event ->
        DesktopEvdevKeys.forwardKeyEvent(sessionProvider(), event)
    }
    decorView?.setOnKeyListener(decorListener)

    val installedWrapper = wrapper
    val installedPrevious = previousCallback
    return DesktopKeyForwardingHandle {
        if (installedWrapper != null && window?.callback === installedWrapper) {
            window?.callback = installedPrevious
        }
        decorView?.setOnKeyListener(null)
    }
}

/** Convenience overload forwarding straight to one fixed [session]. */
fun registerKeyForwarding(
    activity: ComponentActivity,
    session: WaylandSession,
): DesktopKeyForwardingHandle = registerKeyForwarding(activity) { session }

/**
 * Handle for [registerKeyForwarding]. [close] is idempotent and must be
 * called when the desktop surface leaves composition (tab hide, activity
 * destroy) so the host activity stops swallowing keys for a dead session.
 */
class DesktopKeyForwardingHandle internal constructor(
    private val onClose: () -> Unit,
) : AutoCloseable {
    private var closed: Boolean = false

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            onClose()
        }
    }
}

/** [Window.Callback] delegate that intercepts only `dispatchKeyEvent`. */
private class ForwardingWindowCallback(
    private val delegate: Window.Callback,
    private val onKeyEvent: (KeyEvent) -> Boolean,
) : Window.Callback by delegate {

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean =
        if (event != null && onKeyEvent(event)) true else delegate.dispatchKeyEvent(event)
}

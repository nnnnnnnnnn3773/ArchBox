package com.archbox.terminal.host

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.archbox.app.R
import com.archbox.terminal.TermSession
import com.archbox.terminal.TerminalView
import kotlinx.coroutines.delay

// Cell metrics MUST mirror TerminalView (com.archbox.terminal.TerminalView):
// 13.sp monospace, 17.sp line height, LazyColumn padding 8.dp horizontal /
// 6.dp vertical. Keeping them identical is what makes this host's resize and
// TerminalView's internal resize converge (see KDoc limitations).
private val CELL_FONT_SIZE = 13.sp
private val CELL_LINE_HEIGHT = 17.sp
private const val RESIZE_DEBOUNCE_MS = 150L
private const val MAX_DIMENSION = 500

/**
 * Wiring host that binds a [TermSession] into the app-shell terminal slot.
 *
 * Responsibilities (everything else stays in [TerminalView]):
 *  - collects [TermSession.lines]/[TermSession.exitCode] on the main thread
 *    (StateFlows) for the empty/exited affordances below;
 *  - reports container size changes to the PTY via [TermSession.resize],
 *    debounced and only when the computed size actually changed;
 *  - optionally closes the session on dispose ([owned]);
 *  - exposes the header clear action as an accessibility action (see below).
 *
 * Slot/lifecycle contract (app-shell `TerminalScreen`/`ArchBoxApp`): the
 * slot content is disposed whenever the user leaves the Linux tab
 * (AnimatedContent swaps destinations), so production code must keep the
 * session in the host `MainActivity` (`remember` above `ArchBoxApp`) and
 * pass it in here — rebind on return is free because [TerminalView] reads
 * the StateFlows. See README-INTEGRATION.md.
 *
 * Clear action: there is NO clear API on [TermSession] (verified against
 * TermSession.kt — no `clear()`; only `sendInput`/`sendBytes`/`resize`/
 * `signal`/`close`), and the visible clear button belongs to the shell
 * header (`ArchBoxApp.onClearTerminal` -> `TerminalScreen.onClearClick`),
 * not to this slot. [onClear] is therefore not invoked by any button here;
 * the integrating `MainActivity` passes the *same* lambda to both
 * `ArchBoxApp(onClearTerminal = ...)` and this host. The lambda is exposed
 * on the container as a TalkBack "Clear terminal" action so it stays
 * reachable without duplicating header chrome. Until a `TermSession.clear()`
 * lands upstream, that lambda should be a documented no-op (README §Clear).
 *
 * Focus: [TerminalView] owns the hidden IME `BasicTextField` and requests
 * focus on it itself (its own `FocusRequester` + tap-to-focus). This host's
 * [FocusRequester] is attached to the root container only as an anchor for
 * the planned upstream change (a `focusRequester` parameter on
 * `TerminalView`); requesting it is a harmless no-op today. Do NOT add
 * `.focusable()` here — a focusable container would steal focus from
 * `TerminalView`'s hidden field and break soft-keyboard input.
 *
 * Known limitations (see README-INTEGRATION.md):
 *  - [TerminalView] ALSO auto-resizes from its inner text box. Identical
 *    metrics + the `currentRows`/`currentCols` guard + debounce make the
 *    two converge, but the clean fix is deleting the resize block from
 *    `TerminalView` upstream once this host is adopted.
 *  - Row count depends on an estimated extra-keys-row height (that row is
 *    `TerminalView`-internal); cols/rows can be off by ~1-2.
 *
 * @param session live session, or `null` before launch/after failure.
 * @param onClear clear callback bridged to the shell header (see above).
 * @param owned if true, [TermSession.close] runs (on a daemon thread —
 *   `close()` blocks up to ~1.6 s and must not run inline on main) when
 *   this host leaves composition. Keep `false` in production (session is
 *   owned by `MainActivity` and must survive tab switches); `true` is for
 *   previews/tests/ephemeral hosts only.
 * @param extraKeysEnabled forwarded to [TerminalView]; also used to
 *   estimate the height subtracted from the row calculation.
 */
@Composable
fun TerminalHost(
    session: TermSession?,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    owned: Boolean = false,
    extraKeysEnabled: Boolean = true,
) {
    val focusRequester = remember { FocusRequester() }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val clearLabel = stringResource(R.string.engine_terminal_clear)

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { size ->
                if (size != containerSize) containerSize = size
            }
            .focusRequester(focusRequester)
            .semantics {
                onClick(label = clearLabel) {
                    onClear()
                    true
                }
            },
    ) {
        val current = session
        if (current == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                // foundation-only text: this module deliberately avoids Material3
                // (same dependency choice as TerminalView itself).
                BasicText(text = stringResource(R.string.engine_terminal_no_session))
            }
        } else {
            TerminalHostContent(
                session = current,
                owned = owned,
                extraKeysEnabled = extraKeysEnabled,
                containerSize = containerSize,
                focusRequester = focusRequester,
            )
        }
    }
}

@Composable
private fun TerminalHostContent(
    session: TermSession,
    owned: Boolean,
    extraKeysEnabled: Boolean,
    containerSize: IntSize,
    focusRequester: FocusRequester,
) {
    // StateFlow collection on the main thread (TermSession thread rules).
    val lines by session.lines.collectAsState()
    val exitCode by session.exitCode.collectAsState()
    val density = LocalDensity.current

    // Measure one monospace cell with a real TextMeasurer (available in
    // Compose BOM 2025.02, ui-text >= 1.2) instead of guessing advance
    // widths. Fallback per-dimension is TerminalView's own estimate:
    // 13sp * 0.6 = 7.8sp advance, 17sp line height (sp -> px already
    // applies density.fontScale, for both paths).
    val textMeasurer = rememberTextMeasurer()
    val cellStyle = remember {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = CELL_FONT_SIZE,
            lineHeight = CELL_LINE_HEIGHT,
        )
    }
    val cellWidthPx = remember(textMeasurer, cellStyle, density.density, density.fontScale) {
        val measured = textMeasurer.measure(AnnotatedString("MMMMMMMMMM"), cellStyle)
            .size.width / 10f
        if (measured > 0f) {
            measured
        } else {
            with(density) { (CELL_FONT_SIZE * 0.6f).toPx() }
        }
    }
    val cellHeightPx = remember(textMeasurer, cellStyle, density.density, density.fontScale) {
        val measured = textMeasurer.measure(AnnotatedString("M"), cellStyle).size.height
        if (measured > 0) {
            measured.toFloat()
        } else {
            with(density) { CELL_LINE_HEIGHT.toPx() }
        }
    }

    // Anchor-only focus request (see TerminalHost KDoc): TerminalView
    // focuses its own hidden field. runCatching because requestFocus() on
    // a requester with no focusable target must never crash the host.
    LaunchedEffect(session) {
        runCatching { focusRequester.requestFocus() }
    }

    // Auto-resize, debounced: onSizeChanged -> delay collapses drags/
    // rotations into one SIGWINCH, and the currentRows/currentCols guard
    // makes repeat/duplicate reports (incl. TerminalView's own) no-ops.
    LaunchedEffect(session, containerSize, cellWidthPx, cellHeightPx, extraKeysEnabled) {
        if (containerSize.width <= 0 || containerSize.height <= 0) return@LaunchedEffect
        if (cellWidthPx <= 0f || cellHeightPx <= 0f) return@LaunchedEffect
        delay(RESIZE_DEBOUNCE_MS)
        // Subtract what TerminalView draws around its text box: 8.dp padding
        // on each horizontal side, 6.dp top/bottom, plus the extra-keys row
        // (~44.dp: 8.dp chip padding + text + 6.dp row padding; estimate —
        // TODO(upstream): expose the text-box size from TerminalView and
        // drop this arithmetic) or the 2.dp hidden IME field.
        val horizontalChromePx = with(density) { 16.dp.toPx() }
        val verticalChromePx = with(density) {
            (12.dp + if (extraKeysEnabled) 44.dp else 2.dp).toPx()
        }
        val cols = ((containerSize.width - horizontalChromePx) / cellWidthPx)
            .toInt().coerceIn(1, MAX_DIMENSION)
        val rows = ((containerSize.height - verticalChromePx) / cellHeightPx)
            .toInt().coerceIn(1, MAX_DIMENSION)
        if (rows != session.currentRows.value || cols != session.currentCols.value) {
            session.resize(rows, cols)
        }
    }

    // Only ever close here directly if we created/own the session. Production
    // passes owned=false: leaving the Linux tab disposes this host but the
    // shell must keep running. close() is idempotent but blocking, hence
    // the daemon thread (TermSession docs: prefer calling it off-main).
    DisposableEffect(session, owned) {
        onDispose {
            if (owned) {
                Thread({ session.close() }, "archpty-host-close-${session.pid}")
                    .apply { isDaemon = true }
                    .start()
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        TerminalView(
            session = session,
            modifier = Modifier.fillMaxSize(),
            extraKeysEnabled = extraKeysEnabled,
        )
        // Non-interactive hints only (no clickable/pointerInput, so taps
        // still reach TerminalView's tap-to-focus surface underneath).
        val exited = exitCode
        if (exited != null) {
            BasicText(
                text = stringResource(R.string.engine_terminal_shell_exited, exited),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp),
            )
        } else if (lines.isEmpty()) {
            BasicText(
                text = stringResource(R.string.engine_terminal_starting),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
            )
        }
    }
}

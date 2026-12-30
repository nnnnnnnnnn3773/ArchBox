package com.archbox.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.archbox.app.R

private const val ESC_CODE = 27
private const val BEL_CODE = 7
private const val DEL_CODE = 127

private val ESC_CHAR: Char = ESC_CODE.toChar()
private val BEL_CHAR: Char = BEL_CODE.toChar()
private val DEL_STRING: String = DEL_CODE.toChar().toString()

/**
 * Minimal terminal surface for a [TermSession] (M0/M3 level).
 *
 * Renders [TermSession.lines] as monospace text, strips escape sequences
 * with [AnsiStripper], auto-scrolls to the newest line, and reports its
 * measured size back via [TermSession.resize] (character-cell estimate:
 * 13sp font, 0.6em advance, 17sp line height).
 *
 * Input: tap the surface to focus a hidden (transparent) [BasicTextField];
 * typed text is diffed against what the field already held and forwarded
 * to [TermSession.sendInput] (`\n` from the IME becomes `\r`, as a real
 * terminal Enter does). Backspace forwards DEL characters. The extra-keys
 * row below the surface sends the usual escape sequences directly.
 *
 * NOT a VT100 emulator - by design at this milestone. Colour/SGR codes,
 * cursor addressing, alternate screen, scrolling regions and mouse
 * reporting are all discarded by [AnsiStripper]; full-screen apps such as
 * vim/less/top will therefore look wrong (their text still appears, just
 * laid out as a flat stream). See README-INTEGRATION.md "Limitations /
 * roadmap" - a real VT emulator (or embedding one) replaces this composable.
 *
 * Dependencies: `androidx.compose.foundation` + `ui` only (no Material3),
 * against Compose BOM 2024.10.01 or newer.
 */
@Composable
fun TerminalView(
    session: TermSession,
    modifier: Modifier = Modifier,
    extraKeysEnabled: Boolean = true,
    backgroundColor: Color = Color(0xFF101010),
    foregroundColor: Color = Color(0xFFE8E8E8),
) {
    val lines by session.lines.collectAsState()
    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val density = LocalDensity.current

    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }
    var typedBuffer by remember { mutableStateOf("") }
    var termSize by remember { mutableStateOf(IntSize.Zero) }

    fun dispatchTyped(raw: String) {
        if (raw.isEmpty()) return
        var out = raw
        if (ctrlActive && out.length == 1) {
            val ctrl = ctrlChar(out[0])
            if (ctrl != null) out = ctrl.toString()
            ctrlActive = false
        }
        if (altActive) {
            out = ESC_CHAR + out
            altActive = false
        }
        // IME Enter arrives as '\n'; terminals send CR.
        session.sendInput(out.replace("\n", "\r"))
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    // Auto-scroll: always stick to the newest line (M0 behaviour; a real
    // terminal would stop following once the user scrolls up).
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            try {
                listState.scrollToItem(lines.lastIndex)
            } catch (e: IllegalArgumentException) {
                // List shrank between check and scroll (transcript trim); next emission retries.
            }
        }
    }

    // Report a size-derived rows/cols to the PTY (shell re-wraps on SIGWINCH).
    LaunchedEffect(termSize) {
        if (termSize.width > 0 && termSize.height > 0) {
            val charWidthDp = with(density) { (TERMINAL_FONT_SIZE * 0.6f).toDp() }
            val lineHeightDp = with(density) { TERMINAL_LINE_HEIGHT.toDp() }
            val widthDp = with(density) { termSize.width.toDp() }
            val heightDp = with(density) { termSize.height.toDp() }
            val cols = (widthDp / charWidthDp).toInt().coerceIn(1, 500)
            val rows = (heightDp / lineHeightDp).toInt().coerceIn(1, 500)
            if (rows != session.currentRows.value || cols != session.currentCols.value) {
                session.resize(rows, cols)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { termSize = it }
                .clickable { focusRequester.requestFocus() },
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                itemsIndexed(lines) { _, rawLine ->
                    val stripped = remember(rawLine) { AnsiStripper.strip(rawLine) }
                    BasicText(
                        text = stripped.ifEmpty { " " },
                        style = TextStyle(
                            color = foregroundColor,
                            fontFamily = FontFamily.Monospace,
                            fontSize = TERMINAL_FONT_SIZE,
                            lineHeight = TERMINAL_LINE_HEIGHT,
                        ),
                    )
                }
            }
        }

        // Hidden soft-keyboard field: transparent text/cursor, 2dp tall.
        // The buffer is the diff baseline, so it is kept (not cleared per
        // keypress - that would swallow backspace on an empty field) and
        // reset after Enter / when it grows long. IME composition and
        // mid-buffer cursor edits are only approximated at this milestone.
        BasicTextField(
            value = typedBuffer,
            onValueChange = { newValue ->
                if (newValue != typedBuffer) {
                    var prefix = 0
                    val minLen = minOf(newValue.length, typedBuffer.length)
                    while (prefix < minLen && newValue[prefix] == typedBuffer[prefix]) {
                        prefix++
                    }
                    val deleted = typedBuffer.length - prefix
                    if (deleted > 0) {
                        session.sendInput(DEL_STRING.repeat(deleted))
                    }
                    val inserted = newValue.substring(prefix)
                    if (inserted.isNotEmpty()) {
                        dispatchTyped(inserted)
                    }
                    typedBuffer = if (inserted.contains('\n') || newValue.length > 128) {
                        ""
                    } else {
                        newValue
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .focusRequester(focusRequester),
            textStyle = TextStyle(
                color = Color.Transparent,
                fontSize = TERMINAL_FONT_SIZE,
                fontFamily = FontFamily.Monospace,
            ),
            cursorBrush = SolidColor(Color.Transparent),
            singleLine = false,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
        )

        if (extraKeysEnabled) {
            ExtraKeysRow(
                isCtrlActive = ctrlActive,
                isAltActive = altActive,
                onCtrlToggle = { ctrlActive = !ctrlActive },
                onAltToggle = { altActive = !altActive },
                onSequence = { sequence ->
                    var out = sequence
                    if (altActive) {
                        out = ESC_CHAR + out
                        altActive = false
                    }
                    session.sendInput(out)
                },
            )
        }
    }
}

private val TERMINAL_FONT_SIZE = 13.sp
private val TERMINAL_LINE_HEIGHT = 17.sp

/**
 * Ctrl transformation for a single typed character: `a`-`z`/`A`-`Z`/`@`-`_`
 * map to byte `code and 0x1f` (Ctrl-A = 0x01 ... Ctrl-Z = 0x1A, Ctrl-[ = ESC,
 * Ctrl-\ = 0x1C, Ctrl-] = 0x1D, Ctrl-^ = 0x1E, Ctrl-_ = 0x1F, Ctrl-@ = 0x00),
 * space = NUL, and `?` = DEL (the traditional Ctrl-?).
 */
internal fun ctrlChar(c: Char): Char? {
    return when {
        c == '?' -> DEL_CODE.toChar()
        c == ' ' -> 0.toChar()
        c in 'a'..'z' || c in 'A'..'Z' || c in '@'..'_' ->
            (c.uppercaseChar().code and 0x1f).toChar()
        else -> null
    }
}

/**
 * Extra-keys row: Esc / Ctrl (sticky toggle) / Alt (sticky toggle) / Tab /
 * Home / End / PgUp / PgDn / arrows. Toggles apply to the next typed
 * character (or the next extra-key sequence for Alt) and then clear.
 * Stateless apart from what the caller hoists - [TerminalView] owns that.
 */
@Composable
fun ExtraKeysRow(
    isCtrlActive: Boolean,
    isAltActive: Boolean,
    onCtrlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onSequence: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val esc = ESC_CHAR
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF1C1C1C))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Key legends stay literal (universal key caps); only the TalkBack
        // descriptions are localized.
        KeyChip(
            label = "Esc",
            description = stringResource(R.string.engine_terminal_key_escape_desc),
            onClick = { onSequence(esc.toString()) },
        )
        KeyChip(
            label = "Ctrl",
            description = stringResource(R.string.engine_terminal_key_ctrl_desc),
            active = isCtrlActive,
            onClick = onCtrlToggle,
        )
        KeyChip(
            label = "Alt",
            description = stringResource(R.string.engine_terminal_key_alt_desc),
            active = isAltActive,
            onClick = onAltToggle,
        )
        KeyChip(
            label = "Tab",
            description = stringResource(R.string.engine_terminal_key_tab_desc),
            onClick = { onSequence("\t") },
        )
        KeyChip(
            label = "Home",
            description = stringResource(R.string.engine_terminal_key_home_desc),
            onClick = { onSequence("$esc[H") },
        )
        KeyChip(
            label = "End",
            description = stringResource(R.string.engine_terminal_key_end_desc),
            onClick = { onSequence("$esc[F") },
        )
        KeyChip(
            label = "PgUp",
            description = stringResource(R.string.engine_terminal_key_pgup_desc),
            onClick = { onSequence("$esc[5~") },
        )
        KeyChip(
            label = "PgDn",
            description = stringResource(R.string.engine_terminal_key_pgdn_desc),
            onClick = { onSequence("$esc[6~") },
        )
        KeyChip(
            label = "Left",
            description = stringResource(R.string.engine_terminal_key_left_desc),
            onClick = { onSequence("$esc[D") },
        )
        KeyChip(
            label = "Up",
            description = stringResource(R.string.engine_terminal_key_up_desc),
            onClick = { onSequence("$esc[A") },
        )
        KeyChip(
            label = "Down",
            description = stringResource(R.string.engine_terminal_key_down_desc),
            onClick = { onSequence("$esc[B") },
        )
        KeyChip(
            label = "Right",
            description = stringResource(R.string.engine_terminal_key_right_desc),
            onClick = { onSequence("$esc[C") },
        )
    }
}

@Composable
private fun KeyChip(
    label: String,
    description: String,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .background(
                color = if (active) Color(0xFF7A5C00) else Color(0xFF2E2E2E),
                shape = RoundedCornerShape(4.dp),
            )
            .semantics { contentDescription = description }
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = Color(0xFFE8E8E8),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            ),
        )
    }
}

/**
 * Basic ANSI stripper (NOT a VT emulator): removes escape sequences so the
 * underlying text can be rendered as plain monospace lines.
 *
 * Dropped: CSI sequences (`ESC [ ... final`, incl. all SGR colour `<ESC>[0m`
 * style codes, cursor movement and erase), OSC (`ESC ] ... BEL|ST`),
 * DCS/SOS/PM/APC strings, character-set designations (`ESC ( B`), and any
 * other two-character escape. Remaining C0 controls (except tab, expanded
 * to four spaces) and DEL are dropped. An unterminated sequence at end of
 * input is dropped.
 *
 * Safe to apply per finished line: CSI/OSC sequences never contain `\n`,
 * and [TermSession.lines] are derived from the cumulative transcript, so a
 * sequence split across read chunks is whole again by the time it renders.
 */
object AnsiStripper {

    fun strip(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        val len = input.length
        while (i < len) {
            val c = input[i]
            when {
                c == ESC_CHAR -> {
                    if (i + 1 >= len) break
                    i = consumeEscape(input, i)
                }
                c == '\t' -> {
                    sb.append("    ")
                    i++
                }
                c.code < 0x20 || c.code == DEL_CODE -> i++ // drop other controls (BEL, etc.)
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    /** @return index just past the escape sequence starting at [start] (an ESC). */
    private fun consumeEscape(input: String, start: Int): Int {
        val len = input.length
        return when (input[start + 1]) {
            '[' -> { // CSI: parameter/intermediate bytes until final 0x40-0x7E
                var j = start + 2
                while (j < len && input[j] !in '@'..'~') j++
                if (j < len) j + 1 else len
            }
            ']', 'P', 'X', '^', '_' -> skipString(input, start + 2) // OSC/DCS/SOS/PM/APC
            '(', ')', '*', '+' -> minOf(len, start + 3) // charset designation, one more char
            else -> minOf(len, start + 2) // any other two-char escape
        }
    }

    /** Skips until BEL or ESC-\ (ST), inclusive; unterminated runs to end. */
    private fun skipString(input: String, from: Int): Int {
        var j = from
        while (j < input.length) {
            val c = input[j]
            if (c == BEL_CHAR) return j + 1
            if (c == ESC_CHAR && j + 1 < input.length && input[j + 1] == '\\') return j + 2
            j++
        }
        return input.length
    }
}

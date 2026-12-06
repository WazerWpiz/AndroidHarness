package com.androidharness.app.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.agent.AgentCursor
import com.androidharness.app.workspace.normalizeRelPath

/**
 * Live pair-coding session state for one open file: the agent's edit anchor,
 * its one-sentence explanation, and the caret overlay geometry.
 *
 * The caret marks the anchor line, not a per-character typing position: there
 * is no OT/CRDT here, so the agent edits while the user watches, and the user
 * edits while the agent is stopped. Word wrap, gutter width, font scale and
 * IME all shift the real geometry, so the overlay reads the editor view's own
 * `getCharOffsetX/Y`; the pure helpers below are the no-wrap math the tests pin.
 */

/** True when a draft/cursor path names the open file (workspace keys are suffix-matched). */
internal fun matchesOpenFile(draftPath: String, openPath: String): Boolean {
    val draft = normalizeRelPath(draftPath)
    val open = normalizeRelPath(openPath)
    return draft == open || draft.endsWith("/$open")
}

/** Char range of a 1-based line, newline excluded; null when the line does not exist. */
internal fun lineRange(text: String, lineOneBased: Int): IntRange? {
    if (lineOneBased < 1 || text.isEmpty()) return null
    var line = 1
    var start = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\r' || c == '\n') {
            if (line == lineOneBased) return start until i
            i += if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') 2 else 1
            line++
            start = i
        } else i++
    }
    return if (line == lineOneBased && start < text.length) start until text.length else null
}

/** Pixels from the top of the visible editor to a 0-based line, before word wrap. */
internal fun caretYOffset(lineZeroBased: Int, rowHeightPx: Int, offsetYPx: Int): Int =
    lineZeroBased * rowHeightPx - offsetYPx

/** Pixels from the left of the visible editor to a 0-based column, before word wrap. */
internal fun caretXOffset(columnZeroBased: Int, charWidthPx: Float, gutterWidthPx: Int, offsetXPx: Int): Float =
    gutterWidthPx + columnZeroBased * charWidthPx - offsetXPx

/** Where to draw the agent caret inside the editor box, in view pixels. */
internal data class AgentCaretGeometry(val xPx: Float, val yPx: Float, val rowHeightPx: Int, val visible: Boolean)

/** The agent's cursor for this file, if its live draft targets the open path. */
internal fun AgentCursor?.forOpenFile(openPath: String): AgentCursor? =
    this?.takeIf { matchesOpenFile(it.path, openPath) }

/** Thin caret bar plus an "Agen" pill, drawn at the agent's edit anchor. */
@Composable
internal fun LivePairCaret(rowHeightPx: Int) {
    val height = with(LocalDensity.current) { rowHeightPx.toDp() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(2.dp).height(height).background(MaterialTheme.colorScheme.primary))
        Surface(color = MaterialTheme.colorScheme.primary,
            shape = RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)) {
            Text(stringResource(R.string.live_pair_agent), style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }
}

/** One-line strip above the code: what the agent is doing now, plus Stop. */
@Composable
internal fun LivePairStrip(explanation: String, running: Boolean, onStop: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.live_pair_agent), style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Text(explanation, style = MaterialTheme.typography.labelMedium, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
            }
            if (running) androidx.compose.material3.TextButton(onClick = onStop) {
                Text(stringResource(R.string.live_pair_stop))
            }
        }
    }
}

/** "Baris N — Ini apa?" chip shown when the user taps a line without selecting text. */
@Composable
internal fun LineAskChip(line: Int, onAsk: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.live_pair_line, line),
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            androidx.compose.material3.TextButton(onClick = onAsk) {
                Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.live_pair_what_is_this))
            }
        }
    }
}

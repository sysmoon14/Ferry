package dev.sysmoon.ferry.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.LocalContentColor

/**
 * A row of a long list: a logo or a time, a title with a line under it, and a tag at the end. It looks
 * like the TV library's list item, but the highlight is only drawn: that one sets up a shadow, a
 * border, a scale and three animations for every row, which a list pays for each time it moves on.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FerryRow(
    onClick: () -> Unit,
    headline: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val armed = remember { booleanArrayOf(false) }
    Row(
        modifier.fillMaxWidth().heightIn(min = if (supporting == null) 48.dp else 64.dp)
            .onFocusChanged { focused = it.isFocused }
            .drawBehind {
                val round = CornerRadius(12.dp.toPx())
                if (focused) {
                    val w = 2.dp.toPx()
                    drawRoundRect(FerryColors.FocusFill, cornerRadius = round)
                    drawRoundRect(FerryColors.Gold, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), round, Stroke(w))
                } else if (selected) drawRoundRect(FerryColors.Navy, cornerRadius = round)
            }
            .semantics { this.selected = selected }
            // Holding OK opens a menu in its own window, which gets the release: left to itself, the
            // clickable below then took the next press of OK for the end of that hold and ignored it.
            .onPreviewKeyEvent { e ->
                if (onLongClick == null || (e.key != Key.DirectionCenter && e.key != Key.Enter && e.key != Key.NumPadEnter)) return@onPreviewKeyEvent false
                when {
                    e.type == KeyEventType.KeyUp -> if (armed[0]) { armed[0] = false; onClick() }
                    e.nativeKeyEvent.repeatCount == 0 -> armed[0] = true
                    armed[0] -> { armed[0] = false; onLongClick() }
                }
                true
            }
            .combinedClickable(interactionSource = null, indication = null, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (selected) FerryColors.Gold else FerryColors.Text) {
            if (leading != null) Box(Modifier.padding(end = 8.dp)) { leading() }
            Column(Modifier.weight(1f)) {
                headline()
                supporting?.invoke()
            }
            if (trailing != null) Box(Modifier.padding(start = 8.dp)) { trailing() }
        }
    }
}

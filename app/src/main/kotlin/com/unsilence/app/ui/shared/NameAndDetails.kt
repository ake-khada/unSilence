package com.unsilence.app.ui.shared

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import com.unsilence.app.ui.theme.AppType

/**
 * Keep a compact line when possible. If the details would leave only a few letters,
 * let the name use the full width and move the details below when necessary.
 * Each slot supplies one child. Both are measured once, including at large font scales.
 */
@Composable
internal fun NameAndDetails(
    modifier: Modifier,
    gap: Dp,
    detailsAtEnd: Boolean = false,
    name: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    val fontSize = AppType.bodySmall
    Layout(modifier = modifier, content = {
        name()
        details()
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val info = children[1].measure(loose)
        val gapPx = gap.roundToPx()
        val remaining = constraints.maxWidth - info.width - gapPx
        val label = children[0].measure(
            if (remaining < fontSize.toPx() * 4) loose else loose.copy(maxWidth = remaining),
        )
        val stacked = label.width > remaining
        val height = if (stacked) label.height + info.height else maxOf(label.height, info.height)
        layout(constraints.maxWidth, height) {
            label.placeRelative(0, if (stacked) 0 else (height - label.height) / 2)
            val x = when {
                detailsAtEnd -> constraints.maxWidth - info.width
                stacked -> 0
                else -> label.width + gapPx
            }
            info.placeRelative(x, if (stacked) label.height else (height - info.height) / 2)
        }
    }
}

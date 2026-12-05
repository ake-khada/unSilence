package com.unsilence.app.ui.shared

import com.unsilence.app.ui.theme.LightPalette
import com.unsilence.app.ui.theme.DarkPalette
import com.unsilence.app.ui.theme.AppColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private fun dividerBrush(color: Color) = Brush.horizontalGradient(
    0f to Color.Transparent,
    0.3f to color,
    0.7f to color,
    1f to Color.Transparent,
)

private val darkBrush = dividerBrush(DarkPalette.divider)
private val lightBrush = dividerBrush(LightPalette.divider)
internal val FeedDividerBrush: Brush
    @Composable get() = if (AppColors === DarkPalette) darkBrush else lightBrush

@Composable
fun FeedDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(FeedDividerBrush),
    )
}

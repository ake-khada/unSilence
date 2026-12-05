package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.AppType
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Surface2

/**
 * Loading skeleton for a feed card — animated shimmer gradient.
 *
 * Shows avatar placeholder, name bar, and two text lines.
 * Used as content placeholder while events are loading.
 */
@Composable
fun ShimmerEventCard(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val progress by transition.animateFloat(
        initialValue  = 0f,
        targetValue   = 1f,
        animationSpec = infiniteRepeatable(
            animation  = tween(durationMillis = 800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "shimmer-progress",
    )
    // Animated color read happens INSIDE the draw lambda — reading `progress`
    // in composition recomposed the whole skeleton every animation frame.
    val shimmer = Modifier.drawBehind { drawRect(lerp(Surface1, Surface2, progress)) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
    ) {
        // Header: avatar + name + timestamp
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(Sizing.avatar)
                    .clip(CircleShape)
                    .then(shimmer),
            )
            Spacer(Modifier.width(AppType.card.gap))
            Box(
                modifier = Modifier
                    .width(120.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .then(shimmer),
            )
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .width(32.dp)
                    .height(12.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .then(shimmer),
            )
        }
        Spacer(Modifier.height(AppType.card.gap))

        // Text lines
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
                .clip(RoundedCornerShape(2.dp))
                .then(shimmer),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.75f)
                .height(14.dp)
                .clip(RoundedCornerShape(2.dp))
                .then(shimmer),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.5f)
                .height(14.dp)
                .clip(RoundedCornerShape(2.dp))
                .then(shimmer),
        )
    }
}

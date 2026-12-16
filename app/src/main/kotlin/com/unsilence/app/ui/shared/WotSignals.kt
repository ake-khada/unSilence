package com.unsilence.app.ui.shared

import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.FeedWotSignal
import com.unsilence.app.data.relay.ImpersonationRisk
import com.unsilence.app.data.relay.wotFeedSignal
import com.unsilence.app.ui.theme.BorderSubtle
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.feed.relativeTime

/** An optional content time alongside the independent grapevine signal. */
@Composable
fun WotFeedMetaTimestamp(
    lookup: WotLookup?,
    mode: FeedWotDisplayMode,
    createdAt: Long?,
    modifier: Modifier = Modifier,
    timestampColor: Color = TextSecondary,
    timestampFontSize: TextUnit = AppTextStyles.metadata.fontSize,
    beforeTimestamp: (@Composable () -> Unit)? = null,
) {
    val signal = wotFeedSignal(lookup, mode)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (signal != null) {
            val (text, color) = when (signal) {
                is FeedWotSignal.Rank -> signal.rank.toString() to
                    if (signal.distrusted) Like else wotTierColor(signal.rank)
                FeedWotSignal.Absent -> "-" to Text3
                is FeedWotSignal.Distant -> "${signal.hops} hops" to Zap
                is FeedWotSignal.Distrusted -> "!" to Like
            }
            Text(
                text = text,
                color = color,
                style = AppTextStyles.metadata,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
            if (createdAt != null) {
                Text(
                    text = " · ",
                    color = Text3,
                    style = AppTextStyles.metadata,
                    maxLines = 1,
                )
            }
        }
        if (createdAt != null) {
            beforeTimestamp?.invoke()
            RelativeTimestamp(createdAt, timestampColor, timestampFontSize)
        }
    }
}

@Composable
private fun RelativeTimestamp(createdAt: Long, color: Color, fontSize: TextUnit) {
    Text(
        text = relativeTime(createdAt, LocalMinuteClock.current.value),
        color = color,
        style = AppTextStyles.metadata,
        fontSize = fontSize,
        maxLines = 1,
        overflow = TextOverflow.Clip,
    )
}

fun hasWotFeedSignal(lookup: WotLookup?, mode: FeedWotDisplayMode): Boolean =
    wotFeedSignal(lookup, mode) != null

@Composable
fun WotInlineLabel(
    assertion: WotAssertionEntity,
    prefix: String = "WoT",
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 10.5.appSp,
    lineHeight: TextUnit = 12.appSp,
    prefixFontWeight: FontWeight = FontWeight.Medium,
    numeralFontWeight: FontWeight = FontWeight.SemiBold,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = prefix,
            color = Text3,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = prefixFontWeight,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Spacer(Modifier.width(4.dp))
        val numeralModifier = if (onClick != null) {
            Modifier.clickable(onClick = onClick)
        } else {
            Modifier
        }
        Text(
            text = assertion.rank.toString(),
            color = wotTierColor(assertion.rank),
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = numeralFontWeight,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            modifier = numeralModifier,
        )
    }
}

@Composable
fun WotSearchSignal(
    lookup: WotLookup?,
    modifier: Modifier = Modifier,
) {
    when (lookup) {
        is WotLookup.Scored -> WotInlineLabel(
            assertion = lookup.assertion,
            modifier = modifier,
            fontSize = 11.appSp,
            lineHeight = 12.appSp,
            numeralFontWeight = FontWeight.SemiBold,
        )
        WotLookup.Absent -> Text(
            text = "–",
            color = Text3,
            style = AppTextStyles.caption,
            lineHeight = 12.appSp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            modifier = modifier,
        )
        WotLookup.Pending, null -> Unit
    }
}

@Composable
fun WotImpersonationBadge(
    risk: ImpersonationRisk,
    modifier: Modifier = Modifier,
    showLabel: Boolean = true,
) {
    val explanation = "Possible impersonation: name matches ${risk.protectedProfile.displayLabel}"
    Row(
        modifier = modifier.clearAndSetSemantics {
            contentDescription = explanation
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "⚠",
            color = Zap,
            fontSize = 10.appSp,
            lineHeight = 11.appSp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        if (showLabel) {
            Spacer(Modifier.width(3.dp))
            Text(
                text = "name match: ${risk.protectedProfile.displayLabel}",
                color = Zap.copy(alpha = 0.92f),
                style = AppTextStyles.caption,
                lineHeight = 12.appSp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun WotTierDot(
    rank: Int,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(wotTierColor(rank))
            .border(1.dp, Background.copy(alpha = 0.65f), CircleShape),
    )
}

@Composable
fun WotBreakdownProvenance(
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Surface2)
            .border(1.dp, BorderSubtle, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(Mint),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            color = TextSecondary,
            style = AppTextStyles.caption,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun wotTierColor(rank: Int): Color = when {
    rank >= 70 -> Mint
    rank >= 40 -> Zap
    else -> Like
}

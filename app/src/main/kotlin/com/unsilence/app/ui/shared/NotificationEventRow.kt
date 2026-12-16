package com.unsilence.app.ui.shared

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.HowToVote
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.ui.common.AvatarAsyncImage
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import com.unsilence.app.data.memory.NotificationActor
import com.unsilence.app.data.memory.NotificationRow
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap

/**
 * Notification rows share ONE typography rhythm across every type — replies,
 * mentions, likes, boosts, zaps — so the grouped and single layouts read as one
 * system (see notifications_grouped_hybrid_layout.html).
 *
 *   • Single  → type icon → avatar + name → time, then the action
 *   • Grouped → type icon → overlapping actor strip → time, then counts and action
 * The screen supplies the shared content card below this activity header. Raw
 * notification snippets are never used as a second, unmoderated content renderer.
 */
@Composable
fun NotificationEventRow(
    row: NotificationRow,
    wotLookups: Map<String, WotLookup> = emptyMap(),
    feedWotDisplayMode: FeedWotDisplayMode = FeedWotDisplayMode.NUMBERS,
    onNoteClick: (String) -> Unit,
    onProfileClick: (String) -> Unit,
) {
    when (row) {
        is NotificationRow.Single -> SingleNotificationRow(row, wotLookups, feedWotDisplayMode, onNoteClick, onProfileClick)
        is NotificationRow.Grouped -> GroupedNotificationRow(row, wotLookups, feedWotDisplayMode, onNoteClick, onProfileClick)
    }
}

// ── Shared notification typography ──────────────────────────────────────────
// One rhythm for every row type. Line height = AppType.bodyLarge (15sp): the
// type-scale step that fits two bodySmall (13sp) lines just inside the 32dp
// avatar. The φ spacing splits (12/20) bracket it — 12 would clip 13sp text, 20
// is too airy — so the type-scale step is the correct compact anchor, snapped to
// a named token rather than a raw literal.

// Trim the leading above the first line and below the last, and center glyphs
// within each line box. Without this, lineHeight (15sp) on 13sp text distributes
// the extra leading proportionally — more above each line — so the glyph mass
// sits low and the block reads slightly below the avatar's centre. Trimming lets
// the Row's CenterVertically center the actual glyphs, not the padded box.
private val NotifTextStyle = TextStyle(
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both,
    ),
)

/** Compact notification text. Only the action may wrap in a narrow header. */
@Composable
private fun NotificationPrimaryText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = TextPrimary,
    fontWeight: FontWeight = FontWeight.Normal,
    maxLines: Int = 1,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = AppType.bodySmall,
        lineHeight = AppType.bodyLarge,
        fontWeight = fontWeight,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        style = NotifTextStyle,
    )
}

/** Right-edge timestamp — caption scale. */
@Composable
private fun NotificationTimestamp(
    createdAt: Long,
    lookup: WotLookup? = null,
    mode: FeedWotDisplayMode = FeedWotDisplayMode.OFF,
    modifier: Modifier = Modifier,
) {
    WotFeedMetaTimestamp(
        lookup = lookup,
        mode = mode,
        createdAt = createdAt,
        modifier = modifier,
        timestampColor = TextSecondary,
    )
}

@Composable
private fun SingleNotificationRow(
    row: NotificationRow.Single,
    wotLookups: Map<String, WotLookup>,
    feedWotDisplayMode: FeedWotDisplayMode,
    onNoteClick: (String) -> Unit,
    onProfileClick: (String) -> Unit,
) {
    NotificationActivityHeader(
        meta = notifMeta(row.notifType),
        modifier = Modifier.clickable(enabled = row.targetNoteId != null) {
            row.targetNoteId?.let { onNoteClick(it) }
        },
        name = notificationActorLabel(row.actorDisplayName, row.actorName, row.actorPubkey),
        actors = {
            NotificationAvatar(row.actorPubkey, row.actorPicture, Modifier.clickable { onProfileClick(row.actorPubkey) })
        },
        timestamp = {
            NotificationTimestamp(row.createdAt, lookup = wotLookups[row.actorPubkey], mode = feedWotDisplayMode)
        },
    )
}

internal fun notificationActorLabel(displayName: String?, name: String?, pubkey: String) =
    displayName?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }
        ?: "${pubkey.take(6)}…${pubkey.takeLast(4)}"

/** Visual slots only. A private notification supplies its own protected avatar and navigation. */
@Composable
internal fun NotificationActivityHeader(
    meta: NotifMeta,
    modifier: Modifier = Modifier,
    name: String? = null,
    actors: @Composable () -> Unit,
    timestamp: @Composable () -> Unit,
    summary: @Composable () -> Unit = {
        NotificationPrimaryText(meta.actionText, color = TextSecondary, maxLines = 2)
    },
) {
    Column(modifier.fillMaxWidth().padding(horizontal = Spacing.medium, vertical = Spacing.small)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = Sizing.avatar),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(meta.icon, contentDescription = null, tint = meta.tint, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(Spacing.small))
            actors()
            if (name == null) {
                Spacer(Modifier.weight(1f))
                timestamp()
            } else {
                Spacer(Modifier.width(Spacing.small))
                NameAndDetails(
                    modifier = Modifier.weight(1f),
                    gap = Spacing.small,
                    detailsAtEnd = true,
                    name = { NotificationPrimaryText(name, fontWeight = FontWeight.SemiBold) },
                    details = timestamp,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        summary()
    }
}

/**
 * Grouped reactions/reposts/zaps retain their actor sheet and anonymous totals:
 *   1. type icon → overlapping actor strip → timestamp (right edge)
 *   2. "N liked/boosted/zapped your note" (+ summed sats for zaps)
 * Content is rendered separately, once per group rather than once per actor.
 */
@Composable
private fun GroupedNotificationRow(
    row: NotificationRow.Grouped,
    wotLookups: Map<String, WotLookup>,
    feedWotDisplayMode: FeedWotDisplayMode,
    onNoteClick: (String) -> Unit,
    onProfileClick: (String) -> Unit,
) {
    val meta = notifMeta(row.notifType)
    val groupedSignalLookup = row.actors
        .asSequence()
        .mapNotNull { actor -> actor.pubkey?.let { wotLookups[it] } }
        .firstOrNull { hasWotFeedSignal(it, feedWotDisplayMode) }
    var showActors by remember { mutableStateOf(false) }
    NotificationActivityHeader(
        meta = meta,
        modifier = Modifier.clickable(enabled = row.targetNoteId != null) {
            row.targetNoteId?.let { onNoteClick(it) }
        },
        actors = { ActorStrip(row.actors, row.people) { showActors = true } },
        timestamp = {
            NotificationTimestamp(row.mostRecentAt, lookup = groupedSignalLookup, mode = feedWotDisplayMode)
        },
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            NotificationPrimaryText(text = row.people.toString(), fontWeight = FontWeight.SemiBold)
            NotificationPrimaryText(
                text = if (row.notifType == "zap" && row.targetNoteId == null) "zapped you" else meta.actionText,
                color = TextSecondary,
            )
            if (row.notifType == "zap" && row.sumSats > 0) {
                NotificationPrimaryText(
                    text = "· ${formatSats(row.sumSats)} sats",
                    color = Zap,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        if (row.unverifiedCount > 0) {
            NotificationPrimaryText("${row.unverifiedCount} unverified", color = TextSecondary)
        }
    }

    if (showActors) {
        NotificationActorSheet(
            row = row,
            onProfileClick = onProfileClick,
            onDismiss = { showActors = false },
        )
    }
}

internal val NotificationAvatarSize = 27.dp

@Composable
internal fun Modifier.notificationAvatar(): Modifier =
    size(NotificationAvatarSize).clip(CircleShape).border(2.dp, Background, CircleShape)

@Composable
private fun NotificationAvatar(pubkey: String?, picture: String?, modifier: Modifier = Modifier) {
    Box(modifier.notificationAvatar()) {
        if (pubkey != null) {
            IdentIcon(pubkey = pubkey, modifier = Modifier.fillMaxSize())
            if (!picture.isNullOrBlank()) {
                AvatarAsyncImage(
                    model = rememberAvatarImageRequest(picture, NotificationAvatarSize, pubkey),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            Box(modifier = Modifier.fillMaxSize().background(Surface2))
        }
    }
}

/**
 * Overlapping avatar strip. Up to five actor avatars at 27dp with a 2dp black
 * ring, drawn with a negative gap so each laps the previous; a "+N" chip closes
 * the strip when more actors remain.
 */
@Composable
private fun ActorStrip(
    actors: List<NotificationActor>,
    people: Int,
    onClick: () -> Unit,
) {
    val shown = actors.take(5)
    Row(
        horizontalArrangement = Arrangement.spacedBy((-7).dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        shown.forEach { actor ->
            NotificationAvatar(actor.pubkey, actor.picture)
        }
        val extra = people - shown.size
        if (extra > 0) {
            Box(
                modifier = Modifier
                    .notificationAvatar()
                    .background(Surface2),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+$extra",
                    color = TextSecondary,
                    style = AppTextStyles.caption,
                    maxLines = 1,
                )
            }
        }
    }
}

internal fun formatSats(sats: Long): String = when {
    sats >= 1_000_000 -> "%.1fM".format(sats / 1_000_000.0)
    sats >= 1_000 -> "%.1fk".format(sats / 1_000.0)
    else -> sats.toString()
}

// ── Helpers ───────────────────────────────────────────────────────────────────

internal data class NotifMeta(
    val icon: ImageVector,
    val tint: Color,
    val actionText: String,
)

@Composable
internal fun notifMeta(notifType: String): NotifMeta = when (notifType) {
    "reaction" -> NotifMeta(Icons.Filled.Favorite, Like, "liked your note")
    "reply" -> NotifMeta(Icons.Outlined.ChatBubbleOutline, Brand, "replied to your note")
    "poll_vote" -> NotifMeta(Icons.Filled.HowToVote, Brand, "voted on your poll")
    "repost" -> NotifMeta(Icons.Filled.Repeat, Brand, "boosted your note")
    "zap" -> NotifMeta(Icons.Filled.ElectricBolt, Zap, "zapped your note")
    else -> NotifMeta(Icons.Filled.AlternateEmail, TextSecondary, "mentioned you")
}

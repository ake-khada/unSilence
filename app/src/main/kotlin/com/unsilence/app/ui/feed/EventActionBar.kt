package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.wallet.ZapRequest
import com.unsilence.app.ui.common.LocalOpenZapSettings
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.LocalZapPreferences
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Zap
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Full-width engagement action bar: chevron · reply · repost/quote · react · zap · share.
 *
 * Owns the repost strip, zap picker/wallet dialogs, and share intent.
 * Consumes engagement state and action callbacks directly.
 */
@Composable
internal fun EventActionBar(
    noteId: String,
    // Id the zap optimistic state / flash are keyed under — model.engagementId,
    // which differs from noteId for reposts (engagementId = inner note). Defaults
    // to noteId so non-repost callers are unaffected. Keep noteId for the Quote
    // action; only the zap-flash match uses this.
    zapTargetId: String = noteId,
    replyCount: Int,
    repostCount: Int,
    reactionCount: Int,
    zapTotalSats: Long,
    hasReacted: Boolean,
    reactionPending: Boolean = false,
    hasReposted: Boolean,
    repostPending: Boolean = false,
    hasZapped: Boolean,
    isNwcConfigured: Boolean,
    isZapLoading: Boolean,
    extraZapSats: Long,
    zapFlash: NoteActionsViewModel.ZapFlashState?,
    zapEnabled: Boolean = true,
    drawerOpen: Boolean = false,
    onChevronTap: () -> Unit,
    onNoteClick: () -> Unit,
    onComment: () -> Unit,
    onReact: () -> Unit,
    onReactLongPress: () -> Unit,
    pinnedEmojis: List<com.unsilence.app.data.memory.CustomEmoji> = emptyList(),
    onReactWithEmoji: (com.unsilence.app.data.memory.CustomEmoji) -> Unit,
    onRepost: () -> Unit,
    onQuote: (String) -> Unit,
    onZap: (ZapRequest) -> Unit,
    onSaveNwcUri: (String) -> Unit,
    modifier: Modifier = Modifier,
    privateRoom: Boolean = false,
) {
    val showSnackbar = LocalShowSnackbar.current
    val openZapSettings = LocalOpenZapSettings.current
    val prefs = LocalZapPreferences.current
    val firstPreset = prefs.presets.firstOrNull()
    val defaultZapAmount = firstPreset?.amountSats ?: 21L
    val defaultZapMessage = firstPreset?.message
    val defaultIsPrivate = prefs.defaultPrivate
    var showRepostStrip   by remember { mutableStateOf(false) }
    var showZapPicker     by remember { mutableStateOf(false) }

    var zapFlashTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(zapFlash) {
        if (zapFlash != null && zapFlash.noteId == zapTargetId && zapFlash.success) {
            zapFlashTrigger++
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onNoteClick() }
            .padding(bottom = AppType.card.gap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 5 action slots: reply · repost/quote · react · zap · dropdown chevron
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            EventActionButton(
                icon               = Icons.Outlined.ChatBubbleOutline,
                count              = replyCount,
                contentDescription = "Replies",
                onClick            = onComment,
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Box {
                EventActionButton(
                    icon               = Icons.Filled.Repeat,
                    count              = repostCount,
                    contentDescription = if (repostPending) "Boost update pending" else "Reposts",
                    pending            = repostPending,
                    highlighted        = hasReposted,
                    onClick            = { showRepostStrip = true },
                )
                AnchoredActionStrip(
                    expanded = showRepostStrip,
                    onDismissRequest = { showRepostStrip = false },
                ) {
                    ActionQuickStrip {
                        RepostStripTile(
                            icon = Icons.Filled.Repeat,
                            label = if (hasReposted) "Undo" else "Boost",
                            enabled = !repostPending,
                            onClick = {
                                dispatchRepostStripAction(
                                    RepostStripAction.BOOST,
                                    noteId,
                                    onRepost,
                                    onQuote,
                                )
                                showRepostStrip = false
                            },
                        )
                        RepostStripTile(
                            icon = Icons.Filled.FormatQuote,
                            label = "Quote",
                            onClick = {
                                dispatchRepostStripAction(
                                    RepostStripAction.QUOTE,
                                    noteId,
                                    onRepost,
                                    onQuote,
                                )
                                showRepostStrip = false
                            },
                        )
                    }
                }
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            EventReactButton(
                count            = reactionCount,
                hasReacted       = hasReacted,
                reactionPending  = reactionPending,
                onTap            = onReact,
                onOpenFullPicker = onReactLongPress,
                pinnedEmojis     = pinnedEmojis,
                onSelectEmoji    = onReactWithEmoji,
            )
        }
        if (privateRoom) return@Row
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            EventZapButton(
                sats         = zapTotalSats + extraZapSats,
                hasZapped    = hasZapped,
                isLoading    = isZapLoading,
                flashTrigger = zapFlashTrigger,
                enabled      = zapEnabled,
                onTap        = {
                    if (!zapEnabled) { showSnackbar("This author hasn't set up Lightning."); return@EventZapButton }
                    if (isNwcConfigured) onZap(
                        ZapRequest(defaultZapAmount, defaultZapMessage, defaultIsPrivate)
                    ) else openZapSettings()
                },
                onLongPress  = {
                    if (!zapEnabled) { showSnackbar("This author hasn't set up Lightning."); return@EventZapButton }
                    if (isNwcConfigured) showZapPicker = true else openZapSettings()
                },
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            EventActionButton(
                icon               = if (drawerOpen) Icons.Default.ExpandLess
                                     else Icons.Default.ExpandMore,
                count              = 0,
                contentDescription = if (drawerOpen) "Hide engagement" else "Show engagement",
                onClick            = onChevronTap,
            )
        }
    }

    if (showZapPicker) {
        ZapAmountDialog(
            onZap = { req ->
                onZap(req)
                showZapPicker = false
            },
            onDismiss = { showZapPicker = false },
        )
    }
}

@Composable
private fun RepostStripTile(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    ActionQuickStripTile(
        contentDescription = label,
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.width(64.dp).height(44.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = ActionTint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                color = ActionTint,
                style = AppTextStyles.footnote,
                maxLines = 1,
            )
        }
    }
}

/** Single action bar button: vector icon + optional count. Turns [highlightColor] when [highlighted]. */
@Composable
internal fun EventActionButton(
    icon: ImageVector,
    count: Int,
    contentDescription: String,
    highlighted: Boolean = false,
    highlightColor: Color = Brand,
    pending: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val tint = if (highlighted) highlightColor else ActionTint
    val rowModifier = if (onClick != null)
        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable(onClick = onClick)
    else
        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)

    Row(
        verticalAlignment     = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier              = rowModifier,
    ) {
        Icon(
            imageVector        = icon,
            contentDescription = contentDescription,
            tint               = if (pending) highlightColor else tint,
            modifier           = if (pending) Modifier.size(Sizing.actionIcon).pendingPulse() else Modifier.size(Sizing.actionIcon),
        )
        if (count > 0) {
            Spacer(Modifier.width(AppType.card.inlineGap))
            Text(
                text     = formatCount(count),
                color    = tint,
                style = AppTextStyles.footnote,
            )
        }
    }
}

/** React button: Like-red when reacted, combinedClickable for tap (default +) and long-press (emoji picker).
 *  When [pinnedEmojis] is non-empty, long-press shows an inline [EmojiQuickStrip] Popup centered
 *  above the heart. When empty, long-press calls [onOpenFullPicker] directly. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EventReactButton(
    count: Int,
    hasReacted: Boolean,
    reactionPending: Boolean = false,
    onTap: () -> Unit,
    onOpenFullPicker: () -> Unit,
    pinnedEmojis: List<com.unsilence.app.data.memory.CustomEmoji> = emptyList(),
    onSelectEmoji: (com.unsilence.app.data.memory.CustomEmoji) -> Unit,
) {
    val tint = if (hasReacted) Like else ActionTint
    var showStrip by remember { mutableStateOf(false) }

    Box {
        Row(
            verticalAlignment     = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier              = Modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .combinedClickable(
                    enabled = !reactionPending,
                    onClick     = onTap,
                    onLongClick = {
                        if (pinnedEmojis.isNotEmpty()) showStrip = true
                        else onOpenFullPicker()
                    },
                ),
        ) {
            if (reactionPending) {
                PendingReactionHeart(hasReacted)
            } else {
                Icon(
                    imageVector = if (hasReacted) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = "Reactions",
                    tint = tint,
                    modifier = Modifier.size(Sizing.actionIcon),
                )
            }
            if (count > 0) {
                Spacer(Modifier.width(AppType.card.inlineGap))
                Text(
                    text     = formatCount(count),
                    color    = tint,
                    style = AppTextStyles.footnote,
                )
            }
        }

        AnchoredActionStrip(
            expanded = showStrip && !reactionPending,
            onDismissRequest = { showStrip = false },
        ) {
            EmojiQuickStrip(
                pinnedEmojis = pinnedEmojis,
                onSelect = { emoji ->
                    onSelectEmoji(emoji)
                    showStrip = false
                },
                onOpenFullPicker = {
                    showStrip = false
                    onOpenFullPicker()
                },
            )
        }
    }
}

@Composable
private fun Modifier.pendingPulse(): Modifier {
    val motionEnabled = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor != 0f
    val pulse = if (motionEnabled) {
        rememberInfiniteTransition(label = "Pending engagement").animateFloat(
            initialValue = 1f,
            targetValue = 0.65f,
            animationSpec = infiniteRepeatable(tween(560), RepeatMode.Reverse),
            label = "Pending icon alpha",
        )
    } else null

    return graphicsLayer { alpha = pulse?.value ?: 1f }
}

@Composable
private fun PendingReactionHeart(hasReacted: Boolean) {
    Box(Modifier.size(Sizing.actionIcon), contentAlignment = Alignment.Center) {
        if (hasReacted) {
            // Leave room for the pulsing outline around the solid heart.
            Icon(Icons.Filled.Favorite, null, Modifier.size(Sizing.actionIcon * 0.75f), tint = Like)
        }
        Icon(
            imageVector = Icons.Filled.FavoriteBorder,
            contentDescription = "Reaction update pending",
            tint = Like,
            modifier = Modifier.size(Sizing.actionIcon).pendingPulse(),
        )
    }
}

/** Zap button: Amber when user has zapped, loading spinner during payment, energy pulse on success. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EventZapButton(
    sats: Long,
    hasZapped: Boolean,
    isLoading: Boolean = false,
    flashTrigger: Int = 0,
    enabled: Boolean = true,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val iconScale = remember { Animatable(1f) }
    val flashAlpha = remember { Animatable(0f) }

    LaunchedEffect(flashTrigger) {
        if (flashTrigger > 0) {
            coroutineScope {
                launch {
                    iconScale.snapTo(1.8f)
                    iconScale.animateTo(
                        1f,
                        spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow,
                        ),
                    )
                }
                launch {
                    flashAlpha.snapTo(1f)
                    flashAlpha.animateTo(0f, tween(400))
                }
            }
        }
    }

    val baseTint = if (!enabled) ActionTint.copy(alpha = 0.38f)
        else if (hasZapped) Zap else ActionTint
    val tint = if (flashAlpha.value > 0f) {
        lerp(baseTint, TextPrimary, flashAlpha.value)
    } else baseTint

    Box(contentAlignment = Alignment.Center) {
        Row(
            verticalAlignment     = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier              = Modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .combinedClickable(
                    onClick     = onTap,
                    onLongClick = onLongPress,
                ),
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    color       = Brand,
                    modifier    = Modifier.size(12.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    imageVector        = Icons.Filled.ElectricBolt,
                    contentDescription = "Zap",
                    tint               = tint,
                    modifier           = Modifier
                        .size(Sizing.actionIcon)
                        .graphicsLayer {
                            scaleX = iconScale.value
                            scaleY = iconScale.value
                        },
                )
            }
            if (sats > 0) {
                Spacer(Modifier.width(AppType.card.inlineGap))
                Text(
                    text     = sats.toCompactSats(),
                    color    = tint,
                    style = AppTextStyles.footnote,
                )
            }
        }
    }
}

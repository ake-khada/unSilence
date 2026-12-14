package com.unsilence.app.ui.thread

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.NoOpNip05VerificationController
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.drafts.DraftAuthorHeader
import com.unsilence.app.ui.feed.ActionTint
import com.unsilence.app.ui.relays.RoomAvatar
import com.unsilence.app.ui.shared.*
import com.unsilence.app.ui.theme.*

/** A neutral action on every eligible thread. No probe or existence indicator on entry. */
@Composable
internal fun ThreadInboxAction(reader: PrivateReplyReader, load: () -> String?) {
    val notice = LocalShowSnackbar.current
    var asking by remember { mutableStateOf(false) }
    val page = reader.replies
    val hasRows = page != null && page.children.isNotEmpty()
    if (hasRows) SecureWindow()
    DisposableEffect(reader) { onDispose { reader.hide() } }
    LaunchedEffect(reader.thread, reader.loading, page) {
        if (reader.thread != null && !reader.loading) {
            when {
                page == null -> notice("Couldn’t load your private inbox.")
                !page.complete -> notice("Some private replies may be missing.")
                !hasRows -> notice("No recent private replies found.")
            }
        }
    }

    TextButton(onClick = { if (reader.loading || hasRows) reader.hide() else asking = true }) {
        if (reader.loading) {
            CircularProgressIndicator(Modifier.size(16.dp), color = BrandDeep, strokeWidth = 2.dp)
            Spacer(Modifier.width(Spacing.small))
        }
        Text(
            when {
                reader.loading -> "Cancel"
                hasRows -> "Hide private replies"
                else -> "Private replies"
            },
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = BrandDeep, style = AppTextStyles.bodySmall,
        )
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Load private replies?") },
        text = { Text("Check your private inbox for recent replies to this thread. This may sign you in to your inbox relays.") },
        confirmButton = {
            TextButton(onClick = { asking = false; load()?.let { notice(it) } }) { Text("Load") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
    )
}

/** Neither private IDs nor reveal choices are saved. Plain text keeps media, links and public actions inert. */
@Composable
internal fun PrivateReplies.Below(
    parent: String,
    depth: Int,
    policy: WotScoreFilter?,
    sensitiveMode: SensitiveContentMode,
    scoreMode: FeedWotDisplayMode = FeedWotDisplayMode.NUMBERS,
    profile: (String) -> CardDataFlow<UserEntity?>?,
) {
    val replies = children[parent] ?: return
    var expanded by remember(this, parent) { mutableStateOf(emptySet<String>()) }
    var revealed by remember(this, parent, policy) { mutableStateOf(emptySet<String>()) }
    val filter = WotReplyFilter(policy, scores, revealed) { revealed += it }
    val items = remember(replies, expanded) { replyListItems(replies, expanded) }
    for (item in items) key(item.key) {
        when (item) {
            is ReplyListItem.SpamCluster -> LikelySpamClusterCard(
                replyCount = item.replyCount, revealed = item.revealed,
                onToggle = { expanded = if (item.revealed) expanded - item.clusterId else expanded + item.clusterId },
                modifier = Modifier.threadReplyIndent(depth + item.depth).padding(AppType.card.gap),
            )
            is ReplyListItem.Reply -> {
                val row = item.depthRow.row
                val indent = Modifier.fillMaxWidth().threadReplyIndent(depth + item.depthRow.depth)
                var viewed by remember(this, sensitiveMode) { mutableStateOf(false) }
                val visibility = sensitiveContentVisibility(sensitiveMode, row.hasContentWarning, viewed)
                if (visibility != SensitiveContentVisibility.HIDDEN) {
                    Column(indent) {
                        when {
                            item.depthRow.muted -> MutedContentHiddenCard(Modifier.padding(AppType.card.gap))
                            filter.hides(row) -> WotHiddenReply(row, filter)
                            visibility == SensitiveContentVisibility.REVEALABLE ->
                                TextButton(onClick = { viewed = true }) { Text("Sensitive content · Show text", color = BrandDeep) }
                            else -> {
                                val sender = remember(this@Below, row.pubkey) { profile(row.pubkey) }
                                    ?.collectCardDataAsState()?.value
                                CompositionLocalProvider(LocalNip05VerificationController provides NoOpNip05VerificationController) {
                                    DraftAuthorHeader(
                                        row.pubkey, sender, false,
                                        modifier = Modifier.padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
                                        avatar = { CachedReplyAvatar(row.pubkey, sender?.picture, it) },
                                        nameFirst = true,
                                    ) {
                                        Spacer(Modifier.width(AppType.card.inlineGap))
                                        Icon(Icons.Filled.Lock, "Private reply", tint = BrandDeep, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(AppType.card.inlineGap))
                                        WotFeedMetaTimestamp(scores[row.pubkey], scoreMode, row.createdAt,
                                            timestampFontSize = AppType.footnote)
                                    }
                                }
                                Text(row.content, color = TextPrimary, style = AppTextStyles.bodyLarge,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = AppType.card.side)
                                        .padding(bottom = AppType.card.gap))
                                DisabledReplyActions()
                            }
                        }
                        FeedDivider()
                    }
                }
            }
        }
    }
}

@Composable
internal fun CachedReplyAvatar(pubkey: String, picture: String?, modifier: Modifier) {
    val photo = remember(picture) {
        picture?.let { RoomMedia.parse(it, "image/*") }?.takeUnless { it.video }
    }
    if (photo == null) IdentIcon(pubkey, modifier)
    else RoomAvatar(pubkey, photo, photos = null, modifier = modifier)
}

/** Match the public action slots without giving a private rumor ID to any public action. */
@Composable
private fun DisabledReplyActions() {
    Row(
        Modifier.fillMaxWidth().padding(bottom = AppType.card.gap).height(48.dp).semantics {
            disabled()
            contentDescription = "Actions unavailable for private replies"
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val slot = Modifier.weight(1f).size(Sizing.actionIcon)
        val tint = ActionTint.copy(alpha = 0.38f)
        Icon(Icons.Outlined.ChatBubbleOutline, null, slot, tint)
        Icon(Icons.Filled.Repeat, null, slot, tint)
        Icon(Icons.Filled.FavoriteBorder, null, slot, tint)
        Icon(Icons.Filled.ElectricBolt, null, slot, tint)
        Icon(Icons.Filled.ExpandMore, null, slot, tint)
    }
}

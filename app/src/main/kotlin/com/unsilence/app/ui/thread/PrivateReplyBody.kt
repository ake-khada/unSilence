package com.unsilence.app.ui.thread

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import coil3.compose.rememberAsyncImagePainter
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.avatarVisibility
import com.unsilence.app.ui.common.rememberAvatarAnimationTransform
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.NoOpNip05VerificationController
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.drafts.DraftAuthorHeader
import com.unsilence.app.ui.feed.ActionTint
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.shared.*
import com.unsilence.app.ui.theme.*

/** A neutral action on every eligible thread. No probe or existence indicator on entry. */
@Composable
internal fun ThreadInboxAction(
    reader: PrivateReplyReader,
    page: PrivateReplies? = reader.replies,
    amber: Boolean = false,
    onHide: () -> Unit = {},
    load: () -> String?,
) {
    val notice = LocalShowSnackbar.current
    var asking by remember { mutableStateOf(false) }
    val hasRows = page != null && page.children.isNotEmpty()
    if (hasRows) SecureWindow()
    DisposableEffect(reader) { onDispose { reader.hide() } }
    LaunchedEffect(reader.thread, reader.loading, reader.replies) {
        if (reader.thread != null && !reader.loading) {
            when {
                reader.amberUnavailable -> notice(AMBER_REQUIRED)
                reader.replies == null -> notice("Couldn’t load your private inbox.")
                reader.replies?.complete == false -> notice("Some private replies may be missing.")
                !hasRows -> notice("No recent private replies found.")
            }
        }
    }

    TextButton(onClick = {
        if (reader.loading || hasRows) {
            reader.hide()
            onHide()
        } else asking = true
    }) {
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
        text = {
            Text("Check your private inbox for recent replies to this thread. This may sign you in to your inbox relays." +
                (if (amber) " Amber decrypts the envelopes and can read their contents." else "") +
                " " + PROFILE_NOTICE)
        },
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
                            else -> PrivateNoteCard(row, scores[row.pubkey], scoreMode, profile)
                        }
                        FeedDivider()
                    }
                }
            }
        }
    }
}

/** Shared across Thread, Notifications and profile Replies. The action bar stays inert. */
@Composable
internal fun PrivateNoteCard(
    row: FeedRow,
    score: WotLookup?,
    scoreMode: FeedWotDisplayMode,
    profile: (String) -> CardDataFlow<UserEntity?>?,
    notification: Boolean = false,
    onOpen: (() -> Unit)? = null,
) {
    val inbox = LocalPrivateInbox.current
    val sender = remember(row.pubkey) { profile(row.pubkey) }?.collectCardDataAsState()?.value
    val link = if (onOpen == null) Modifier else Modifier.clickable(onClickLabel = "Open public thread", onClick = onOpen)
    if (notification) {
        Column(link.fillMaxWidth()) {
            PrivateReplyNotification(row, sender, score, scoreMode) { inbox?.requestVisibleProfile(it) }
        }
        return
    }
    Column(link.fillMaxWidth()) {
        CompositionLocalProvider(LocalNip05VerificationController provides NoOpNip05VerificationController) {
            DraftAuthorHeader(
                row.pubkey, sender, false,
                modifier = Modifier.padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
                avatar = { modifier ->
                    PrivateReplyAvatar(row.pubkey, sender?.picture, modifier) { inbox?.requestVisibleProfile(it) }
                },
                nameFirst = true,
            ) {
                WotFeedMetaTimestamp(score, scoreMode, row.createdAt, timestampFontSize = AppType.footnote) {
                    PrivateReplyLock()
                }
            }
        }
        Text(row.content, color = TextPrimary, style = AppTextStyles.bodyLarge,
            modifier = Modifier.fillMaxWidth().padding(horizontal = AppType.card.side)
                .padding(bottom = AppType.card.gap))
    }
    DisabledReplyActions()
}

@Composable
private fun PrivateReplyLock() {
    Icon(Icons.Outlined.Lock, "Private reply", tint = TextSecondary, modifier = Modifier.size(14.dp))
    Text(" · ", color = Text3, style = AppTextStyles.metadata, maxLines = 1)
}

/** Both copies share one gated profile request, image load and animation for this row. */
@Composable
internal fun PrivateReplyNotification(
    row: FeedRow,
    sender: UserEntity?,
    score: WotLookup?,
    scoreMode: FeedWotDisplayMode,
    requestMissing: suspend (String) -> Unit,
) {
    val name = notificationActorLabel(sender?.displayName, sender?.name, row.pubkey)
    var headerVisible by remember { mutableStateOf(false) }
    var cardVisible by remember { mutableStateOf(false) }
    val active = (headerVisible || cardVisible) &&
        LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val url = if (active) visibleAvatarUrl(row.pubkey, sender?.picture, requestMissing) else null
    val photo = if (url == null) null else rememberAsyncImagePainter(
        model = rememberAvatarImageRequest(url, NotificationAvatarSize, row.pubkey),
        contentScale = ContentScale.Crop,
        transform = rememberAvatarAnimationTransform(active),
    )
    val avatar: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier) {
            if (active) {
                IdentIcon(row.pubkey, Modifier.fillMaxSize())
                if (photo != null) Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
    }
    NotificationActivityHeader(
        meta = notifMeta("reply").copy(actionText = "replied privately"),
        name = name,
        actors = {
            avatar(Modifier.notificationAvatar().avatarVisibility({ headerVisible = it }, waitForBounds = true))
        },
        timestamp = { WotFeedMetaTimestamp(score, scoreMode, row.createdAt) { PrivateReplyLock() } },
    )
    EmbeddedCardFrame(
        modifier = Modifier.padding(bottom = Spacing.medium),
        name = name,
        avatar = {
            avatar(it.clip(CircleShape).avatarVisibility({ visible -> cardVisible = visible }, waitForBounds = true))
        },
    ) {
        Spacer(Modifier.height(4.dp))
        Text(row.content, color = TextPrimary, style = AppTextStyles.bodyLarge,
            modifier = Modifier.padding(bottom = AppType.card.gap))
    }
}

/** Lazy precomposition and a long branch can place many unseen senders in the composition. */
@Composable
internal fun PrivateReplyAvatar(
    pubkey: String,
    picture: String?,
    modifier: Modifier,
    requestMissing: (suspend (String) -> Unit)? = null,
) {
    var visible by remember { mutableStateOf(false) }
    val onChanged = remember { { value: Boolean -> visible = value } }
    Box(modifier.avatarVisibility(onChanged, waitForBounds = true)) {
        if (!visible || LocalLifecycleOwner.current.lifecycle.currentStateAsState().value != Lifecycle.State.RESUMED) return@Box
        AvatarImage(pubkey, visibleAvatarUrl(pubkey, picture, requestMissing), Modifier.fillMaxSize())
    }
}

/** Only for visible, resumed private senders. Use the same HTTPS checks before any image request. */
@Composable
private fun visibleAvatarUrl(pubkey: String, picture: String?, requestMissing: (suspend (String) -> Unit)?): String? {
    if (picture.isNullOrBlank() && requestMissing != null) {
        LaunchedEffect(pubkey) { requestMissing(pubkey) }
    }
    return remember(picture) {
        picture?.let { RoomMedia.parse(it, "image/*") }?.takeUnless { it.video }?.url?.toString()
    }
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

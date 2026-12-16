package com.unsilence.app.ui.shared

import com.unsilence.app.ui.theme.AppColors
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.EventEntity
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.model.ContentParser
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.resolveDisplayModel
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.feed.ContentFlow
import com.unsilence.app.ui.feed.EventCard
import com.unsilence.app.ui.feed.EventCardHost
import com.unsilence.app.ui.feed.EventCardParent
import com.unsilence.app.ui.feed.EventCardPresentation
import com.unsilence.app.ui.feed.collectProfileAsState
import com.unsilence.app.ui.feed.looksLikeHexPubkey
import com.unsilence.app.ui.feed.buildReplyParentReference
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.feed.NoteActionsViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

@androidx.compose.runtime.Stable
data class PollActionCallbacks(
    val currentPubkey: String?,
    val responses: (String) -> Flow<List<com.unsilence.app.data.memory.NostrEvent>>,
    val load: (String, List<String>, Long?) -> Unit,
    val vote: (com.unsilence.app.ui.feed.PollVoteRequest) -> Unit,
    val pendingVotes: StateFlow<Map<String, Set<String>>>,
)

fun NoteActionsViewModel.pollActionCallbacks() = PollActionCallbacks(
    currentPubkey = currentPubkey,
    responses = ::pollResponsesFlow,
    load = ::loadPollResponses,
    vote = ::votePoll,
    pendingVotes = pendingVotes,
)

/**
 * Engagement state snapshot — avoids re-collecting in every item.
 */
@androidx.compose.runtime.Immutable
data class EngagementSnapshot(
    val reactedIds: Set<String> = emptySet(),
    val pendingReactionIds: Set<String> = emptySet(),
    val pendingRepostIds: Set<String> = emptySet(),
    val repostedIds: Set<String> = emptySet(),
    val zappedIds: Set<String> = emptySet(),
    val isNwcConfigured: Boolean = false,
    val zapLoadingIds: Set<String> = emptySet(),
    val optimisticZapSats: Map<String, Long> = emptyMap(),
    val zapFlash: NoteActionsViewModel.ZapFlashState? = null,
)

/** Engagement state narrowed to one card. Keeping the large ID sets outside
 *  EventCard lets Compose skip every unaffected card when one reaction, repost,
 *  zap, or loading flag changes. */
@androidx.compose.runtime.Immutable
data class EventEngagementSnapshot(
    val hasReacted: Boolean = false,
    val reactionPending: Boolean = false,
    val repostPending: Boolean = false,
    val hasReposted: Boolean = false,
    val hasZapped: Boolean = false,
    val isNwcConfigured: Boolean = false,
    val isZapLoading: Boolean = false,
    val extraZapSats: Long = 0L,
    val zapFlash: NoteActionsViewModel.ZapFlashState? = null,
)

internal fun EngagementSnapshot.forEvent(eventId: String): EventEngagementSnapshot =
    EventEngagementSnapshot(
        hasReacted = eventId in reactedIds,
        reactionPending = eventId in pendingReactionIds,
        repostPending = eventId in pendingRepostIds,
        hasReposted = eventId in repostedIds,
        hasZapped = eventId in zappedIds,
        isNwcConfigured = isNwcConfigured,
        isZapLoading = eventId in zapLoadingIds,
        extraZapSats = optimisticZapSats[eventId] ?: 0L,
        zapFlash = zapFlash?.takeIf { it.noteId == eventId },
    )

/**
 * Shared LazyListScope extension that renders a list of FeedRow items
 * using the unified EventCard pipeline.
 *
 * [showThreadParents] — when true (Conversations tab), replies are grouped
 * with a compact parent note card above them, connected by a vertical line.
 * Parent notes are fetched through [EventCardHost] (MES + relay).
 */
fun LazyListScope.eventFeedItems(
    events: List<FeedRow>,
    engagement: EngagementSnapshot,
    host: EventCardHost,
    role: CardRole = CardRole.Feed,
    newEventIds: Set<String> = emptySet(),
    onNewPostAnimated: ((String) -> Unit)? = null,
    showThreadParents: Boolean = false,
    afterRow: (@Composable (FeedRow) -> Unit)? = null,
) {
    items(
        items = events,
        key = { it.id },
        contentType = { if (it.kind == 30023) "article" else "note" },
    ) { row ->
        // replyToId is the direct parent; rootId is the thread root.
        // Fall back to rootId when replyToId is null (direct reply to root).
        val parentId = row.replyToId ?: row.rootId
        if (showThreadParents && (parentId != null || row.kind == 1111)) {
            ThreadedReplyItem(
                parentId = parentId,
                replyRow = row,
                engagement = engagement,
                host = host,
                role = role,
                newPostAnimated = if (row.id in newEventIds) {
                    onNewPostAnimated?.let { callback -> { callback(row.id) } }
                } else null,
            )
        } else {
            EventFeedItem(
                row = row,
                engagement = engagement,
                host = host,
                role = role,
                newPostAnimated = if (row.id in newEventIds) {
                    onNewPostAnimated?.let { callback -> { callback(row.id) } }
                } else null,
            )
        }
        FeedDivider()
        afterRow?.invoke(row)
    }
}

/**
 * A reply with its parent note fetched via lookupEvent and embedded
 * inside the reply card (between header and content), like quoted notes.
 */
@Composable
private fun ThreadedReplyItem(
    parentId: String?,
    replyRow: FeedRow,
    engagement: EngagementSnapshot,
    host: EventCardHost,
    role: CardRole,
    newPostAnimated: (() -> Unit)?,
) {
    // Resolve from MES, then source/tag hints, author outbox, and finally the
    // address coordinate. The wire-derived reference survives snapshot deletion.
    val parentReference = remember(parentId, replyRow.tags, replyRow.relayUrl, replyRow.relaysSeen) {
        buildReplyParentReference(
            eventId = parentId,
            tagsJson = replyRow.tags,
            sourceRelay = replyRow.relayUrl,
            sourceRelayHints = replyRow.relaysSeen,
        )
    }
    val parentEvent by produceState<EventEntity?>(
        null, parentReference, host.relayHints, host.services.observeReference,
    ) {
        value = null
        val reference = parentReference ?: return@produceState
        host.observeReference(reference).collect { value = it.event }
    }
    val parentAuthor by produceState<UserEntity?>(null, parentEvent?.pubkey) {
        value = null
        val pk = parentEvent?.pubkey
        if (pk != null) {
            value = host.lookupProfile(
                pk,
                (listOf(replyRow.relayUrl) + replyRow.relaysSeen).distinct(),
            )
        }
    }

    // Single card — parent is embedded inside the reply EventCard
    EventFeedItem(
        row = replyRow,
        engagement = engagement,
        host = host,
        role = role,
        newPostAnimated = newPostAnimated,
        parentEvent = parentEvent,
        parentAuthor = parentAuthor,
    )
}

/**
 * Compact parent note card — shows author, timestamp, content via ContentFlow.
 * Uses [CardRole.Embedded] (6-line cap, no expand toggle) for compact rendering.
 * No action bar. Clickable to navigate to the parent note.
 */
@Composable
internal fun ThreadParentCard(
    event: EventEntity,
    author: UserEntity?,
    host: EventCardHost,
    videoOwnerId: String,
    modifier: Modifier,
) {
    val services = host.services
    val sourceModel = services.lookupModel(event.id) ?: remember(event) {
        runCatching {
            ContentParser.parse(
                id = event.id, pubkey = event.pubkey, kind = event.kind,
                content = event.content, tagsJson = event.tags,
                createdAt = event.createdAt, relayUrl = event.relayUrl,
                replyToId = event.replyToId, rootId = event.rootId,
                hasContentWarning = event.hasContentWarning,
                contentWarningReason = event.contentWarningReason,
            )
        }.getOrNull()
    }
    val model = sourceModel?.resolveDisplayModel(modelProvider = services.lookupModel)
    EmbeddedEventCard(event, model, author, host, videoOwnerId, modifier)
}

/** Presentation only. Private previews supply plain text and never enter the public event pipeline. */
@Composable
internal fun EmbeddedCardFrame(
    modifier: Modifier,
    name: String,
    avatar: @Composable (Modifier) -> Unit,
    link: Modifier = Modifier,
    authorLink: Modifier = Modifier,
    metadata: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .border(1.dp, TextPrimary.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .then(link)
            .padding(12.dp),
    ) {
        Row(modifier = authorLink, verticalAlignment = Alignment.CenterVertically) {
            avatar(Modifier.size(24.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = name,
                color = TextPrimary.copy(alpha = 0.7f),
                fontWeight = FontWeight.SemiBold,
                style = AppTextStyles.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            metadata()
        }
        content()
    }
}

/**
 * Shared action-bar-free preview for embedded parents and notification targets.
 * The caller supplies the resolved model; late arrivals are not remembered as null.
 * Rich text, media and nested references continue through the canonical ContentFlow.
 */
@Composable
internal fun EmbeddedEventCard(
    event: EventEntity,
    model: EventModel?,
    author: UserEntity?,
    host: EventCardHost,
    videoOwnerId: String,
    modifier: Modifier,
) {
    val actions = host.actions
    val surface = host.surface
    val lookupProfile: suspend (String) -> UserEntity? = { pubkey -> host.lookupProfile(pubkey) }
    val displayPubkey = model?.pubkey ?: event.pubkey
    val displayCreatedAt = model?.createdAt ?: event.createdAt
    val liveAuthor = collectProfileAsState(displayPubkey, surface.profileFlow)
    val effectiveAuthor = liveAuthor ?: author.takeIf { displayPubkey == event.pubkey }
    LaunchedEffect(displayPubkey) {
        surface.onWotSubjectsVisible(listOf(displayPubkey))
    }

    EmbeddedCardFrame(
        modifier = modifier,
        link = Modifier.clickable { actions.onNoteClick(model?.navigateId ?: event.id) },
        authorLink = Modifier.clickable { actions.onAuthorClick(displayPubkey) },
        name = effectiveAuthor?.displayName?.takeIf { it.isNotBlank() }
            ?: effectiveAuthor?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
            ?: "${displayPubkey.take(6)}…${displayPubkey.takeLast(4)}",
        avatar = { avatarModifier ->
            AvatarImage(
                pubkey = displayPubkey,
                picture = effectiveAuthor?.picture,
                modifier = avatarModifier,
                sizeDp = 24.dp,
                lookupProfile = lookupProfile,
            )
        },
        metadata = {
            val lookup = rememberCardWot(displayPubkey, surface.wotLookup)
            Spacer(Modifier.width(6.dp))
            WotFeedMetaTimestamp(
                lookup = lookup,
                mode = surface.feedWotDisplayMode,
                createdAt = displayCreatedAt.takeIf { surface.showTimestamps },
                timestampColor = AppColors.mutedLabel,
            )
        },
    ) {
        if (model != null) {
            Spacer(Modifier.height(4.dp))
            // NIP-36: gate on the parent's own content-warning.
            SensitiveContentGate(
                contentKey = event.id,
                mode = surface.sensitiveMode,
                sensitive = event.hasContentWarning || model.warnings.hasContentWarning,
                reason = event.contentWarningReason ?: model.warnings.reason,
                compact = true,
            ) {
                ContentFlow(
                    model               = model,
                    role                = CardRole.Embedded,
                    host                = host,
                    videoOwnerId        = videoOwnerId,
                    onOpenFullscreen    = if (surface.videoScope == null) {
                        { actions.onNoteClick(model.navigateId) }
                    } else null,
                    nestDepth           = 1,
                    knownLightningAddress = effectiveAuthor?.lud16,
                )
            }
        } else if (event.kind == 6 || event.kind == 16) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Reposted post unavailable",
                color = com.unsilence.app.ui.theme.TextSecondary,
                style = AppTextStyles.footnote,
            )
        }
    }
}

@Composable
internal fun EventFeedItem(
    row: FeedRow,
    engagement: EngagementSnapshot,
    host: EventCardHost,
    role: CardRole,
    newPostAnimated: (() -> Unit)? = null,
    parentEvent: EventEntity? = null,
    parentAuthor: UserEntity? = null,
) {
    val model = remember(row.id) {
        host.services.lookupModel(row.id) ?: row.toEventModel()
    }
    val rowRelayHints = remember(row.id, row.relayUrl, row.relaysSeen) {
        (listOf(row.relayUrl) + row.relaysSeen).filter { it.isNotBlank() }.distinct()
    }
    val rowHost = remember(host, rowRelayHints) { host.withRelayHints(rowRelayHints) }
    val eventEngagement = remember(model.engagementId, engagement) {
        engagement.forEvent(model.engagementId)
    }

    EventCard(
        model               = model,
        row                 = row,
        role                = role,
        engagement          = eventEngagement,
        host                = rowHost,
        presentation        = EventCardPresentation(
            newPostAnimated = newPostAnimated,
            parent = parentEvent?.let {
                EventCardParent(it, parentAuthor)
            },
        ),
    )
}

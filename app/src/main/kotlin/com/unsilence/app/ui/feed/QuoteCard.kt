package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.EventEntity
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.model.ContentParser
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.model.resolveDisplayModel
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.WotFeedMetaTimestamp
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.SurfaceVariant
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** Live embedded resolution, including arrivals after a lookup miss. */
private data class QuoteResolution(
    val event: EventEntity? = null,
    val author: UserEntity? = null,
    val model: EventModel? = null,
    val unresolved: Boolean = false,
)

/**
 * Tappable inline card for a quoted nostr event ([Segment.QuoteEvent]).
 *
 * Uses the same EventModel + ContentFlow pipeline as top-level cards.
 * When the quoted event has a cached EventModel in MES, it is reused;
 * otherwise ContentParser.parse() is called on-the-fly from EventEntity fields.
 *
 * The first two quote levels render full content. The third renders a compact
 * author-and-text summary, while deeper content stops at a continuation chip.
 *
 * Tap handling: a [pointerInput] gesture waits for an unconsumed UP event.
 * Interactive children (LinkAnnotation for mentions/links/hashtags) consume
 * their own taps; everything else falls through to the host's note action.
 */
@Composable
internal fun QuoteCard(
    segment: Segment.QuoteEvent,
    host: EventCardHost,
    videoOwnerId: String,
    modifier: Modifier,
    nestDepth: Int,
) {
    val actions = host.actions
    val services = host.services
    val surface = host.surface
    val lookupProfile: suspend (String) -> UserEntity? = { pubkey -> host.lookupProfile(pubkey) }
    val renderMode = quoteRenderMode(nestDepth)
    if (renderMode == QuoteRenderMode.CONTINUATION) {
        QuoteChainContinuationChip(
            onClick = { actions.onNoteClick(segment.eventId) },
            modifier = modifier,
        )
        return
    }

    val quoteData by produceState(
        QuoteResolution(), segment, host.relayHints, services.observeReference,
    ) {
        value = QuoteResolution()
        host.observeReference(
            EventReferenceTarget(segment.eventId, null, segment.author, segment.hints),
        ).collectLatest { resolution ->
            val ev = resolution.event
            if (ev == null) {
                value = QuoteResolution(unresolved = !resolution.loading)
                return@collectLatest
            }
            val model = withContext(Dispatchers.Default) {
                // Try cached EventModel first, fall back to on-the-fly parse
                val cachedModel = services.lookupModel(ev.id)
                val sourceModel = cachedModel ?: runCatching {
                    ContentParser.parse(
                        id = ev.id,
                        pubkey = ev.pubkey,
                        kind = ev.kind,
                        content = ev.content,
                        tagsJson = ev.tags,
                        createdAt = ev.createdAt,
                        relayUrl = ev.relayUrl,
                        replyToId = ev.replyToId,
                        rootId = ev.rootId,
                        hasContentWarning = ev.hasContentWarning,
                        contentWarningReason = ev.contentWarningReason,
                    )
                }.getOrNull()
                // A quoted event may itself be a reference-only repost. Resolve only
                // independently verified models already in MES; cycles/missing targets
                // become the existing unavailable state, never blank protocol cards.
                sourceModel?.resolveDisplayModel(modelProvider = services.lookupModel)
            }
            // A missing avatar must not delay verified content.
            value = QuoteResolution(event = ev, model = model)
            val author = host.lookupProfile(model?.pubkey ?: ev.pubkey)
            value = QuoteResolution(ev, author, model)
        }
    }

    // NIP-36: the quoted TARGET's own content-warning (separate resolved event).
    val targetSensitive = quoteData.event?.hasContentWarning == true ||
        quoteData.model?.warnings?.hasContentWarning == true
    val targetReason = quoteData.event?.contentWarningReason
        ?: quoteData.model?.warnings?.reason

    // A quoted event that resolves to a long-form → render the canonical article
    // card (not the embedded markdown body). Same component as feed/naddr quotes.
    val resolvedModel = quoteData.model
    val quoteNavigationId = resolvedModel?.navigateId ?: segment.eventId
    val resolvedDTag = resolvedModel?.article?.dTag
    if (resolvedModel?.effectiveKind == 30023 && resolvedDTag != null) {
        // EmbeddedArticleCard self-gates through its EventCard using the
        // resolved article's own content-warning, so no outer gate here.
        EmbeddedArticleCard(
            segment       = Segment.QuoteAddress(
                kind = 30023,
                author = resolvedModel.pubkey,
                dTag = resolvedDTag,
                hints = segment.hints,
            ),
            host          = host,
            nestDepth     = nestDepth,
            modifier      = modifier,
        )
        return
    }

    val quotePadding = when (nestDepth) {
        0 -> AppType.card.side
        1 -> AppType.card.gap
        else -> AppType.card.inlineGap
    }
    val quoteCornerRadius = when (nestDepth) {
        0 -> 12.dp
        1 -> 8.dp
        else -> 5.dp
    }
    val baseAvatarSize = when (nestDepth) {
        0 -> 24.dp
        1 -> 20.dp
        else -> 18.dp
    }
    val avatarSize = AppType.card.relative(baseAvatarSize)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, TextPrimary.copy(alpha = 0.08f), RoundedCornerShape(quoteCornerRadius))
            .clip(RoundedCornerShape(quoteCornerRadius))
            .pointerInput(quoteNavigationId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val up = waitForUpOrCancellation()
                    if (up != null && !up.isConsumed) {
                        up.consume()
                        actions.onNoteClick(quoteNavigationId)
                    }
                }
            }
            .padding(quotePadding),
    ) {
        val loadedEvent = quoteData.event
        val eventModel = quoteData.model
        val resolvedPubkey = eventModel?.pubkey ?: loadedEvent?.pubkey
        val liveAuthor = resolvedPubkey?.let { pubkey ->
            collectProfileAsState(pubkey, surface.profileFlow)
        }
        val author = liveAuthor ?: quoteData.author
        if (loadedEvent != null) {
            val displayPubkey = requireNotNull(resolvedPubkey)
            val displayCreatedAt = eventModel?.createdAt ?: loadedEvent.createdAt
            LaunchedEffect(displayPubkey) {
                surface.onWotSubjectsVisible(listOf(displayPubkey))
            }
            Column {
                // Header: avatar + name + timestamp
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AvatarImage(
                        pubkey        = displayPubkey,
                        picture       = author?.picture,
                        modifier      = Modifier.size(avatarSize),
                        sizeDp        = avatarSize,
                        lookupProfile = lookupProfile,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text     = author?.displayName?.takeIf { it.isNotBlank() }
                            ?: author?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
                            ?: "${displayPubkey.take(6)}…${displayPubkey.takeLast(4)}",
                        color    = TextPrimary.copy(alpha = 0.7f),
                        fontWeight = FontWeight.SemiBold,
                        style = AppTextStyles.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    WotFeedMetaTimestamp(
                        lookup = surface.wotLookup?.invoke(displayPubkey),
                        mode = surface.feedWotDisplayMode,
                        createdAt = displayCreatedAt.takeIf { surface.showTimestamps },
                        timestampColor = TextSecondary,
                    )
                }
                Spacer(Modifier.height(4.dp))

                com.unsilence.app.ui.shared.SensitiveContentGate(
                    contentKey = loadedEvent.id,
                    mode = surface.sensitiveMode, sensitive = targetSensitive, reason = targetReason,
                    compact = true,
                ) {
                if (eventModel != null && renderMode == QuoteRenderMode.FULL) {
                    // Full source-order rendering via ContentFlow (same pipeline as top-level cards)
                    ContentFlow(
                        model               = eventModel,
                        role                = CardRole.Embedded,
                        host                = host,
                        videoOwnerId        = videoOwnerId,
                        // A quoted video's tap opens its own note. The outer row's
                        // playback scope is keyed to the host and cannot safely open it.
                        onOpenFullscreen    = { actions.onNoteClick(eventModel.navigateId) },
                        nestDepth           = nestDepth + 1,
                        knownLightningAddress = author?.lud16,
                    )
                } else if (eventModel != null) {
                    // Compact third level: text only. A deeper quote is represented
                    // locally so its event is never resolved or fetched here.
                    val textSegments = remember(eventModel.segments) {
                        eventModel.segments.mapNotNull {
                            when (it) {
                                is Segment.Text,
                                is Segment.MentionPubkey,
                                is Segment.Link,
                                is Segment.Hashtag -> it
                                // This depth is deliberately text-only; preserve a
                                // payment destination instead of dropping the card.
                                is Segment.Payment -> Segment.Text(it.target.copyText)
                                else -> null
                            }
                        }
                    }
                    val hasDeeperQuote = remember(eventModel.segments) {
                        eventModel.segments.any {
                            it is Segment.QuoteEvent || it is Segment.QuoteAddress
                        }
                    }
                    if (textSegments.isNotEmpty()) {
                        InlineText(
                            segments      = textSegments,
                            kind          = eventModel.effectiveKind,
                            lookupProfile = lookupProfile,
                            onAuthorClick = actions.onAuthorClick,
                            onHashtagClick = actions.onHashtagClick,
                            onTextClick   = { actions.onNoteClick(eventModel.navigateId) },
                            maxLines      = 2,
                            overflow      = TextOverflow.Ellipsis,
                        )
                    }
                    if (hasDeeperQuote) {
                        Spacer(Modifier.height(AppType.card.inlineGap))
                        QuoteChainContinuationChip(
                            onClick = { actions.onNoteClick(segment.eventId) },
                        )
                    }
                } else if (loadedEvent.kind != 6 && loadedEvent.kind != 16) {
                    // A verified native event may safely fall back to its signed
                    // body if model construction failed. A repost envelope is
                    // protocol JSON, never user-visible content.
                    if (loadedEvent.content.isNotBlank()) {
                        NostrRichText(
                            content       = loadedEvent.content,
                            kind          = loadedEvent.kind,
                            lookupProfile = lookupProfile,
                            onAuthorClick = actions.onAuthorClick,
                            onHashtagClick = actions.onHashtagClick,
                            onTextClick   = { actions.onNoteClick(segment.eventId) },
                            maxLines      = 6,
                            overflow      = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = "Reposted post unavailable",
                        color = TextSecondary,
                        style = AppTextStyles.footnote,
                    )
                }
                }
            }
        } else if (quoteData.unresolved) {
            // Terminal failure — compact fallback chip (tap opens thread via outer pointerInput)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SurfaceVariant, RoundedCornerShape(8.dp))
                    .padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
            ) {
                Text(
                    text = "Quoted note unavailable",
                    color = TextSecondary,
                    style = AppTextStyles.footnote,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = "Tap to open",
                    tint = TextSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        } else {
            // Initial lookup only; the bounded retry continues behind the placeholder.
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(avatarSize).clip(CircleShape).background(Surface1))
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.width(100.dp).height(14.dp).clip(RoundedCornerShape(2.dp)).background(Surface1))
                }
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(2.dp)).background(Surface1))
                Spacer(Modifier.height(4.dp))
                Box(Modifier.fillMaxWidth(0.7f).height(14.dp).clip(RoundedCornerShape(2.dp)).background(Surface1))
            }
        }
    }
}

@Composable
private fun QuoteChainContinuationChip(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(5.dp))
            .background(SurfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = AppType.card.gap, vertical = AppType.card.inlineGap),
    ) {
        Text(
            text = "Quote chain continues",
            color = TextSecondary,
            style = AppTextStyles.footnote,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(AppType.card.inlineGap))
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}

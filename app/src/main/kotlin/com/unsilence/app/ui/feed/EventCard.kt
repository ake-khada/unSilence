package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.shared.AutomaticMediaGate
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.shared.collectCardDataAsState

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.compose.AsyncImage
import com.unsilence.app.data.memory.CustomEmoji
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.RepostPayload
import com.unsilence.app.data.wallet.ZapRequest
import com.unsilence.app.ui.common.rememberWidthImageRequest
import com.unsilence.app.ui.common.detectCardLongPress
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.EventEngagementSnapshot
import com.unsilence.app.ui.shared.SensitiveContentGate
import com.unsilence.app.ui.shared.ThreadParentCard
import com.unsilence.app.ui.shared.sensitiveContentPlaceholderPadding
import com.unsilence.app.ui.shared.usesCompactSensitivePlaceholder
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.SurfaceVariant
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private data class BoundEventActions(
    val react: () -> Unit,
    val reactLongPress: () -> Unit,
    val reactWithEmoji: (CustomEmoji) -> Unit,
    val repost: () -> Unit,
    val zap: (ZapRequest) -> Unit,
    val longPress: (() -> Unit)?,
)

@Composable
private fun rememberBoundEventActions(
    model: EventModel,
    row: FeedRow,
    host: EventCardHost,
): BoundEventActions = remember(host.actions, host.services, model.engagementId, model.pubkey, row) {
    BoundEventActions(
        react = { host.services.react(model.engagementId, model.pubkey, "+", null) },
        reactLongPress = {
            host.actions.onReactLongPress?.invoke(model.engagementId, model.pubkey) ?: Unit
        },
        reactWithEmoji = { emoji ->
            host.services.react(
                model.engagementId,
                model.pubkey,
                ":${emoji.shortcode}:",
                emoji.url,
            )
        },
        repost = { host.services.repost(model.engagementId, model.pubkey, row.relayUrl) },
        zap = { request ->
            host.services.zap(model.engagementId, model.pubkey, row.relayUrl, request)
        },
        longPress = host.actions.onLongPress?.let { callback -> { callback(row) } },
    )
}

/**
 * Unified event card — replaces NoteCard + ArticleCard.
 *
 * Consumes a pre-parsed [EventModel] and renders via ContentFlow + primitives.
 * No per-recomposition parsing. Kind-6 repost handling, kind-30023 article
 * layout, and all other kinds share this single entry point.
 */
@Composable
fun EventCard(
    model: EventModel,
    row: FeedRow,
    role: CardRole,
    engagement: EventEngagementSnapshot,
    host: EventCardHost,
    presentation: EventCardPresentation = EventCardPresentation(),
    modifier: Modifier = Modifier,
    avatar: (@Composable (Modifier) -> Unit)? = null,
    extraBody: (@Composable () -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val actions = host.actions
    val services = host.services
    val surface = host.surface
    val lookupProfile: suspend (String) -> UserEntity? = { pubkey -> host.lookupProfile(pubkey) }
    val boundActions = rememberBoundEventActions(model, row, host)
    val newPostAnimated = presentation.newPostAnimated
    val isNewPost = newPostAnimated != null
    val isFocused = presentation.focused

    // Card flash animation — new-post arrival or thread focus highlight
    val flashAlpha = remember { Animatable(if (isNewPost || isFocused) 1f else 0f) }
    LaunchedEffect(isNewPost) {
        if (isNewPost) {
            flashAlpha.snapTo(1f)
            flashAlpha.animateTo(0f, tween(durationMillis = 1000))
            newPostAnimated()
        }
    }
    LaunchedEffect(isFocused) {
        if (isFocused) {
            flashAlpha.snapTo(1f)
            flashAlpha.animateTo(0f, tween(durationMillis = 1000))
        }
    }

    // A cold trust-discovery pass only knows the row author. Report the trusted
    // display/source identities once rendered, including resolved reposts.
    LaunchedEffect(model.pubkey, model.sourcePubkey) {
        surface.onWotSubjectsVisible(setOf(model.pubkey, model.sourcePubkey))
    }
    val authorProfile = collectProfileAsState(model.pubkey, surface.profileFlow)
    // Self-reposts reuse the same resolved author, too.
    val liveSourceProfile = if (model.repost != null && model.sourcePubkey == model.pubkey) {
        authorProfile
    } else if (model.repost != null) {
        collectProfileAsState(model.sourcePubkey, surface.profileFlow)
    } else null
    val sourceProfile = liveSourceProfile?.takeIf { !it.picture.isNullOrBlank() }
        ?: if (model.repost != null && row.pubkey == model.sourcePubkey) {
            UserEntity(
                pubkey = model.sourcePubkey,
                name = row.authorName,
                displayName = row.authorDisplayName,
                picture = row.authorPicture,
                nip05 = row.authorNip05,
            )
        } else {
            liveSourceProfile
        }

    // Fallback profile fetch for reposts when the source's profile hasn't
    // arrived yet — the existing AvatarImage `lookupProfile` debounce covers
    // most cases; this LaunchedEffect catches the long tail.
    if (model.repost != null && sourceProfile?.picture.isNullOrBlank()) {
        LaunchedEffect(model.sourcePubkey) {
            delay(1500)
            host.lookupProfile(model.sourcePubkey)
        }
    }

    // Resolve the EFFECTIVE author profile reactively. Previously we only
    // observed profileFlow for repost inner-authors; non-repost cards read
    // from the FeedRow snapshot, which forced a list-wide recompute every
    // time any profile updated. Now every card observes its own author's
    // profile flow — profile X arriving only re-composes cards by X.
    //
    // The FeedRow author fields remain as the initial snapshot — used as
    // a fallback when the flow hasn't emitted yet, so the first frame after
    // mount doesn't flash empty avatars on rows whose profiles MES already
    // has cached.
    // For repost cards, model.pubkey is the inner (effective) author and
    // model.sourcePubkey is the wrapper author. authorProfile reactively
    // resolves the inner author for both cases.
    val effectiveProfile = authorProfile

    // Live engagement counts. statsFlow re-emits when the reaction/reply-id/
    // repost/zap indexes change for THIS event;
    // distinctUntilChanged inside MES filters out signal bumps caused by
    // unrelated events. Falls back to the FeedRow snapshot when no provider
    // is wired (older surfaces, tests).
    // key(engagementId): forces collectAsState to reseed its remembered
    // State when the slot recycles to a different event. Without this,
    // the State holds the previous event's counts for one or more frames
    // after the slot diffs to a new ID.
    val liveStats = if (surface.statsFlow != null) {
        key(model.engagementId) {
            val flow = surface.statsFlow.invoke(model.engagementId)
            flow.collectCardDataAsState().value
        }
    } else null
    val liveReplyCount    = (liveStats?.replyCount ?: row.replyCount) + presentation.privateReplyCount
    val liveRepostCount   = liveStats?.repostCount   ?: row.repostCount
    val liveReactionCount = liveStats?.reactionCount ?: row.reactionCount
    val liveZapTotalSats  = liveStats?.zapTotalSats  ?: row.zapTotalSats

    // Article layout
    if (role == CardRole.Article || role == CardRole.EmbeddedArticle || model.article != null) {
        SensitiveContentGate(
            contentKey = row.id,
            mode = surface.sensitiveMode,
            sensitive = row.hasContentWarning,
            reason = row.contentWarningReason,
            modifier = modifier.sensitiveContentPlaceholderPadding(role, AppType.card),
            compact = role.usesCompactSensitivePlaceholder,
        ) {
            ArticleLayout(
                model = model,
                row = row,
                engagement = engagement,
                replyCount = liveReplyCount,
                repostCount = liveRepostCount,
                reactionCount = liveReactionCount,
                zapTotalSats = liveZapTotalSats,
                sourceProfile = sourceProfile,
                authorProfile = authorProfile,
                role = role,
                host = host,
                boundActions = boundActions,
                modifier = modifier,
            )
        }
        return
    }

    val flashColor = TextPrimary
    // Standard note layout
    Column(
        modifier = modifier
            .fillMaxWidth()
            // drawBehind defers the Animatable read to the draw phase — reading
            // flashAlpha.value in composition recomposed the whole card subtree
            // every animation frame.
            .drawBehind { drawRect(flashColor.copy(alpha = flashAlpha.value * 0.05f)) },
    ) {
        // Content area gestures live here so they don't intercept action-bar
        // gestures (heart long-press -> emoji picker, zap long-press -> amount
        // picker). The Initial-pass detector is not legacy cruft: it is the
        // way card-level long-press coexists with clickable children (links,
        // quotes, media). A Main-pass combinedClickable waits for unconsumed
        // child presses and never starts its timer there. Embedded QuoteCards
        // stay long-press-free to avoid nested gesture ambiguity; tapping
        // their own body still opens the quote.
        val contentInteractionSource = remember { MutableInteractionSource() }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val longPressModifier = if (boundActions.longPress != null) {
            Modifier.pointerInput(lifecycle, boundActions.longPress) {
                detectCardLongPress(lifecycle) {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    boundActions.longPress()
                }
            }.semantics {
                onLongClick("Post actions") {
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@onLongClick false
                    boundActions.longPress()
                    true
                }
            }
        } else {
            Modifier
        }
        Column(
            modifier = longPressModifier.clickable(
                interactionSource = contentInteractionSource,
                indication = androidx.compose.foundation.LocalIndication.current,
            ) { actions.onNoteClick(model.navigateId) },
        ) {
        // Author header. Picture/displayName/nip05 read live from authorProfile
        // (profileFlow) when present, falling back to the FeedRow snapshot for
        // first-frame stability. authorProfile reactively updates when MES
        // profile data changes — eliminates list-wide feedRows recompute on
        // every kind-0 arrival.
        // For reposts (kind-6), row.author* fields belong to the REPOSTER
        // (toFeedRow uses event.pubkey = wrapper pubkey), so skip them to
        // avoid briefly showing the reposter's identity on the inner author.
        val isRepost = model.repost != null
        val repostTimestamp = if (isRepost && role != CardRole.Thread && role != CardRole.Reply) {
            model.sourceCreatedAt
        } else {
            null
        }
        AuthorHeader(
            pubkey      = model.pubkey,
            picture     = authorProfile?.picture?.takeIf { it.isNotBlank() }
                ?: if (isRepost) null else row.authorPicture,
            displayName = authorProfile?.displayName?.takeIf { it.isNotBlank() }
                ?: authorProfile?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
                ?: (if (isRepost) null else row.displayName)
                ?: "${model.pubkey.take(6)}…${model.pubkey.takeLast(4)}",
            nip05       = authorProfile?.nip05 ?: if (isRepost) null else row.authorNip05,
            createdAt   = model.createdAt.takeIf { surface.showTimestamps },
            onAuthorClick = actions.onAuthorClick,
            onNoteClick = { actions.onNoteClick(model.navigateId) },
            lookupProfile = if (surface.privateRoom) null else lookupProfile,
            wotLookup     = surface.wotLookup,
            feedWotDisplayMode = surface.feedWotDisplayMode,
            repostSourcePubkey = if (isRepost) model.sourcePubkey else null,
            repostSourceProfile = if (isRepost) sourceProfile else null,
            repostSourceCreatedAt = repostTimestamp.takeIf { surface.showTimestamps },
            referenceRepost = model.repost?.payload is RepostPayload.ReferenceOnly,
            avatar = avatar,
        )

        // Thread parent card (Conversations tab)
        presentation.parent?.let { parent ->
            ThreadParentCard(
                event = parent.event,
                author = parent.author,
                host = host,
                videoOwnerId = row.id,
                modifier = Modifier.padding(bottom = AppType.card.gap),
            )
        }

        // Keep protected bodies (including inline video surfaces) out of
        // composition until revealed. HIDE preserves non-feed thread structure.
        SensitiveContentGate(
            contentKey = row.id,
            mode = surface.sensitiveMode,
            sensitive = row.hasContentWarning,
            reason = row.contentWarningReason,
            modifier = Modifier.sensitiveContentPlaceholderPadding(role, AppType.card),
            compact = role.usesCompactSensitivePlaceholder,
        ) {
            Column {
                // Content flow — walks segments and renders primitives
                ContentFlow(
                    model               = model,
                    role                = role,
                    host                = host,
                    videoOwnerId        = row.id,
                    knownLightningAddress = authorProfile?.lud16,
                )

                extraBody?.invoke()
                if (model.poll != null) {
                    PollCard(
                        pollId = model.engagementId,
                        pollAuthorPubkey = model.pubkey,
                        pollCreatedAt = model.createdAt,
                        poll = model.poll,
                        sourceRelay = model.relayUrl,
                        callbacks = surface.pollActions,
                        lookupProfile = lookupProfile,
                        profileFlow = surface.profileFlow,
                        wotLookup = surface.wotLookup,
                        onVoterClick = actions.onAuthorClick,
                        onWotSubjectsVisible = surface.onWotSubjectsVisible,
                        modifier = Modifier.padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
                    )
                }

                // Reference-only repost fallback (empty, id-only, malformed,
                // oversized, mismatched, or bad-signature envelope). Protocol
                // JSON is never rendered; resolve the independently verified
                // target or show a stable unavailable placeholder.
                if (model.repost != null &&
                    model.repost.payload is RepostPayload.ReferenceOnly
                ) {
                    EmptyRepostBody(
                        targetId = model.repost.targetId,
                        addressCoordinate = model.repost.addressCoordinate,
                        relayHints = listOfNotNull(
                            model.repost.relayHint,
                            model.repost.addressRelayHint,
                            model.relayUrl,
                        ).distinct(),
                        targetAuthorPubkey = model.repost.targetAuthorHint,
                        proxyUrl = model.repost.proxyUrl,
                        host = host,
                        role = role,
                        videoOwnerId = row.id,
                    )
                }
            }
        }
        } // end content-area Column (card-level long-press scope)

        // Action bar + inline engagement drawer
        // Optimistic: enabled while profile not yet resolved (null).
        // Disabled only when we know the author has no Lightning address.
        val zapEnabled = authorProfile == null || !authorProfile.lud16.isNullOrBlank()
        var drawerOpen by remember { mutableStateOf(false) }
        EventActionBar(
            noteId          = row.id,
            // Zap state is written under engagementId (inner note for reposts);
            // key flash/loading/optimistic sats off it so reposts animate + show
            // the optimistic amount, not just flip the bolt amber via hasZapped.
            zapTargetId     = model.engagementId,
            replyCount      = liveReplyCount,
            repostCount     = liveRepostCount,
            reactionCount   = liveReactionCount,
            zapTotalSats    = liveZapTotalSats,
            hasReacted = engagement.hasReacted,
            reactionPending = engagement.reactionPending,
            hasReposted     = engagement.hasReposted,
            repostPending = engagement.repostPending,
            hasZapped       = engagement.hasZapped,
            isNwcConfigured = engagement.isNwcConfigured,
            isZapLoading    = engagement.isZapLoading,
            extraZapSats    = engagement.extraZapSats,
            zapFlash        = engagement.zapFlash,
            zapEnabled      = zapEnabled,
            privateRoom     = surface.privateRoom,
            drawerOpen      = drawerOpen,
            onChevronTap    = { drawerOpen = !drawerOpen },
            onNoteClick     = { actions.onNoteClick(model.navigateId) },
            onComment          = { actions.onComment(row, model) },
            onReact            = boundActions.react,
            onReactLongPress   = boundActions.reactLongPress,
            pinnedEmojis       = surface.pinnedEmojis,
            onReactWithEmoji   = boundActions.reactWithEmoji,
            onRepost           = boundActions.repost,
            onQuote            = actions.onQuote,
            onZap              = boundActions.zap,
            onSaveNwcUri       = services.saveNwcUri,
        )

        AnimatedVisibility(
            visible = drawerOpen,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            EngagementDrawer(
                eventId               = model.engagementId,
                statsFlow             = surface.statsFlow,
                zapDetailsForEvent    = surface.zapDetailsForEvent,
                repostPubkeysForEvent = surface.repostPubkeysForEvent,
                reactionsForEvent     = surface.reactionsForEvent,
                profileFlow           = surface.profileFlow,
                lookupProfile         = lookupProfile,
                onProfileTap          = actions.onAuthorClick,
            )
        }
    }
}

/**
 * Article card layout for kind-30023 (NIP-23 long-form).
 * Author row + hero image + title + summary. [CardRole.EmbeddedArticle] omits
 * the action bar and engagement drawer.
 */
@Composable
private fun ArticleLayout(
    model: EventModel,
    row: FeedRow,
    engagement: EventEngagementSnapshot,
    replyCount: Int,
    repostCount: Int,
    reactionCount: Int,
    zapTotalSats: Long,
    sourceProfile: UserEntity?,
    authorProfile: UserEntity?,
    role: CardRole,
    host: EventCardHost,
    boundActions: BoundEventActions,
    modifier: Modifier,
) {
    val article = model.article
    val actions = host.actions
    val services = host.services
    val surface = host.surface
    val lookupProfile: suspend (String) -> UserEntity? = { pubkey -> host.lookupProfile(pubkey) }

    // Resolve the EFFECTIVE author reactively (model.pubkey = inner author for a
    // 6/16 repost). For reposts the FeedRow author.* fields belong to the REPOSTER
    // (toFeedRow uses the wrapper pubkey), so skip them — same rule as the note
    // path (see the standard-layout AuthorHeader) so a reposted article never shows
    // the reposter's identity.
    val isRepost = model.repost != null
    val articleAuthorProfile = authorProfile

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AppType.card.side, vertical = AppType.card.gap)
            .clickable { actions.onArticleClick(row) },
    ) {
        // Author row
        val repostTimestamp = if (isRepost && role != CardRole.Thread && role != CardRole.Reply) {
            model.sourceCreatedAt
        } else {
            null
        }
        AuthorHeader(
            pubkey      = model.pubkey,
            picture     = articleAuthorProfile?.picture?.takeIf { it.isNotBlank() }
                ?: if (isRepost) null else row.authorPicture,
            displayName = articleAuthorProfile?.displayName?.takeIf { it.isNotBlank() }
                ?: articleAuthorProfile?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
                ?: (if (isRepost) null else row.displayName)
                ?: "${model.pubkey.take(6)}…${model.pubkey.takeLast(4)}",
            nip05       = articleAuthorProfile?.nip05 ?: if (isRepost) null else row.authorNip05,
            createdAt   = model.createdAt.takeIf { surface.showTimestamps },
            onAuthorClick = actions.onAuthorClick,
            onNoteClick = { actions.onArticleClick(row) },
            lookupProfile = lookupProfile,
            wotLookup     = surface.wotLookup,
            feedWotDisplayMode = surface.feedWotDisplayMode,
            repostSourcePubkey = if (isRepost) model.sourcePubkey else null,
            repostSourceProfile = if (isRepost) sourceProfile else null,
            repostSourceCreatedAt = repostTimestamp.takeIf { surface.showTimestamps },
        )

        // Card body (grey background with rounded corners)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Sizing.mediaCornerRadius))
                .background(SurfaceVariant),
        ) {
            // Banner image (16:9)
            if (!article?.image.isNullOrBlank()) {
                AutomaticMediaGate(contentKey = article.image) {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f),
                    ) {
                        AsyncImage(
                            model              = rememberWidthImageRequest(article.image, maxWidth, aspectRatio = 16f / 9f, allowRgb565 = true),
                            contentDescription = null,
                            contentScale       = ContentScale.Crop,
                            modifier           = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            // Title
            if (!article?.title.isNullOrBlank()) {
                Text(
                    text       = article.title,
                    color      = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    style = AppTextStyles.subheading,
                    lineHeight = 22.appSp,
                    maxLines   = 2,
                    overflow   = TextOverflow.Ellipsis,
                    modifier   = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppType.card.side)
                        .padding(top = AppType.card.gap, bottom = AppType.card.inlineGap),
                )
            }

            // Summary
            val summary = article?.summary
                ?: model.displayContent.take(150).replace('\n', ' ').ifBlank { null }
            if (!summary.isNullOrBlank()) {
                Text(
                    text     = summary,
                    color    = TextSecondary,
                    style = AppTextStyles.body,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppType.card.side)
                        .padding(bottom = AppType.card.gap),
                )
            }

            if (role != CardRole.EmbeddedArticle) {
                // Action bar + inline engagement drawer
                var drawerOpen by remember { mutableStateOf(false) }
                EventActionBar(
                    // navigateId targets the article itself (inner event for a repost);
                    // EventActionBar keys the Quote action off noteId.
                    noteId          = model.navigateId,
                    zapTargetId     = model.engagementId,
                    replyCount      = replyCount,
                    repostCount     = repostCount,
                    reactionCount   = reactionCount,
                    zapTotalSats    = zapTotalSats,
                    hasReacted = engagement.hasReacted,
                    reactionPending = engagement.reactionPending,
                    hasReposted     = engagement.hasReposted,
                    repostPending = engagement.repostPending,
                    hasZapped       = engagement.hasZapped,
                    isNwcConfigured = engagement.isNwcConfigured,
                    isZapLoading    = engagement.isZapLoading,
                    extraZapSats    = engagement.extraZapSats,
                    zapFlash        = engagement.zapFlash,
                    drawerOpen      = drawerOpen,
                    onChevronTap    = { drawerOpen = !drawerOpen },
                    onNoteClick     = { actions.onNoteClick(row.id) },
                    onComment          = { actions.onComment(row, model) },
                    onReact            = boundActions.react,
                    onReactLongPress   = boundActions.reactLongPress,
                    pinnedEmojis       = surface.pinnedEmojis,
                    onReactWithEmoji   = boundActions.reactWithEmoji,
                    onRepost           = boundActions.repost,
                    onQuote            = actions.onQuote,
                    onZap              = boundActions.zap,
                    onSaveNwcUri       = services.saveNwcUri,
                )

                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    EngagementDrawer(
                        eventId               = model.engagementId,
                        statsFlow             = surface.statsFlow,
                        zapDetailsForEvent    = surface.zapDetailsForEvent,
                        repostPubkeysForEvent = surface.repostPubkeysForEvent,
                        reactionsForEvent     = surface.reactionsForEvent,
                        profileFlow           = surface.profileFlow,
                        lookupProfile         = lookupProfile,
                        onProfileTap          = actions.onAuthorClick,
                    )
                }
            }
        }
    }
}

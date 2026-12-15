package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.AppColors
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.domain.model.quotedMediaPolicy

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.unsilence.app.data.relay.WotSyncIssue
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.shared.rememberFeedScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import com.unsilence.app.ui.shared.ResumedEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.withTimeoutOrNull
import com.unsilence.app.data.relay.WOT_FETCH_TIMEOUT_MS
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.unsilence.app.ui.common.PullThresholdFeedback
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import com.unsilence.app.data.drafts.Draft
import com.unsilence.app.data.drafts.feedDraft
import com.unsilence.app.data.drafts.replyDraftsByParent
import com.unsilence.app.ui.drafts.InlineDraftCard
import com.unsilence.app.ui.drafts.InlineReplyDrafts
import com.unsilence.app.ui.drafts.draftBounds
import com.unsilence.app.ui.drafts.LocalDraftEntry
import androidx.compose.material3.FilledTonalButton
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.model.buildVideoRenderModels
import com.unsilence.app.domain.model.FeedFilter
import com.unsilence.app.domain.model.GlobalFeedLens
import com.unsilence.app.ui.common.EmptyState
import com.unsilence.app.ui.common.LoadingScreen
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.tabSwipe
import com.unsilence.app.ui.shared.EngagementSnapshot
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.shared.eventFeedItems
import com.unsilence.app.ui.shared.rememberVideoPlaybackScope
import com.unsilence.app.ui.shared.threadParentVideoSourceCandidateIds
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.thread.ThreadViewModel
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.foundation.lazy.items
import com.unsilence.app.ui.common.LogoMark

/** Auto-page when the last visible item is within this distance of the
 *  end of the list (excluding the load-more sentinel). 5 rows is roughly
 *  half a viewport on a phone — far enough that the new batch arrives
 *  before the user reaches the bottom, near enough not to over-fetch
 *  while the user is mid-feed. */
private const val AUTO_PAGE_TRIGGER_DISTANCE = 5

private data class FeedViewport(
    val firstVisible: Int,
    val lastVisible: Int,
    val totalItems: Int,
    val loadingMore: Boolean,
    val cardWidthPx: Int,
    val visibleIds: Set<String>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    onArticleClick: (FeedRow) -> Unit,
    scrollToTopTrigger: Int = 0,
    topBarShown: Boolean = true,
    staticTopPadding: Dp = 0.dp,
    staticBottomPadding: Dp = 0.dp,
    onNoteClick: (String) -> Unit = {},
    onComment: (String) -> Unit = {},
    onAuthorClick: (pubkey: String) -> Unit = {},
    onHashtagClick: (String) -> Unit = {},
    onQuote: (String) -> Unit = {},
    onPullRefreshProgress: (Float) -> Unit = {},
    showFindPeopleEmptyState: Boolean = false,
    onFindPeople: () -> Unit = {},
    viewModel: FeedViewModel = hiltViewModel(
        key = "feed-${LocalAppSessionKey.current}",
    ),
    actionsViewModel: NoteActionsViewModel = hiltViewModel(
        key = "note-actions-${LocalAppSessionKey.current}",
    ),
    immersiveThreadViewModel: ThreadViewModel = hiltViewModel(
        key = "immersive-thread-${LocalAppSessionKey.current}",
    ),
    drafts: List<Draft> = emptyList(),
    onResumeDraft: (String, String) -> Unit = { _, _ -> },
    onHideDraft: suspend (Draft) -> Boolean = { false },
    onShowDrafts: () -> Unit = {},
    showComposeControls: Boolean = true,
) {
    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(viewModel.displayWindowReporter)
    LifecycleResumeEffect(viewModel) {
        viewModel.setScreenActive(true)
        onPauseOrDispose { viewModel.setScreenActive(false) }
    }
    val contentFilter by viewModel.contentFilter.collectAsStateWithLifecycle()
    val currentFilter by viewModel.filterFlow.collectAsStateWithLifecycle()
    val currentFeedType by viewModel.feedType.collectAsStateWithLifecycle()
    val globalFeedLens by viewModel.globalFeedLens.collectAsStateWithLifecycle()
    val globalDropCounters by viewModel.globalFeedDropCounters.collectAsStateWithLifecycle()
    val reactions by actionsViewModel.reactions.collectAsStateWithLifecycle()
    val reposts   by actionsViewModel.reposts.collectAsStateWithLifecycle()
    val zappedIds     by actionsViewModel.zappedEventIds.collectAsStateWithLifecycle()
    val zapLoadingIds by actionsViewModel.zapLoading.collectAsStateWithLifecycle()
    val optimisticSats by actionsViewModel.optimisticZapSats.collectAsStateWithLifecycle()
    val zapFlash      by actionsViewModel.zapFlashState.collectAsStateWithLifecycle()
    val isNwcConfigured = actionsViewModel.isNwcConfigured
    val showSnackbar    = LocalShowSnackbar.current
    val isLoadingV     by viewModel.isLoading.collectAsStateWithLifecycle()
    val isLoadingMore by viewModel.isLoadingMore.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val presentation by viewModel.presentation.collectAsStateWithLifecycle()
    val feedEvents = presentation.rows
    val engagementRetryRevision by actionsViewModel.engagementRetryRevision.collectAsStateWithLifecycle()
    LaunchedEffect(engagementRetryRevision) {
        viewModel.retryVisibleEngagement(engagementRetryRevision)
    }
    val feedShowDot   by viewModel.showDot.collectAsStateWithLifecycle()
    val rawEventCount by viewModel.rawEventCount.collectAsStateWithLifecycle()
    val wotLookup = rememberCardWotLookup(viewModel.wotLookups)
    val feedWotDisplayMode by viewModel.feedWotDisplayMode.collectAsStateWithLifecycle()

    val coldStartState by viewModel.coldStartState.collectAsStateWithLifecycle()
    val trustedHydrationIssue by viewModel.trustedHydrationIssue.collectAsStateWithLifecycle()
    val retryingIssue by viewModel.retryingTrustedIssue.collectAsStateWithLifecycle()
    val sensitiveMode  by viewModel.sensitiveContentMode.collectAsStateWithLifecycle()
    val standalone = remember(drafts) { drafts.feedDraft() }
    val replies = remember(drafts) { drafts.replyDraftsByParent() }
    val headerCount = if (standalone != null) 1 else 0
    val listState = rememberFeedScrollState(
        feedEvents,
        leadingItems = headerCount,
        restorationReady = presentation.restorationReady,
        restorationScope = remember(presentation.selection) {
            presentation.selection?.scrollRestorationScope()
        },
        scrollToTopTrigger = scrollToTopTrigger,
    )
    val scrollScope = rememberCoroutineScope()
    val cardWidthPx = LocalWindowInfo.current.containerSize.width


    val owner = actionsViewModel.currentPubkey
    val standaloneCard: (@Composable () -> Unit)? = standalone?.let { draft ->
        {
            InlineDraftCard(draft, owner, owner?.let { collectProfileAsState(it, viewModel::profileFlow) },
                "feed-slot", onResumeDraft,
                onHide = {
                    scrollScope.launch {
                        if (!onHideDraft(draft)) showSnackbar("Couldn’t hide draft. Try again.")
                    }
                },
                onShowDrafts = onShowDrafts.takeIf { drafts.size > 1 })
        }
    }

    // ── Long-press bottom sheet state ────────────────────────────────────────
    var actionsRow by remember { mutableStateOf<FeedRow?>(null) }

    // ── Emoji reaction picker state ─────────────────────────────────────────
    // (eventId, pubkey) of the note being custom-reacted to
    var emojiReactTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showFullEmojiPicker by remember { mutableStateOf(false) }
    val openEmojiSettings = com.unsilence.app.ui.common.LocalOpenEmojiSettings.current
    val pinnedShortcodes by actionsViewModel.pinnedEmojiShortcodes.collectAsStateWithLifecycle()
    val pinnedEmojis by actionsViewModel.pinnedEmojis.collectAsStateWithLifecycle()

    // ── Action failure snackbar ──────────────────────────────────────────────
    ResumedEffect(Unit) {
        actionsViewModel.actionError.collect { showSnackbar(it) }
    }

    // ── New-post flash — only live-tail arrivals, not batch/snapshot/Load More ──
    val events = feedEvents
    val liveArrivalIds by viewModel.liveArrivalIds.collectAsStateWithLifecycle()
    val showThreadParents = contentFilter == FeedContentFilter.REPLIES_ONLY
    val immersiveMode = currentFilter.isImmersiveVideoMode()
    val isTrustedGlobal = currentFeedType is FeedType.Global && globalFeedLens == GlobalFeedLens.TRUSTED
    val openingDragged by viewModel.trustedOpeningDragged.collectAsStateWithLifecycle()
    if (isTrustedGlobal) {
        ResumedEffect(listState, viewModel) {
            listState.interactionSource.interactions.collect { interaction ->
                if (interaction is androidx.compose.foundation.interaction.DragInteraction.Start) viewModel.markTrustedFeedDrag()
            }
        }
    }
    val trustedGlobalHydrating = isTrustedGlobal && globalDropCounters.pendingAuthors > 0
    val visibleIssue = retryingIssue ?: trustedHydrationIssue
    val trustedGlobalFailed = trustedGlobalHydrating && visibleIssue != null
    if (isTrustedGlobal && !openingDragged && !immersiveMode && !isLoadingV && !isRefreshing && rawEventCount > 0 &&
        presentation.restorationReady && !trustedGlobalFailed
    ) {
        TrustedOpeningFill(listState, events.lastOrNull()?.id, trustedGlobalHydrating,
            viewModel.checkingTrustedScores, presentation.paging.generation, viewModel::fillTrustedOpening)
    }
    val immersiveItems = remember(events, immersiveMode) {
        if (!immersiveMode) {
            emptyList()
        } else {
            val rowsById = events.associateBy { it.id }
            selectImmersiveVideoItems(
                rows = events,
                videoModelsFor = { id ->
                    actionsViewModel.getVideoRenderModels(id).takeIf { it.isNotEmpty() }
                        ?: rowsById[id]?.let(::buildVideoRenderModels).orEmpty()
                },
                repostTargetFor = actionsViewModel::getCachedEvent,
                authorPubkeyFor = { id -> actionsViewModel.getCachedEventModel(id)?.pubkey },
            )
        }
    }

    // ── Shared video playback — all wiring in one call ───────────────────────
    val videoScope = rememberVideoPlaybackScope(
        ownerId = "feed",
        holder = actionsViewModel.sharedPlayerHolder,
        events = events,
        listState = listState,
        videoModelProvider = actionsViewModel::getVideoRenderModels,
        cachedModelProvider = actionsViewModel::getCachedEventModel,
        additionalVideoSourceCandidateIds = if (showThreadParents) {
            ::threadParentVideoSourceCandidateIds
        } else null,
    )

    // ── Shared callbacks + engagement snapshot ────────────────────────────────
    val engagement = remember(reactions, reposts, zappedIds, isNwcConfigured, zapLoadingIds, optimisticSats, zapFlash) {
        EngagementSnapshot(
            reactedIds = reactions.confirmed,
            pendingReactionIds = reactions.pending,
            pendingRepostIds = reposts.pending,
            repostedIds = reposts.confirmed,
            zappedIds = zappedIds,
            isNwcConfigured = isNwcConfigured,
            zapLoadingIds = zapLoadingIds,
            optimisticZapSats = optimisticSats,
            zapFlash = zapFlash,
        )
    }
    val cardHost = remember(
        currentFilter.showTypes,
        viewModel,
        actionsViewModel,
        pinnedEmojis,
        wotLookup,
        feedWotDisplayMode,
        videoScope,
        sensitiveMode,
        onNoteClick,
        onComment,
        onAuthorClick,
        onHashtagClick,
        onArticleClick,
        onQuote,
    ) {
        actionsViewModel.eventCardHost(
            actions = EventCardActions(
                onNoteClick = onNoteClick,
                onComment = { _, model -> onComment(model.navigateId) },
                onAuthorClick = onAuthorClick,
                onHashtagClick = onHashtagClick,
                onQuote = onQuote,
                onArticleClick = onArticleClick,
                onReactLongPress = { id, pk ->
                    emojiReactTarget = id to pk
                    showFullEmojiPicker = true
                },
                onLongPress = { row -> actionsRow = row },
            ),
            profileFlow = viewModel::profileFlow,
            statsFlow = viewModel::statsFlow,
            zapDetailsForEvent = viewModel::zapDetailsForEvent,
            repostPubkeysForEvent = viewModel::repostPubkeysForEvent,
            reactionsForEvent = viewModel::reactionsForEvent,
            pinnedEmojis = pinnedEmojis,
            videoScope = videoScope,
            sensitiveMode = sensitiveMode,
            wotLookup = wotLookup,
            feedWotDisplayMode = feedWotDisplayMode,
            onWotSubjectsVisible = viewModel::requestWotHydration,
            pollActions = actionsViewModel.pollActionCallbacks(),
            quotedMediaPolicy = currentFilter.quotedMediaPolicy(),
        )
    }

    var handledTopTrigger by rememberSaveable { mutableStateOf(scrollToTopTrigger) }
    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger != handledTopTrigger) {
            handledTopTrigger = scrollToTopTrigger
            listState.animateScrollToItem(0)
        }
    }

    // Intent-based at-top: only user-driven scrolling changes _isAtTop.
    // Prepends change firstVisibleItemIndex without scrolling — they must
    // NOT flip _isAtTop false.  isScrollInProgress is true only during a
    // user drag/fling, never during a layout-driven index shift.
    val isAtTop by viewModel.isAtTop.collectAsStateWithLifecycle()
    var previousHeaderCount by remember { mutableIntStateOf(headerCount) }
    LaunchedEffect(headerCount) {
        if (previousHeaderCount == 0 && headerCount > 0 && isAtTop && !listState.isScrollInProgress) {
            listState.requestScrollToItem(0)
        }
        previousHeaderCount = headerCount
    }

    LaunchedEffect(listState) {
        var wasScrolling = false
        snapshotFlow {
            Triple(
                listState.isScrollInProgress,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
            )
        }.collect { (scrolling, idx, offset) ->
            if (scrolling || wasScrolling) {
                viewModel.setAtTop(idx == 0 && offset == 0)
            }
            wasScrolling = scrolling
        }
    }

    // Row projection can finish after the arrival signal. Pin when the new head is displayed.
    val pinnedHead = events.firstOrNull()?.id?.takeIf {
        it in liveArrivalIds || (isTrustedGlobal && !openingDragged && presentation.restorationReady)
    }
    PinFeedHead(listState, pinnedHead, isAtTop)

    // Tab row: constant height, slides via offset (no height-collapse jerk)
    val tabRowHeight = 48.dp
    val totalTopPadding = staticTopPadding + tabRowHeight
    val tabRowOffset by animateDpAsState(
        targetValue   = if (topBarShown) 0.dp else -(totalTopPadding + 8.dp),
        animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing),
        label         = "tabRowOffset",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        if (immersiveMode) {
            // Hard composition boundary: the card list must not remain hit-testable
            // behind the immersive SurfaceView during a Crossfade transition.
            ImmersiveVideoFeed(
                items = immersiveItems,
                holder = actionsViewModel.sharedPlayerHolder,
                host = cardHost,
                engagement = engagement,
                threadViewModel = immersiveThreadViewModel,
                isLoadingMore = isLoadingMore,
                onLoadMore = viewModel::loadMore,
                onPageSettled = { row ->
                    val index = events.indexOfFirst { it.id == row.id }
                    if (index >= 0) {
                        viewModel.onViewportChanged(index, index, cardWidthPx)
                    }
                },
                onExit = { viewModel.updateFilter(FeedFilter()) },
            )
        } else {
            // ── Swipe left/right to switch Notes ↔ Conversations ──────────
            Crossfade(
            targetState = when {
                coldStartState == FeedViewModel.ColdStartState.LOADING -> "loading"
                isLoadingV && events.isEmpty() -> "loading"
                !isLoadingV && events.isEmpty() && trustedGlobalHydrating -> "trust"
                !isLoadingV && events.isEmpty() && currentFeedType is FeedType.Following &&
                    showFindPeopleEmptyState -> "empty_following"
                !isLoadingV && events.isEmpty() && rawEventCount == 0 -> "empty"
                !isLoadingV && events.isEmpty() && rawEventCount > 0 -> "filtered_empty"
                else -> "content"
            },
            label = "feedState",
            modifier = Modifier
                .fillMaxSize()
                .tabSwipe(
                    key = contentFilter,
                    onPrevious = { if (contentFilter == FeedContentFilter.REPLIES_ONLY) viewModel.setContentFilter(FeedContentFilter.NOTES_ONLY) },
                    onNext = { if (contentFilter == FeedContentFilter.NOTES_ONLY) viewModel.setContentFilter(FeedContentFilter.REPLIES_ONLY) },
                ),
        ) { screenState ->
        when (screenState) {
            "loading" -> {
                LoadingScreen()
            }

            "trust" -> {
                if (visibleIssue != null) {
                    TrustedFeedUnavailable(
                        issue = visibleIssue,
                        checking = retryingIssue != null,
                        onRetry = viewModel::retryTrustedHydration,
                        onShowRaw = viewModel::showGlobalRawTemporarily,
                        modifier = Modifier.padding(top = totalTopPadding, bottom = staticBottomPadding),
                    )
                } else if (trustedGlobalHydrating) {
                    EmptyState(icon = Icons.Outlined.Forum, message = "Checking trust scores…")
                }
            }

            "empty_following" -> {
                EmptyFollowingGraphState(onFindPeople = onFindPeople)
            }

            "empty" -> {
                EmptyState(
                    icon    = Icons.Outlined.Forum,
                    message = "No posts yet",
                    hint    = "Tap to retry",
                    modifier = Modifier.clickable { viewModel.refresh() },
                )
            }

            "filtered_empty" -> {
                EmptyState(
                    icon    = Icons.Outlined.Forum,
                    message = if (contentFilter == FeedContentFilter.REPLIES_ONLY)
                        "No conversations yet" else "No notes match",
                    hint    = if (isTrustedGlobal) {
                        if (isLoadingMore) "Loading more…" else "Tap to load more"
                    } else "Loading more...",
                    modifier = if (isTrustedGlobal && !isLoadingMore) Modifier.clickable { viewModel.loadMore() } else Modifier,
                )
            }

            else -> {
                val pullState = rememberPullToRefreshState()
                val haptic = LocalHapticFeedback.current
                val refreshingNow by rememberUpdatedState(isRefreshing)
                LaunchedEffect(pullState, haptic) {
                    val threshold = PullThresholdFeedback()
                    snapshotFlow { pullState.distanceFraction to refreshingNow }.collect { (fraction, refreshing) ->
                        if (threshold.update(fraction, refreshing)) {
                            haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        }
                    }
                }
                LaunchedEffect(pullState, onPullRefreshProgress) {
                    snapshotFlow { pullState.distanceFraction }
                        .collect { onPullRefreshProgress(it.coerceAtLeast(0f)) }
                }
                DisposableEffect(pullState, onPullRefreshProgress) {
                    onDispose { onPullRefreshProgress(0f) }
                }
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh    = { viewModel.triggerRefresh() },
                    state        = pullState,
                    modifier     = Modifier.fillMaxSize(),
                    indicator    = {},
                ) {
                AvatarLazyColumn(
                    state    = listState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(top = totalTopPadding, bottom = staticBottomPadding),
                ) {
                    // A non-event key keeps the private draft out of viewport and relay ID sets.
                    if (events.isNotEmpty() && standaloneCard != null) item(key = -1) { standaloneCard() }
                    eventFeedItems(
                        events = events,
                        engagement = engagement,
                        host = cardHost,
                        role = CardRole.Feed,
                        newEventIds = liveArrivalIds,
                        onNewPostAnimated = { viewModel.clearLiveArrival(it) },
                        showThreadParents = showThreadParents,
                        afterRow = if (replies.isEmpty()) null else { row ->
                            val target = if (row.kind == 6 || row.kind == 16)
                                actionsViewModel.getEventModel(row.id)?.navigateId ?: row.id else row.id
                            InlineReplyDrafts(replies[target], owner, viewModel::profileFlow, row.id, 1, onResumeDraft)
                        },
                    )

                    if (isTrustedGlobal && (trustedGlobalHydrating || globalDropCounters.total > 0)) {
                        item(key = "trusted-global-footer") {
                            Column(Modifier.fillMaxWidth().padding(Spacing.small), horizontalAlignment = Alignment.CenterHorizontally) {
                                if (trustedGlobalFailed) {
                                    TextButton(enabled = retryingIssue == null, onClick = viewModel::retryTrustedHydration) {
                                        Text("Couldn’t check some scores · Retry")
                                    }
                                } else if (trustedGlobalHydrating) {
                                    Text("Checking trust scores…", color = TextSecondary, style = AppTextStyles.caption)
                                }
                                if (globalDropCounters.total > 0) {
                                    val scoreFilter by viewModel.wotScoreFilter.collectAsStateWithLifecycle()
                                    val minimum = scoreFilter?.takeIf { it.enabled }?.minimum
                                    val hidden = "Hidden by Trusted: ${globalDropCounters.total}"
                                    Text(if (minimum == null) hidden else "$hidden · minimum WoT score $minimum",
                                        color = TextSecondary, style = AppTextStyles.caption)
                                }
                            }
                        }
                    }

                    // "Load more" button at the end of the current batch.
                    // Transitions to a spinner while loading.
                    if (events.isNotEmpty()) {
                        item(key = "load-more") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = Spacing.large),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isLoadingMore) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        color = TextSecondary,
                                        strokeWidth = 1.5.dp,
                                    )
                                } else if (!presentation.paging.canLoadMore) {
                                    Text(
                                        text = "Reading limit reached · return to top or refresh",
                                        style = AppTextStyles.bodySmall,
                                        color = TextSecondary,
                                    )
                                } else {
                                    Text(
                                        text = "Load more",
                                        style = AppTextStyles.bodySmall,
                                        color = TextSecondary,
                                        modifier = Modifier
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = androidx.compose.foundation.LocalIndication.current,
                                            ) { viewModel.loadMore() }
                                            .background(
                                                color = Surface1,
                                                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                            )
                                            .padding(horizontal = Spacing.large, vertical = Spacing.small),
                                    )
                                }
                            }
                        }
                    }
                }
                } // PullToRefreshBox

                // Viewport tracking — warm-zone hydration + auto-paging.
                // _isAtTop is driven by the gesture-based snapshotFlow above,
                // NOT from this sampled index (which drifts on prepends).
                ResumedEffect(events, cardWidthPx, contentFilter, headerCount) {
                    if (events.isNotEmpty() && cardWidthPx > 0) {
                        val info = listState.layoutInfo
                        val first = info.visibleItemsInfo.firstOrNull()?.index
                            ?: listState.firstVisibleItemIndex
                        val last = info.visibleItemsInfo.lastOrNull()?.index
                            ?: (first + 8).coerceAtMost(events.lastIndex)
                        viewModel.onViewportChanged(
                            first = (first - headerCount).coerceAtLeast(0),
                            last = (last - headerCount).coerceAtLeast(0),
                            cardWidthPx = cardWidthPx,
                            visibleIds = info.visibleItemsInfo.mapNotNull { it.key as? String }.toSet(),
                        )
                    }
                }

                @OptIn(kotlinx.coroutines.FlowPreview::class)
                ResumedEffect(headerCount, isTrustedGlobal) {
                    snapshotFlow {
                        val info = listState.layoutInfo
                        val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
                        val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                        val total = info.totalItemsCount
                        FeedViewport((first - headerCount).coerceAtLeast(0), (last - headerCount).coerceAtLeast(0),
                            total - headerCount, isLoadingMore, cardWidthPx,
                            info.visibleItemsInfo.mapNotNull { it.key as? String }.toSet())
                    }.sample(100).collect { viewport ->
                        viewModel.onViewportChanged(
                            first = viewport.firstVisible,
                            last = viewport.lastVisible,
                            cardWidthPx = viewport.cardWidthPx,
                            visibleIds = viewport.visibleIds,
                        )
                        // total includes the "load-more" sentinel item when
                        // events.isNotEmpty(). last >= total - 1 - trigger
                        // means the user is within `trigger` rows of the bottom.
                        if ((!isTrustedGlobal || openingDragged) && !viewport.loadingMore && viewport.totalItems > 0 &&
                            viewport.lastVisible >= viewport.totalItems - 1 - AUTO_PAGE_TRIGGER_DISTANCE
                        ) {
                            viewModel.loadMore()
                        }
                    }
                }
            }
        }
        } // Crossfade
        }

        // ── Tab row overlay (slides with top bar via offset, no height collapse) ─
        if (!immersiveMode) {
            if (events.isEmpty() && standaloneCard != null) {
                Box(Modifier.fillMaxWidth().padding(top = totalTopPadding)) { standaloneCard() }
            }
            if (standalone != null && events.isNotEmpty() && showComposeControls) {
                val slotOffscreen by remember(listState) {
                    derivedStateOf { listState.firstVisibleItemIndex > 0 }
                }
                if (slotOffscreen) {
                    val origin = "${LocalDraftEntry.current}/feed-shortcut/${standalone.key}"
                    FilledTonalButton(
                        onClick = { onResumeDraft(standalone.key, origin) },
                        modifier = Modifier.align(Alignment.BottomEnd)
                            .padding(end = 80.dp, bottom = staticBottomPadding + Spacing.medium + 18.dp)
                            .draftBounds(origin),
                    ) { Text("Resume draft") }
                }
            }
            PendingPostsPill(
                pendingCount = viewModel.pendingCount,
                atTop = isAtTop,
                onClick = {
                    viewModel.showNewest()
                    scrollScope.launch { listState.scrollToItem(0) }
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (topBarShown) totalTopPadding + Spacing.small else Spacing.xl),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset { IntOffset(0, (staticTopPadding + tabRowOffset).roundToPx()) }
                    .fillMaxWidth()
                    .height(tabRowHeight)
                    .background(Background),
            ) {
                FeedContentTabs(
                    selected = contentFilter,
                    onSelect = { viewModel.setContentFilter(it) },
                )
            }
        }
    }


    if (videoScope.showFullscreenVideo) {
        FullScreenVideoDialog(
            exoPlayer = videoScope.exoPlayer,
            videoUrl  = videoScope.activeVideoUrl,
            onDismiss = { videoScope.dismissFullscreen() },
        )
    }

    // ── Long-press actions bottom sheet ──────────────────────────────────────
    PostActionsHost(
        row = actionsRow,
        profileFlow = viewModel::profileFlow,
        canDelete = { row -> actionsViewModel.isOwnPubkey(row.pubkey) },
        onMuteUser = actionsViewModel::muteUser,
        onReport = { row, type -> actionsViewModel.reportEvent(row.id, row.pubkey, type) },
        pendingDeletions = actionsViewModel.pendingDeletions,
        onDelete = { row -> actionsViewModel.deleteEvent(row.id, row.pubkey) },
        eventModelProvider = actionsViewModel::getEventModel,
        relayProvenance = actionsViewModel::relayProvenance,
        onDismiss = { actionsRow = null },
    )

    // ── Full emoji picker sheet ─────────────────────────────────────────────
    if (showFullEmojiPicker && emojiReactTarget != null) {
        val (eventId, pubkey) = emojiReactTarget!!
        EmojiPickerSheet(
            emojis = actionsViewModel.getSubscribedEmojis(),
            pinnedShortcodes = pinnedShortcodes,
            onSelect = { emoji ->
                actionsViewModel.react(eventId, pubkey, ":${emoji.shortcode}:", emoji.url)
                showFullEmojiPicker = false
                emojiReactTarget = null
            },
            onTogglePin = { actionsViewModel.togglePinnedEmoji(it) },
            onOpenSettings = openEmojiSettings,
            onDismiss = {
                showFullEmojiPicker = false
                emojiReactTarget = null
            },
            categories = actionsViewModel.getSubscribedEmojisBySet(),
        )
    }
}

@Composable
internal fun TrustedFeedUnavailable(
    issue: WotSyncIssue,
    checking: Boolean,
    onRetry: () -> Unit,
    onShowRaw: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Outlined.Forum, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(40.dp))
        Text(
            "Trusted posts unavailable", color = TextPrimary, style = AppTextStyles.subheading,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = Spacing.medium),
        )
        Text(
            when (issue) {
                WotSyncIssue.NoRelayOverTor -> "Couldn’t reach a scoring relay over Tor."
                WotSyncIssue.NoRelay -> "Couldn’t find a scoring relay."
                WotSyncIssue.Unconfirmed -> "The fallback relay returned no matching scores."
                WotSyncIssue.Incomplete -> "Couldn’t finish checking trust scores."
            },
            color = TextSecondary, style = AppTextStyles.body, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = Spacing.small),
        )
        Button(
            onClick = onRetry, enabled = !checking, shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand, contentColor = OnAccent),
            modifier = Modifier.padding(top = Spacing.large).widthIn(max = 224.dp).fillMaxWidth(),
        ) {
            Text(if (checking) "Checking trust scores…" else "Retry", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            "Global Raw skips the trust filter for this session. You may see spam.",
            color = TextSecondary, style = AppTextStyles.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 300.dp).padding(top = Spacing.xl),
        )
        TextButton(onClick = onShowRaw) { Text("Show Global Raw", color = Brand) }
    }
}

@Composable
private fun EmptyFollowingGraphState(onFindPeople: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LogoMark(sizeDp = 76.dp, static = true)
        Text(
            text = "Your feed is waiting",
            color = TextPrimary,
            style = AppTextStyles.subheading,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = Spacing.medium),
        )
        Text(
            text = "Follow a few people to make this space yours.",
            color = TextSecondary,
            style = AppTextStyles.body,
            modifier = Modifier.padding(top = Spacing.small),
        )
        Button(
            onClick = onFindPeople,
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Brand,
                contentColor = OnAccent,
            ),
            modifier = Modifier.padding(top = Spacing.large),
        ) {
            Text("Find your people", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun FeedContentTabs(
    selected: FeedContentFilter,
    onSelect: (FeedContentFilter) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Background),
    ) {
        for (tab in FeedContentFilter.entries) {
            val label = when (tab) {
                FeedContentFilter.NOTES_ONLY -> "Notes"
                FeedContentFilter.REPLIES_ONLY -> "Conversations"
            }
            val isSelected = tab == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = androidx.compose.foundation.LocalIndication.current,
                        onClick = { onSelect(tab) },
                    )
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (isSelected) TextPrimary else AppColors.mutedLabel,
                    style = AppTextStyles.body,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}


@Composable
internal fun PinFeedHead(listState: LazyListState, head: String?, atTop: Boolean) {
    LaunchedEffect(head) {
        if (head != null && atTop && !listState.isScrollInProgress) listState.requestScrollToItem(0)
    }
}

/** Wait for the first active score batch, even when live arrivals keep other authors pending. */
@Composable
internal fun TrustedOpeningFill(
    listState: LazyListState,
    lastCard: String?,
    pending: Boolean,
    checking: StateFlow<Boolean>,
    generation: Long,
    fill: () -> Unit,
) {
    val underfilled by remember(listState, lastCard) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.firstOrNull { it.key == lastCard }
            lastCard == null || (last != null && !listState.canScrollBackward &&
                last.offset + last.size < layout.viewportEndOffset - layout.afterContentPadding)
        }
    }
    val currentFill by rememberUpdatedState(fill)
    ResumedEffect(underfilled, pending, checking, generation) {
        if (underfilled) {
            if (pending) {
                withTimeoutOrNull(WOT_FETCH_TIMEOUT_MS) {
                    checking.dropWhile { !it }.first { !it }
                }
            }
            if (underfilled) currentFill()
        }
    }
}

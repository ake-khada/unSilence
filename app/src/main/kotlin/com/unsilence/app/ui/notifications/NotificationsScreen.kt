package com.unsilence.app.ui.notifications

import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import com.unsilence.app.ui.common.AvatarLazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import com.unsilence.app.data.memory.NotificationRow
import com.unsilence.app.ui.shared.FeedScrollAnchor
import com.unsilence.app.ui.shared.feedAnchorNeighbors
import com.unsilence.app.ui.shared.pendingFeedRestoreIndex
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.ui.common.EmptyState
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.feed.EmbeddedArticleCard
import com.unsilence.app.ui.feed.EventCardActions
import com.unsilence.app.ui.feed.EventCardHost
import com.unsilence.app.ui.feed.NoteActionsViewModel
import com.unsilence.app.ui.feed.eventCardHost
import com.unsilence.app.ui.shared.EmbeddedEventCard
import com.unsilence.app.ui.shared.FeedDivider
import com.unsilence.app.ui.shared.MutedContentHiddenCard
import com.unsilence.app.ui.shared.NotificationEventRow
import com.unsilence.app.ui.thread.AMBER_REQUIRED
import com.unsilence.app.ui.thread.LocalPrivateInbox
import com.unsilence.app.ui.thread.ReplyTimeline
import com.unsilence.app.ui.thread.withPrivateReplies
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.coroutines.flow.distinctUntilChanged

internal class NotificationPosition(val list: LazyListState = LazyListState(), val restoredSpan: Int = 0)

/** Back keeps the feed-style anchor. An explicit bell tap starts a fresh position once. */
@Composable
internal fun rememberNotificationPosition(
    timeline: ReplyTimeline<NotificationRow>,
    filter: NotifFilter,
    scrollToTopTrigger: Int,
    loading: Boolean,
): NotificationPosition? {
    // The inbox can be ready before public rows. Measuring only the private slots
    // would clamp the saved index and make one of those slots the new anchor.
    if (loading) return null
    val current by rememberUpdatedState(timeline)
    val saver = remember(filter, scrollToTopTrigger) {
        listSaver<NotificationPosition, Any>(
            save = { position ->
                val list = position.list
                val index = list.firstVisibleItemIndex
                val keys = current.scrollKeys { it.key }
                val anchor = FeedScrollAnchor(
                    index, list.firstVisibleItemScrollOffset, keys.getOrNull(index).orEmpty(),
                    feedAnchorNeighbors(keys.size, index, keys::get),
                )
                val last = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                val span = if (last == null) position.restoredSpan else last - index + 1
                listOf(filter.name, scrollToTopTrigger, span) + anchor.save()
            },
            restore = { saved ->
                // Inputs reset a live tab. A saved tab must also check them on restore.
                if (saved[0] != filter.name || saved[1] != scrollToTopTrigger) return@listSaver null
                val anchor = FeedScrollAnchor.restore(saved.drop(3))
                val index = pendingFeedRestoreIndex(
                    current.scrollKeys { it.key }, anchor.eventId, anchor.index,
                    restorationReady = true, neighbors = anchor.neighbors,
                ) ?: 0
                NotificationPosition(LazyListState(index, anchor.offset), saved[2] as Int)
            },
        )
    }
    return rememberSaveable(filter, scrollToTopTrigger, saver = saver) { NotificationPosition() }
}

/**
 * Activity headers plus the shared action-bar-free embedded content card.
 * Only the viewport's targets are resolved; no engagement hydration or autoplay.
 */
@Composable
fun NotificationsScreen(
    onNoteClick: (String) -> Unit,
    onProfileClick: (String) -> Unit,
    onHashtagClick: (String) -> Unit,
    onQuote: (String) -> Unit,
    actionsViewModel: NoteActionsViewModel,
    staticTopPadding: Dp = 0.dp,
    staticBottomPadding: Dp = 0.dp,
    scrollToTopTrigger: Int = 0,
    viewModel: NotificationsViewModel = hiltViewModel(
        key = "notif-${LocalAppSessionKey.current}",
    ),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val inbox = LocalPrivateInbox.current
    val page = inbox?.page
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val timeline = remember(state.items, page, filter) {
        ReplyTimeline(state.items, page?.incoming(filter == NotifFilter.Following).orEmpty()) { it.mostRecentAt }
    }
    val position = rememberNotificationPosition(timeline, filter, scrollToTopTrigger, state.loading)
    if (position == null) {
        Box(Modifier.fillMaxSize().background(Background), contentAlignment = Alignment.Center) {
            if (timeline.empty) CircularProgressIndicator(color = Brand)
        }
        return
    }
    if (timeline.locked.isNotEmpty()) SecureWindow()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, timeline.locked) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (timeline.locked.isNotEmpty()) inbox?.markSeen(timeline.locked)
        }
    }
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.uiState.collect { viewModel.markSeen() }
        }
    }
    val wotLookupState = viewModel.wotLookups.collectAsStateWithLifecycle()
    val wotLookups by wotLookupState
    val wotLookup = rememberCardWotLookup(wotLookupState)
    val scoreFilter by viewModel.wotScoreFilter.collectAsStateWithLifecycle()
    val feedWotDisplayMode by viewModel.feedWotDisplayMode.collectAsStateWithLifecycle()
    val sensitiveMode by viewModel.sensitiveMode.collectAsStateWithLifecycle()
    val previews by viewModel.previews.collectAsStateWithLifecycle()
    val listState = position.list
    // A tall card's offset may exceed its placeholder height. Project the saved viewport
    // from local data before the first measure. Only measured targets can start lookups.
    val initialTargets = remember(position) {
        val first = listState.firstVisibleItemIndex
        if (position.restoredSpan == 0) emptyList() else notificationPreviewTargets(
            state.items, timeline.publicIndex(first),
            timeline.publicIndex(first + position.restoredSpan - 1, end = true),
        )
    }
    var targets by remember(position) { mutableStateOf<List<String>?>(null) }
    val projecting = targets == null && initialTargets.any { it !in previews }
    var loadingTargets by remember(position) { mutableStateOf<Set<String>>(emptySet()) }
    val cardWidthPx = LocalWindowInfo.current.containerSize.width
    val warmIds = remember(previews, sensitiveMode, targets != null) {
        if (targets == null) emptyList() else previews.mapNotNull { (id, preview) ->
            id.takeIf {
                preview is NotificationPreview.Ready &&
                    (sensitiveMode != SensitiveContentMode.HIDE || !preview.event.hasContentWarning)
            }
        }
    }
    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(viewModel.displayWindowReporter)
    val visiblePreviewIds by remember(timeline, listState) {
        androidx.compose.runtime.derivedStateOf {
            listState.layoutInfo.visibleItemsInfo.mapNotNull { timeline.publicAt(it.index)?.previewTargetId() }.toSet()
        }
    }
    com.unsilence.app.ui.shared.ResumedEffect(warmIds, cardWidthPx, visiblePreviewIds) {
        val rows = viewModel.previewWarmRows(warmIds)
        actionsViewModel.warmCardWindow(
            viewModel.displayWindowReporter, rows, 0, rows.lastIndex, cardWidthPx,
            hydrateEngagement = false,
            maxRows = NOTIFICATION_PREVIEW_WINDOW,
            visibleIds = visiblePreviewIds,
        )
    }

    LaunchedEffect(timeline, listState) {
        if (targets == null && initialTargets.isNotEmpty()) viewModel.setPreviewTargets(initialTargets)
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty() && !timeline.empty) return@snapshotFlow null
            notificationPreviewTargets(
                state.items,
                timeline.publicIndex(visible.firstOrNull()?.index ?: -1),
                timeline.publicIndex(visible.lastOrNull()?.index ?: -1, end = true),
            )
        }.distinctUntilChanged().collect { ids ->
            if (ids == null) return@collect
            targets = ids
            viewModel.setPreviewTargets(ids)
        }
    }
    LaunchedEffect(targets) {
        val ids = targets ?: return@LaunchedEffect
        loadingTargets = ids.toSet()
        viewModel.loadPreviewTargets(ids, actionsViewModel::lookupEvent) { id ->
            loadingTargets = loadingTargets - id
        }
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.setPreviewTargets(emptyList()) }
    }
    val host = remember(
        actionsViewModel, viewModel, onNoteClick, onProfileClick, onHashtagClick, onQuote,
        sensitiveMode, wotLookup, feedWotDisplayMode,
    ) {
        actionsViewModel.eventCardHost(
            actions = EventCardActions(
                onNoteClick = onNoteClick,
                onComment = { _, model -> onNoteClick(model.navigateId) },
                onAuthorClick = onProfileClick,
                onHashtagClick = onHashtagClick,
                onQuote = onQuote,
                onArticleClick = { onNoteClick(it.id) },
                onReactLongPress = null,
                onLongPress = null,
            ),
            profileFlow = viewModel::profileFlow,
            statsFlow = null,
            zapDetailsForEvent = null,
            repostPubkeysForEvent = null,
            reactionsForEvent = null,
            pinnedEmojis = emptyList(),
            videoScope = null,
            sensitiveMode = sensitiveMode,
            wotLookup = wotLookup,
            feedWotDisplayMode = feedWotDisplayMode,
            onWotSubjectsVisible = viewModel::requestPreviewWotHydration,
            pollActions = null,
            showTimestamps = false,
        )
    }

    // Keep permission guidance outside the list so it cannot change notification indices.
    val needsAmber = inbox?.amber == true && inbox.problem == AMBER_REQUIRED
    Column(Modifier.fillMaxSize().background(Background)) {
        if (needsAmber) {
            Text(
                "Private replies · $AMBER_REQUIRED",
                modifier = Modifier.padding(top = staticTopPadding)
                    .padding(horizontal = Spacing.medium, vertical = Spacing.small),
                color = Text3, style = AppTextStyles.footnote,
            )
        }
        when {
            projecting -> Unit
            timeline.empty -> {
                EmptyState(
                    icon    = Icons.Outlined.Notifications,
                    message = if (scoreFilter?.enabled == true) "No matching notifications" else "No notifications yet",
                    hint = scoreFilter?.takeIf { it.enabled }?.let { "Minimum WoT score ${it.minimum}" } ?: "Interactions will appear here",
                )
            }

            else -> {
                AvatarLazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(top = if (needsAmber) 0.dp else staticTopPadding, bottom = staticBottomPadding),
                ) {
                    withPrivateReplies(
                        timeline, sensitiveMode, feedWotDisplayMode, onNoteClick,
                        notification = true, onProfileClick = onProfileClick,
                    ) { rows ->
                        items(rows, key = { it.key }) { row ->
                            Column {
                                NotificationEventRow(
                                    row = row,
                                    wotLookups = wotLookups,
                                    feedWotDisplayMode = feedWotDisplayMode,
                                    onNoteClick = onNoteClick,
                                    onProfileClick = onProfileClick,
                                )
                                row.previewTargetId()?.let { id ->
                                    NotificationContentPreview(
                                        targetId = id,
                                        preview = previews[id],
                                        loading = id in loadingTargets,
                                        host = host,
                                    )
                                }
                                FeedDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationContentPreview(
    targetId: String,
    preview: NotificationPreview?,
    loading: Boolean,
    host: EventCardHost,
) {
    val modifier = Modifier.padding(bottom = Spacing.medium)
    when (preview) {
        NotificationPreview.Muted -> MutedContentHiddenCard(
            modifier.padding(horizontal = Spacing.medium),
        )
        is NotificationPreview.Ready -> {
            val model = preview.model
            val cardHost = host.withRelayHints(listOf(preview.event.relayUrl))
            val dTag = model.article?.dTag
            if (model.effectiveKind == 30023 && dTag != null) {
                EmbeddedArticleCard(
                    segment = Segment.QuoteAddress(30023, model.pubkey, dTag, cardHost.relayHints),
                    host = cardHost,
                    nestDepth = 1,
                    modifier = modifier,
                )
            } else {
                EmbeddedEventCard(
                    event = preview.event,
                    model = model,
                    author = null,
                    host = cardHost,
                    videoOwnerId = targetId,
                    modifier = modifier,
                )
            }
        }
        else -> Text(
            text = if (loading) "Loading post…" else "Post unavailable · tap to open",
            color = TextSecondary,
            style = AppTextStyles.footnote,
            modifier = modifier
                .fillMaxWidth()
                .clickable { host.actions.onNoteClick(targetId) }
                .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        )
    }
}

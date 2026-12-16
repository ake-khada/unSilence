package com.unsilence.app.ui.thread

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.shared.rememberWotReplyFilter
import com.unsilence.app.ui.shared.WotHiddenReply
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.saveable.rememberSaveable
import com.unsilence.app.ui.shared.ResumedEffect
import com.unsilence.app.ui.shared.collectCardDataAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import com.unsilence.app.data.drafts.Draft
import com.unsilence.app.data.drafts.replyDraftsByParent
import com.unsilence.app.ui.drafts.InlineReplyDrafts
import androidx.compose.foundation.lazy.LazyColumn
import com.unsilence.app.ui.common.AvatarLazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalWindowInfo
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.ShimmerNoteCard
import com.unsilence.app.ui.feed.EventCard
import com.unsilence.app.ui.feed.EventCardActions
import com.unsilence.app.ui.feed.EventCardPresentation
import com.unsilence.app.ui.feed.FullScreenVideoDialog
import com.unsilence.app.ui.feed.NoteActionsViewModel
import com.unsilence.app.ui.feed.engagementId
import com.unsilence.app.ui.feed.eventCardHost
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.EngagementSnapshot
import com.unsilence.app.ui.shared.FeedDivider
import com.unsilence.app.ui.shared.LikelySpamClusterCard
import com.unsilence.app.ui.shared.MutedContentHiddenCard
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.shared.ReplyListItem
import com.unsilence.app.ui.shared.forEvent
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.ui.shared.replyListItems
import com.unsilence.app.ui.shared.rememberVideoPlaybackScope
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.sample

@Composable
fun ThreadScreen(
    onArticleClick: (FeedRow, String?) -> Unit,
    eventId: String,
    relayHints: List<String> = emptyList(),
    openArticleOnLoad: Boolean = false,
    entryId: String,
    onDismiss: () -> Unit,
    onQuote: (String) -> Unit = {},
    onComment: (String) -> Unit = {},
    onAuthorClick: (pubkey: String) -> Unit = {},
    onHashtagClick: (String) -> Unit = {},
    viewModel: ThreadViewModel = hiltViewModel(
        key = "thread-${LocalAppSessionKey.current}-$eventId",
    ),
    actionsViewModel: NoteActionsViewModel = hiltViewModel(
        key = "note-actions-${LocalAppSessionKey.current}",
    ),
    drafts: List<Draft> = emptyList(),
    onResumeDraft: (String, String) -> Unit = { _, _ -> },
    onPrivateReply: (String) -> Unit = {},
) {
    // NavDisplay owns back and the ViewModel store. Covering is not destruction.
    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(viewModel.displayWindowReporter)
    LifecycleResumeEffect(viewModel, eventId, relayHints) {
        viewModel.setScreenActive(true)
        viewModel.loadThread(eventId, relayHints)
        onPauseOrDispose { viewModel.setScreenActive(false) }
    }
    val presentation = remember(viewModel, eventId) { viewModel.presentation(eventId) }
    val state           by presentation.collectCardDataAsState()
    val sensitiveMode   by viewModel.sensitiveContentMode.collectAsStateWithLifecycle()
    val inbox = LocalPrivateInbox.current
    val inboxPage = inbox?.page
    val loaded = viewModel.reader.replies.takeIf { viewModel.reader.thread?.root == state.focusedNote?.id }
    val live = remember(inboxPage, loaded, state.focusedNote?.id, state.replies) {
        val root = state.focusedNote?.takeIf { it.kind == 1 }?.id
        if (root == null || inbox?.owner == null) null else inboxPage?.inThread(root, state.replies, inbox.owner, loaded)
    }
    val privateReplies = live ?: loaded
    val scoreFilter = rememberWotReplyFilter(eventId, viewModel.wotScoreFilter, state.authorScores)
    // The destination is what the reader opened. Its resolved parent can be a different row.
    val hiddenByWot = remember(eventId, scoreFilter) {
        { row: FeedRow -> row.id != eventId && scoreFilter.hides(row) }
    }
    val wotLookup = rememberCardWotLookup(viewModel.wotLookups)
    val feedWotDisplayMode by viewModel.feedWotDisplayMode.collectAsStateWithLifecycle()
    val reactions by actionsViewModel.reactions.collectAsStateWithLifecycle()
    val reposts     by actionsViewModel.reposts.collectAsStateWithLifecycle()
    val zappedIds       by actionsViewModel.zappedEventIds.collectAsStateWithLifecycle()
    val zapLoadingIds   by actionsViewModel.zapLoading.collectAsStateWithLifecycle()
    val optimisticSats  by actionsViewModel.optimisticZapSats.collectAsStateWithLifecycle()
    val zapFlash        by actionsViewModel.zapFlashState.collectAsStateWithLifecycle()
    val isNwcConfigured = actionsViewModel.isNwcConfigured
    val showSnackbar = LocalShowSnackbar.current
    var actionsRow by remember { mutableStateOf<FeedRow?>(null) }

    // ── Emoji reaction picker state ─────────────────────────────────────────
    var emojiReactTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showFullEmojiPicker by remember { mutableStateOf(false) }
    val openEmojiSettings = com.unsilence.app.ui.common.LocalOpenEmojiSettings.current
    val pinnedShortcodes by actionsViewModel.pinnedEmojiShortcodes.collectAsStateWithLifecycle()
    val pinnedEmojis by actionsViewModel.pinnedEmojis.collectAsStateWithLifecycle()
    val pollActions = remember(actionsViewModel) { actionsViewModel.pollActionCallbacks() }
    val cardWidthPx = LocalWindowInfo.current.containerSize.width
    var revealedSpamClusters by rememberSaveable(eventId) { mutableStateOf(emptySet<String>()) }
    val threadItems = remember(state.replies, revealedSpamClusters) {
        replyListItems(state.replies, revealedSpamClusters)
    }
    val replyDrafts = remember(drafts) { drafts.replyDraftsByParent() }
    val listState = rememberThreadListState(eventId, state, threadItems)

    var autoArticleHandled by rememberSaveable(eventId) { mutableStateOf(false) }
    ResumedEffect(openArticleOnLoad, state.focusedNote?.id, state.focusedNote?.let(hiddenByWot)) {
        val focused = state.focusedNote
        if (openArticleOnLoad && !autoArticleHandled && focused?.kind == 30023 && !hiddenByWot(focused)) {
            autoArticleHandled = true
            onArticleClick(focused, state.focusedReplyId)
        }
    }

    // Single engagement snapshot for ALL cards in the thread — same remember
    // keys as the previous per-item snapshots, built once instead of N+1 times.
    val engagement = remember(reactions, reposts, zappedIds, isNwcConfigured, zapLoadingIds, optimisticSats, zapFlash) {
        EngagementSnapshot(
            reactedIds = reactions.confirmed,
            pendingReactionIds = reactions.pending,
            pendingRepostIds = reposts.pending,
            repostedIds     = reposts.confirmed,
            zappedIds       = zappedIds,
            isNwcConfigured = isNwcConfigured,
            zapLoadingIds   = zapLoadingIds,
            optimisticZapSats = optimisticSats,
            zapFlash        = zapFlash,
        )
    }

    // ── Video playback scope ────────────────────────────────────────────────
    val allThreadRows = remember(state.focusedNote, state.replies, hiddenByWot) {
        listOfNotNull(state.focusedNote?.takeUnless(hiddenByWot)) + state.replies
            .filterNot { it.muted || it.spamClusterId != null || hiddenByWot(it.row) }
            .map { it.row }
    }
    // Revealed bodies join the display window; playback selection above is unchanged.
    val displayedRows = remember(state.focusedNote, threadItems, hiddenByWot) {
        (listOfNotNull(state.focusedNote) + com.unsilence.app.ui.shared.displayedReplyRows(threadItems)).filterNot(hiddenByWot)
    }
    val videoScope = rememberVideoPlaybackScope(
        ownerId            = "thread-$entryId",
        holder             = actionsViewModel.sharedPlayerHolder,
        events             = allThreadRows,
        listState          = listState,
        videoModelProvider = actionsViewModel::getVideoRenderModels,
        cachedModelProvider = actionsViewModel::getCachedEventModel,
    )
    val cardHost = remember(
        viewModel,
        actionsViewModel,
        pinnedEmojis,
        videoScope,
        sensitiveMode,
        wotLookup,
        feedWotDisplayMode,
        onComment,
        onAuthorClick,
        onHashtagClick,
        onArticleClick,
        state.focusedReplyId,
        onQuote,
    ) {
        actionsViewModel.eventCardHost(
            actions = EventCardActions(
                onNoteClick = { /* The focused thread already owns this destination. */ },
                onComment = { row, _ -> onComment(row.id) },
                onAuthorClick = onAuthorClick,
                onHashtagClick = onHashtagClick,
                onQuote = onQuote,
                onArticleClick = { onArticleClick(it, state.focusedReplyId) },
                onReactLongPress = { id, pubkey ->
                    emojiReactTarget = id to pubkey
                    showFullEmojiPicker = true
                },
                onLongPress = { actionsRow = it },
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
            pollActions = pollActions,
        )
    }


    val engagementRetryRevision by actionsViewModel.engagementRetryRevision.collectAsStateWithLifecycle()
    @OptIn(FlowPreview::class)
    ResumedEffect(displayedRows, state.focusedNote?.id, cardWidthPx, engagementRetryRevision) {
        if (displayedRows.isEmpty()) { viewModel.displayWindowReporter.clear(); return@ResumedEffect }
        val rowIndexById = displayedRows.withIndex().associate { it.value.id to it.index }
        fun visibleRowsFromLayout(): List<Int> =
            listState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                (item.key as? String)?.let(rowIndexById::get)
            }.distinct()

        fun warmVisibleRows(visibleRows: List<Int>) {
            val first = visibleRows.minOrNull() ?: run { viewModel.displayWindowReporter.clear(); return }
            val last = visibleRows.maxOrNull() ?: first
            actionsViewModel.warmCardWindow(
                displayWindowReporter = viewModel.displayWindowReporter,
                visibleIds = listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet(),
                rows = displayedRows,
                first = first,
                last = last,
                cardWidthPx = cardWidthPx,
                hydrateEngagement = true,
            )
        }

        if (cardWidthPx > 0) {
            val initialRows = visibleRowsFromLayout().ifEmpty {
                listOf(0, displayedRows.lastIndex.coerceAtMost(8))
            }
            warmVisibleRows(initialRows)
        }

        snapshotFlow {
            visibleRowsFromLayout()
        }.sample(100).collect { visibleRows ->
            warmVisibleRows(visibleRows)
        }
    }

    // ── Action failure snackbar ──────────────────────────────────────────────
    LaunchedEffect(Unit) {
        actionsViewModel.actionError.collect { showSnackbar(it) }
    }


    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            // ── Top bar ───────────────────────────────────────────────────────
            Row(
                modifier          = Modifier
                    .fillMaxWidth()
                    .background(Background)
                    .statusBarsPadding()
                    .height(Sizing.topBarHeight)
                    .padding(horizontal = Spacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector        = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint               = TextPrimary,
                    )
                }
                Text(
                    modifier = Modifier.weight(1f),
                    text     = "Thread",
                    color    = TextPrimary,
                    style = AppTextStyles.subheading,
                )
                val focused = state.focusedNote
                if (focused?.kind == 1) {
                    key(focused.id) {
                        ThreadInboxAction(viewModel.reader, privateReplies, viewModel.privateReplies.amber,
                            onHide = { if (live != null) inbox?.hideForVisit() }) { viewModel.loadPrivateReplies(focused.id) }
                    }
                }
            }

            HorizontalDivider(color = com.unsilence.app.ui.theme.DividerColor, thickness = 1.dp)

            // ── Content ───────────────────────────────────────────────────────
            when {
                state.loading -> {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        item { ShimmerNoteCard(showMedia = true) }
                        items(2) { ShimmerNoteCard(showMedia = false) }
                    }
                }

                else -> {
                    AvatarLazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().navigationBarsPadding()) {
                        // Focused (OP) note — plain NoteCard, no border decoration
                        state.focusedNote?.let { note ->
                            item(key = note.id) {
                                if (hiddenByWot(note)) {
                                    WotHiddenReply(note, scoreFilter)
                                } else {
                                    val focusedModel = remember(note.id) {
                                        actionsViewModel.getEventModel(note.id) ?: note.toEventModel()
                                    }
                                    EventCard(
                                        model = focusedModel,
                                        row = note,
                                        role = if (note.kind == 30023) CardRole.Article else CardRole.Thread,
                                        engagement = engagement.forEvent(focusedModel.engagementId),
                                        host = cardHost.withRelayHints(
                                            listOf(note.relayUrl) + note.relaysSeen,
                                        ),
                                        presentation = EventCardPresentation(
                                            focused = state.focusedReplyId == null,
                                        ),
                                    )
                                }
                                FeedDivider()
                                if (!hiddenByWot(note)) {
                                    privateReplies?.Below(note.id, 0, scoreFilter.policy, sensitiveMode,
                                        feedWotDisplayMode, viewModel::privateProfileFlow)
                                }
                                InlineReplyDrafts(replyDrafts[note.id], actionsViewModel.currentPubkey,
                                    viewModel::profileFlow, "root", 1, onResumeDraft)
                            }
                        }

                        if (state.replies.isNotEmpty()) {
                            item {
                                Text(
                                    text     = "${state.replies.size} ${if (state.replies.size == 1) "reply" else "replies"}",
                                    color    = TextSecondary,
                                    style = AppTextStyles.footnote,
                                    modifier = Modifier.padding(
                                        horizontal = Spacing.medium,
                                        vertical   = Spacing.small,
                                    ),
                                )
                            }
                            items(threadItems, key = { it.key }) { threadItem ->
                                val depth = when (threadItem) {
                                    is ReplyListItem.Reply -> threadItem.depthRow.depth
                                    is ReplyListItem.SpamCluster -> threadItem.depth
                                }
                                Box(Modifier.fillMaxWidth().threadReplyIndent(depth)) {
                                    when (threadItem) {
                                        is ReplyListItem.SpamCluster -> LikelySpamClusterCard(
                                            replyCount = threadItem.replyCount,
                                            revealed = threadItem.revealed,
                                            onToggle = {
                                                revealedSpamClusters =
                                                    if (threadItem.clusterId in revealedSpamClusters) {
                                                        revealedSpamClusters - threadItem.clusterId
                                                    } else {
                                                        revealedSpamClusters + threadItem.clusterId
                                                    }
                                            },
                                            modifier = Modifier.padding(
                                                horizontal = AppType.card.side,
                                                vertical = AppType.card.gap,
                                            ),
                                        )

                                        is ReplyListItem.Reply -> {
                                            val depthRow = threadItem.depthRow
                                            val reply = depthRow.row
                                            if (depthRow.muted) {
                                                MutedContentHiddenCard(
                                                    modifier = Modifier.padding(
                                                        horizontal = AppType.card.side,
                                                        vertical = AppType.card.gap,
                                                    ),
                                                )
                                            } else if (hiddenByWot(reply)) {
                                                WotHiddenReply(reply, scoreFilter)
                                            } else {
                                                val replyModel = remember(reply.id) {
                                                    actionsViewModel.getEventModel(reply.id) ?: reply.toEventModel()
                                                }
                                                EventCard(
                                                    model = replyModel,
                                                    row = reply,
                                                    role = CardRole.Reply,
                                                    engagement = engagement.forEvent(replyModel.engagementId),
                                                    host = cardHost.withRelayHints(
                                                        listOf(reply.relayUrl) + reply.relaysSeen,
                                                    ),
                                                    presentation = EventCardPresentation(
                                                        focused = reply.id == state.focusedReplyId,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                                FeedDivider()
                                if (threadItem is ReplyListItem.Reply && !threadItem.depthRow.muted) {
                                    val id = threadItem.depthRow.row.id
                                    if (!hiddenByWot(threadItem.depthRow.row)) {
                                        privateReplies?.Below(id, depth, scoreFilter.policy, sensitiveMode,
                                            feedWotDisplayMode, viewModel::privateProfileFlow)
                                    }
                                    InlineReplyDrafts(replyDrafts[id], actionsViewModel.currentPubkey,
                                        viewModel::profileFlow, id, depth + 1, onResumeDraft)
                                }
                            }
                        }
                    }
                }
            }

        }
    }


    // ── Fullscreen video dialog ────────────────────────────────────────────
    if (videoScope.showFullscreenVideo) {
        FullScreenVideoDialog(
            exoPlayer = videoScope.exoPlayer,
            videoUrl  = videoScope.activeVideoUrl,
            onDismiss = { videoScope.dismissFullscreen() },
        )
    }

    PostActionsHost(
        row = actionsRow,
        onPrivateReply = actionsRow?.takeIf { it.kind == 1 && viewModel.privateReplies.audience(it.id) != null }
            ?.let { row -> { onPrivateReply(row.id) } },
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
        com.unsilence.app.ui.feed.EmojiPickerSheet(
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

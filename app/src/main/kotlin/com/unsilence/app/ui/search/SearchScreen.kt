package com.unsilence.app.ui.search

import com.unsilence.app.ui.theme.AppColors
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.common.AvatarAsyncImage
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.outlined.GppGood
import androidx.compose.material.icons.outlined.SearchOff
import com.unsilence.app.ui.common.EmptyState
import com.unsilence.app.ui.theme.AppType
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.ShimmerNoteCard
import com.unsilence.app.ui.common.ShimmerTrendingDiscovery
import com.unsilence.app.ui.common.tabSwipe
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.ui.common.LocalOpenEmojiSettings
import com.unsilence.app.ui.feed.EventCardActions
import com.unsilence.app.ui.feed.EmojiPickerSheet
import com.unsilence.app.ui.feed.NoteActionsViewModel
import com.unsilence.app.ui.feed.engagementId
import com.unsilence.app.ui.feed.eventCardHost
import com.unsilence.app.ui.feed.EngagementActionState
import com.unsilence.app.ui.shared.EngagementSnapshot
import com.unsilence.app.ui.shared.FeedDivider
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.shared.WotImpersonationBadge
import com.unsilence.app.ui.shared.WotSearchSignal
import com.unsilence.app.ui.shared.eventFeedItems
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.data.relay.ImpersonationRisk
import com.unsilence.app.ui.navigation.DeepLinkTarget
import com.unsilence.app.ui.theme.BorderSubtle
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.BrandSoft
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.sample

private val TAB_LABELS = listOf("All", "People", "Notes", "Tags")
private val WOT_SEARCH_SIGNAL_WIDTH = 48.dp
private const val SEARCH_TAB_SWIPE_THRESHOLD_PX = 120f

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun SearchScreen(
    onArticleClick: (FeedRow) -> Unit,
    staticBottomPadding: Dp = 0.dp,
    onNoteClick: (String) -> Unit = {},
    onComment: (String) -> Unit = {},
    onAuthorClick: (pubkey: String) -> Unit = {},
    onHashtagClick: (String) -> Unit = {},
    onQuote: (String) -> Unit = {},
    controlsVisible: Boolean,
    onShowControls: () -> Unit,
    navigationOwnsBack: Boolean = false,
    initialQuery: String? = null,
    viewModel: SearchViewModel = hiltViewModel(
        key = "search-${LocalAppSessionKey.current}",
    ),
    actionsViewModel: NoteActionsViewModel = hiltViewModel(
        key = "note-actions-${LocalAppSessionKey.current}",
    ),
) {
    val state           by viewModel.uiState.collectAsStateWithLifecycle()
    val sensitiveMode   by viewModel.sensitiveContentMode.collectAsStateWithLifecycle()
    val scoreFilter by viewModel.wotScoreFilter.collectAsStateWithLifecycle()
    val minimum = scoreFilter?.takeIf { it.enabled }?.minimum
    val discovery by viewModel.discovery.collectAsStateWithLifecycle()
    val wotLookupState = viewModel.wotLookups.collectAsStateWithLifecycle()
    val wotLookups by wotLookupState
    val wotLookup = rememberCardWotLookup(wotLookupState)
    val feedWotDisplayMode by viewModel.feedWotDisplayMode.collectAsStateWithLifecycle()
    val reactions by actionsViewModel.reactions.collectAsStateWithLifecycle()
    val reposts     by actionsViewModel.reposts.collectAsStateWithLifecycle()
    val zappedIds       by actionsViewModel.zappedEventIds.collectAsStateWithLifecycle()
    val zapLoadingIds   by actionsViewModel.zapLoading.collectAsStateWithLifecycle()
    val optimisticSats  by actionsViewModel.optimisticZapSats.collectAsStateWithLifecycle()
    val zapFlash        by actionsViewModel.zapFlashState.collectAsStateWithLifecycle()
    val isNwcConfigured = actionsViewModel.isNwcConfigured

    val showSnackbar = LocalShowSnackbar.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var actionsRow by remember { mutableStateOf<FeedRow?>(null) }
    val cardWidthPx = LocalWindowInfo.current.containerSize.width

    // ── Emoji reaction picker state ─────────────────────────────────────────
    var emojiReactTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showFullEmojiPicker by remember { mutableStateOf(false) }
    val openEmojiSettings = LocalOpenEmojiSettings.current
    val pinnedShortcodes by actionsViewModel.pinnedEmojiShortcodes.collectAsStateWithLifecycle()
    val pinnedEmojis by actionsViewModel.pinnedEmojis.collectAsStateWithLifecycle()

    // ── Action failure snackbar ──────────────────────────────────────────────
    LaunchedEffect(Unit) {
        actionsViewModel.actionError.collect { showSnackbar(it) }
    }

    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val keyboardDismissal = remember(keyboardController) { SearchKeyboardDismissal() }
    val imeVisible = WindowInsets.isImeVisible
    SideEffect { keyboardDismissal.updateVisibility(imeVisible) }
    val dismissKeyboardOnScroll = remember(keyboardController, keyboardDismissal, focusManager) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (keyboardDismissal.onScroll(
                        userInput = source == NestedScrollSource.UserInput,
                        verticalMovement = available.y != 0f,
                    )
                ) {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                }
                return Offset.Zero
            }
        }
    }

    // Tapping a result navigates away from search — drop IME focus first so the
    // keyboard doesn't linger over the destination (profile / note / article).
    // clearFocus() (not just hide()) ensures the text field releases focus so the
    // IME stays down instead of popping back.
    val onAuthorClickDismiss: (String) -> Unit = remember(
        keyboardController,
        focusManager,
        onAuthorClick,
    ) {
        { pubkey ->
            keyboardController?.hide()
            focusManager.clearFocus()
            onAuthorClick(pubkey)
        }
    }
    val onNoteClickDismiss: (String) -> Unit = remember(
        keyboardController,
        focusManager,
        onNoteClick,
    ) {
        { id ->
            keyboardController?.hide()
            focusManager.clearFocus()
            onNoteClick(id)
        }
    }
    val onArticleClickDismiss: (FeedRow) -> Unit = remember(keyboardController, focusManager, onArticleClick) {
        { row ->
            keyboardController?.hide()
            focusManager.clearFocus()
            onArticleClick(row)
        }
    }
    val onHashtagClickDismiss: (String) -> Unit = remember(keyboardController, focusManager, onHashtagClick) {
        { tag ->
            keyboardController?.hide()
            focusManager.clearFocus()
            onHashtagClick(tag)
        }
    }
    val onCardReactLongPress: (String, String) -> Unit = remember {
        { id, pubkey ->
            emojiReactTarget = id to pubkey
            showFullEmojiPicker = true
        }
    }
    val onCardLongPress: (FeedRow) -> Unit = remember {
        { row -> actionsRow = row }
    }
    val cardHost = remember(
        onNoteClickDismiss,
        onComment,
        onAuthorClickDismiss,
        onHashtagClickDismiss,
        onArticleClick,
        onQuote,
        actionsViewModel,
        onArticleClickDismiss,
        onCardReactLongPress,
        pinnedEmojis,
        viewModel,
        wotLookup,
        feedWotDisplayMode,
        onCardLongPress,
        sensitiveMode,
    ) {
        actionsViewModel.eventCardHost(
            actions = EventCardActions(
                onNoteClick = onNoteClickDismiss,
                onComment = { _, model -> onComment(model.navigateId) },
                onAuthorClick = onAuthorClickDismiss,
                onHashtagClick = onHashtagClickDismiss,
                onQuote = onQuote,
                onArticleClick = onArticleClickDismiss,
                onReactLongPress = onCardReactLongPress,
                onLongPress = onCardLongPress,
            ),
            profileFlow = viewModel::profileFlow,
            statsFlow = viewModel::statsFlow,
            zapDetailsForEvent = viewModel::zapDetailsForEvent,
            repostPubkeysForEvent = viewModel::repostPubkeysForEvent,
            reactionsForEvent = viewModel::reactionsForEvent,
            pinnedEmojis = pinnedEmojis,
            videoScope = null,
            sensitiveMode = sensitiveMode,
            wotLookup = wotLookup,
            feedWotDisplayMode = feedWotDisplayMode,
            onWotSubjectsVisible = viewModel::requestWotHydration,
            pollActions = actionsViewModel.pollActionCallbacks(),
        )
    }
    val onEntityClickDismiss: (DeepLinkTarget) -> Unit = { target ->
        keyboardController?.hide()
        focusManager.clearFocus()
        viewModel.openEntityTarget(target)
    }
    val activeEventResults = if (selectedTab == 3) state.tagResults else state.noteResults
    val peopleBelowEntity = remember(state.entityTarget, state.peopleResults, state.peopleMinimum, scoreFilter) {
        if (scoreFilter == null || state.peopleMinimum != minimum) emptyList()
        else peopleBelowEntityResult(state.entityTarget, state.peopleResults)
    }

    val entityKey = state.entityTarget?.let { "entity:${entityResultKey(it)}" }
    val allViewport = rememberSearchResultViewport(state.query,
        entityKey ?: peopleBelowEntity.firstOrNull()?.pubkey ?: state.noteResults.firstOrNull()?.id)
    val peopleViewport = rememberSearchResultViewport(state.query,
        entityKey?.takeIf { state.entityTarget is DeepLinkTarget.Profile } ?: peopleBelowEntity.firstOrNull()?.pubkey)
    val notesViewport = rememberSearchResultViewport(state.query,
        entityKey?.takeIf { state.entityTarget is DeepLinkTarget.Note || state.entityTarget is DeepLinkTarget.Address }
            ?: state.noteResults.firstOrNull()?.id)
    val tagsViewport = rememberSearchResultViewport(state.query, state.tagResults.firstOrNull()?.id)
    val activeViewport = when (selectedTab) {
        1 -> peopleViewport
        2 -> notesViewport
        3 -> tagsViewport
        else -> allViewport
    }
    val noteListState = activeViewport.listState
    val discoveryListState = rememberLazyListState()

    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(viewModel.displayWindowReporter)

    val engagementRetryRevision by actionsViewModel.engagementRetryRevision.collectAsStateWithLifecycle()
    @OptIn(FlowPreview::class)
    com.unsilence.app.ui.shared.ResumedEffect(activeEventResults, peopleBelowEntity, state.entityTarget, selectedTab, cardWidthPx, engagementRetryRevision) {
        // People has its own list state: the retained note viewport is not visible.
        if (selectedTab == 1 || activeEventResults.isEmpty()) { viewModel.displayWindowReporter.clear(); return@ResumedEffect }
        fun entityOffset(): Int = when {
            selectedTab == 0 && state.entityTarget != null -> 1
            selectedTab == 2 && state.entityTarget is DeepLinkTarget.Note -> 1
            selectedTab == 2 && state.entityTarget is DeepLinkTarget.Address -> 1
            else -> 0
        }
        fun warmVisibleRange(first: Int, last: Int) {
            val noteOffset = entityOffset() +
                if (selectedTab == 0) peopleBelowEntity.size.coerceAtMost(3) else 0
            val dataFirst = (first - noteOffset).coerceAtLeast(0)
            val dataLast = (last - noteOffset).coerceAtMost(activeEventResults.lastIndex)
            if (dataFirst <= dataLast) {
                actionsViewModel.warmCardWindow(
                    displayWindowReporter = viewModel.displayWindowReporter,
                    visibleIds = noteListState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet(),
                    rows = activeEventResults,
                    first = dataFirst,
                    last = dataLast,
                    cardWidthPx = cardWidthPx,
                    hydrateEngagement = true,
                )
            } else {
                viewModel.displayWindowReporter.clear()
            }
        }

        if (cardWidthPx > 0) {
            val info = noteListState.layoutInfo
            val noteOffset = entityOffset() +
                if (selectedTab == 0) peopleBelowEntity.size.coerceAtMost(3) else 0
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: noteOffset
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: (noteOffset + 8)
            warmVisibleRange(first, last)
        }

        snapshotFlow {
            val info = noteListState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            first to last
        }.sample(100).collect { (first, last) ->
            warmVisibleRange(first, last)
        }
    }

    DisposableEffect(viewModel) { onDispose { viewModel.onScreenLeft() } }
    LifecycleResumeEffect(viewModel) {
        viewModel.setScreenResumed(true)
        onPauseOrDispose { viewModel.setScreenResumed(false) }
    }
    LifecycleResumeEffect(state.hasSearched, viewModel) {
        viewModel.setDiscoveryActive(!state.hasSearched)
        onPauseOrDispose { viewModel.setDiscoveryActive(false) }
    }
    var initialFocusHandled by rememberSaveable { mutableStateOf(false) }
    var initialQueryHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!initialFocusHandled) {
            initialFocusHandled = true
            if (initialQuery == null && state.query.isEmpty()) focusRequester.requestFocus()
        }
    }
    BackHandler(enabled = !navigationOwnsBack && !imeVisible &&
        (state.hasSearched || state.query.isNotEmpty())) {
        focusManager.clearFocus()
        viewModel.search("")
        selectedTab = 0
        onShowControls()
    }
    // Consume initial query from hashtag tap navigation
    LaunchedEffect(initialQuery) {
        if (initialQuery != null && !initialQueryHandled) {
            initialQueryHandled = true
            keyboardController?.hide()
            viewModel.search(initialQuery)
            if (initialQuery.startsWith("#")) selectedTab = 3 // Tags tab
            onShowControls()
        }
    }

    SearchControlsLayout(
        controlsVisible = controlsVisible || imeVisible,
        header = {
            Column {
                // ── Search bar ────────────────────────────────────────────────────────
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.medium, vertical = Spacing.small)
                        .background(Surface1, RoundedCornerShape(Spacing.medium))
                        .border(1.dp, BorderSubtle, RoundedCornerShape(Spacing.medium))
                        .heightIn(min = 48.dp)
                        .padding(start = Spacing.medium, end = if (state.query.isEmpty()) Spacing.medium else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector        = Icons.Filled.Search,
                        contentDescription = null,
                        tint               = Text3,
                        modifier           = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(Spacing.small))
                    BasicTextField(
                        value         = state.query,
                        onValueChange = {
                            onShowControls()
                            viewModel.search(it)
                        },
                        textStyle     = TextStyle(color = TextPrimary, fontSize = AppType.bodySmall),
                        cursorBrush   = SolidColor(Brand),
                        singleLine    = true,
                        modifier      = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(focusRequester)
                            .onFocusChanged { if (it.isFocused) onShowControls() },
                        decorationBox = { inner ->
                            // Box centers the placeholder and the text/cursor on the same
                            // vertical axis \u2014 without it they stack at the top, so the
                            // cursor sits higher than the placeholder text.
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (state.query.isEmpty()) {
                                    Text(
                                        text     = "Search voices, notes, npubs\u2026",
                                        color    = Text3,
                                        style = AppTextStyles.bodySmall,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                    if (minimum != null) {
                        Spacer(Modifier.width(Spacing.small))
                        Icon(Icons.Outlined.GppGood, contentDescription = "People filter, minimum WoT score $minimum",
                            tint = Mint, modifier = Modifier.size(16.dp))
                    }
                    if (state.query.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                viewModel.search("")
                                focusRequester.requestFocus()
                            },
                            modifier = Modifier.size(48.dp),
                            shape = RectangleShape,
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear search",
                                tint = Text3, modifier = Modifier.size(18.dp))
                        }
                    }
                }

                // Includes the debounce window; one loading source for this visit.
                SearchLoadingLine(state.loading)

                // ── Underlined tab row (only visible with active search) ─────────────
                if (state.hasSearched) {
                    val colors = AppColors
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                drawLine(
                                    color       = colors.borderFaint,
                                    start       = Offset(0f, size.height),
                                    end         = Offset(size.width, size.height),
                                    strokeWidth = 1f,
                                )
                            },
                    ) {
                        TAB_LABELS.forEachIndexed { index, label ->
                            val isActive = selectedTab == index
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { selectedTab = index }
                                    .drawBehind {
                                        if (isActive) {
                                            drawLine(
                                                color       = colors.brand,
                                                start       = Offset(0f, size.height),
                                                end         = Offset(size.width, size.height),
                                                strokeWidth = 2.dp.toPx(),
                                            )
                                        }
                                    }
                                    .padding(vertical = Spacing.small),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text       = label,
                                    color      = if (isActive) TextPrimary else Text3,
                                    style = AppTextStyles.footnote,
                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }

            }
        },
    ) { staticTopPadding ->
        // ── Results ───────────────────────────────────────────────────────────
        Box(modifier = Modifier
            .fillMaxSize()
            .tabSwipe(
                key = state.hasSearched,
                enabled = state.hasSearched,
                commitThresholdPx = SEARCH_TAB_SWIPE_THRESHOLD_PX,
                onPrevious = { selectedTab = (selectedTab - 1).coerceAtLeast(0) },
                onNext = { selectedTab = (selectedTab + 1).coerceAtMost(TAB_LABELS.lastIndex) },
            )
            .nestedScroll(dismissKeyboardOnScroll)
            .nestedScroll(activeViewport.scrollConnection)
        ) {
            when {
                !state.hasSearched -> {
                    SearchDiscoveryContent(
                        state = if (scoreFilter != null && discovery.peopleMinimum == minimum) discovery
                            else discovery.copy(users = emptyList(), peopleMinimum = minimum),
                        staticBottomPadding = staticBottomPadding,
                        onRetry = viewModel::retryDiscovery,
                        staticTopPadding = staticTopPadding,
                        listState = discoveryListState,
                        onHashtagClick = onHashtagClickDismiss,
                        onUserClick = onAuthorClickDismiss,
                    )
                }

                state.rejectedSecret -> {
                    EmptyState(
                        icon = Icons.Outlined.SearchOff,
                        message = "Secret keys can't be searched",
                    )
                }

                state.loading && state.entityTarget == null && state.noteResults.isEmpty() &&
                    state.peopleResults.isEmpty() && state.tagResults.isEmpty() -> {
                    if (selectedTab == 1) {
                        // People tab loading
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                color       = Brand,
                                modifier    = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(Spacing.small))
                            Text("Searching relays\u2026", color = TextSecondary, style = AppTextStyles.body)
                        }
                    } else {
                        // Notes/Tags/All tab loading
                        LazyColumn(
                            state = noteListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = staticTopPadding, bottom = staticBottomPadding),
                        ) {
                            items(3) { ShimmerNoteCard(showMedia = it == 0) }
                        }
                    }
                }

                selectedTab == 0 -> {
                    // All tab — mixed results
                    val hasAny = state.entityTarget != null || peopleBelowEntity.isNotEmpty() ||
                        state.noteResults.isNotEmpty()
                    if (!hasAny) {
                        EmptyState(
                            icon    = Icons.Outlined.SearchOff,
                            message = if (minimum != null && !state.query.trimStart().startsWith("#"))
                                "No results for “${state.query}”. People need a WoT score of $minimum or higher."
                            else "No results for “${state.query}”",
                        )
                    } else {
                        val engagement = rememberEngagement(
                            reactions, reposts, zappedIds, isNwcConfigured,
                            zapLoadingIds, optimisticSats, zapFlash,
                        )
                        AvatarLazyColumn(
                            state = noteListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = staticTopPadding, bottom = staticBottomPadding),
                        ) {
                            state.entityTarget?.let { target ->
                                item(key = "entity:${entityResultKey(target)}") {
                                    SearchEntityResultRow(
                                        target = target,
                                        profile = state.entityProfile,
                                        wotLookup = state.entityWot,
                                        scoreFilter = scoreFilter,
                                        onClick = { onEntityClickDismiss(target) },
                                    )
                                    FeedDivider()
                                }
                            }
                            if (peopleBelowEntity.isNotEmpty()) {
                                items(peopleBelowEntity.take(3), key = { it.pubkey }) { user ->
                                    ProfileCard(
                                        user = user,
                                        wotLookup = wotLookups[user.pubkey],
                                        impersonationRisk = state.impersonationRisks[user.pubkey],
                                        onClick = { onAuthorClickDismiss(user.pubkey) },
                                    )
                                    FeedDivider()
                                }
                            }
                            eventFeedItems(
                                events = state.noteResults,
                                engagement = engagement,
                                host = cardHost,
                                role = CardRole.Search,
                            )
                        }
                    }
                }

                selectedTab == 1 -> {
                    // People tab
                    val profileTarget = state.entityTarget as? DeepLinkTarget.Profile
                    if (peopleBelowEntity.isEmpty() && profileTarget == null) {
                        EmptyState(
                            icon    = Icons.Outlined.SearchOff,
                            message = minimum?.let { "No people match your search at WoT $it or higher." }
                                ?: "No results for \u201c${state.query}\u201d",
                        )
                    } else {
                        AvatarLazyColumn(
                            state = peopleViewport.listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = staticTopPadding, bottom = staticBottomPadding),
                        ) {
                            profileTarget?.let { target ->
                                item(key = "entity:${entityResultKey(target)}") {
                                    SearchEntityResultRow(
                                        target = target,
                                        profile = state.entityProfile,
                                        wotLookup = state.entityWot,
                                        scoreFilter = scoreFilter,
                                        onClick = { onEntityClickDismiss(target) },
                                    )
                                    FeedDivider()
                                }
                            }
                            items(peopleBelowEntity, key = { it.pubkey }) { user ->
                                ProfileCard(
                                    user = user,
                                    wotLookup = wotLookups[user.pubkey],
                                    impersonationRisk = state.impersonationRisks[user.pubkey],
                                    onClick = { onAuthorClickDismiss(user.pubkey) },
                                )
                                FeedDivider()
                            }
                        }
                    }
                }

                else -> {
                    // Notes (2) / Tags (3)
                    val results = if (selectedTab == 3) state.tagResults else state.noteResults
                    val noteTarget = state.entityTarget.takeIf {
                        selectedTab == 2 && (it is DeepLinkTarget.Note || it is DeepLinkTarget.Address)
                    }
                    if (results.isEmpty() && noteTarget == null) {
                        EmptyState(
                            icon    = Icons.Outlined.SearchOff,
                            message = "No results for \u201c${state.query}\u201d",
                        )
                    } else {
                        val engagement = rememberEngagement(
                            reactions, reposts, zappedIds, isNwcConfigured,
                            zapLoadingIds, optimisticSats, zapFlash,
                        )
                        AvatarLazyColumn(
                            state = noteListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = staticTopPadding, bottom = staticBottomPadding),
                        ) {
                            noteTarget?.let { target ->
                                item(key = "entity:${entityResultKey(target)}") {
                                    SearchEntityResultRow(
                                        target = target,
                                        profile = null,
                                        wotLookup = null,
                                        scoreFilter = null,
                                        onClick = { onEntityClickDismiss(target) },
                                    )
                                    FeedDivider()
                                }
                            }
                            eventFeedItems(
                                events = results,
                                engagement = engagement,
                                host = cardHost,
                                role = CardRole.Search,
                            )
                        }
                    }
                }
            }
        }
    }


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

// ── Profile card ──────────────────────────────────────────────────────────────

private fun entityResultKey(target: DeepLinkTarget): String = when (target) {
    is DeepLinkTarget.Profile -> "profile:${target.pubkey}"
    is DeepLinkTarget.Note -> "note:${target.eventId}"
    is DeepLinkTarget.Address -> "address:${target.coordinate}"
}

@Composable
private fun SearchEntityResultRow(
    target: DeepLinkTarget,
    profile: UserEntity?,
    wotLookup: WotLookup?,
    scoreFilter: WotScoreFilter?,
    onClick: () -> Unit,
) {
    if (target is DeepLinkTarget.Profile) {
        ProfileCard(
            user = profile?.takeIf { it.pubkey.equals(target.pubkey, ignoreCase = true) }
                ?: UserEntity(pubkey = target.pubkey),
            wotLookup = wotLookup,
            impersonationRisk = null,
            thresholdNotice = scoreFilter?.takeUnless { it.admits(wotLookup) }?.let {
                val score = (wotLookup as? WotLookup.Scored)?.takeUnless { score -> score.cached }
                val reason = score?.let { current -> "WoT score ${current.assertion.rank}" } ?: "No current WoT score"
                "$reason · Your minimum is ${it.minimum}"
            },
            onClick = onClick,
        )
        return
    }

    val identity = when (target) {
        is DeepLinkTarget.Note -> target.eventId
        is DeepLinkTarget.Address -> target.coordinate
        is DeepLinkTarget.Profile -> error("Handled above")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(Sizing.avatar + 8.dp)
                .clip(CircleShape)
                .background(BrandSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                tint = Brand,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(Spacing.small))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Open note",
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                style = AppTextStyles.body,
            )
            Text(
                text = identity,
                color = TextSecondary,
                fontFamily = FontFamily.Monospace,
                style = AppTextStyles.footnote,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = "Open note",
            tint = Text3,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ProfileCard(
    user: UserEntity,
    wotLookup: WotLookup?,
    impersonationRisk: ImpersonationRisk?,
    thresholdNotice: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Avatar
        Box(
            modifier = Modifier
                .size(Sizing.avatar + 8.dp)
                .clip(CircleShape),
        ) {
            IdentIcon(pubkey = user.pubkey, modifier = Modifier.fillMaxSize())
            if (!user.picture.isNullOrBlank()) {
                AvatarAsyncImage(
                    model              = rememberAvatarImageRequest(user.picture, Sizing.avatar + 8.dp, user.pubkey),
                    contentDescription = null,
                    modifier           = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.width(Spacing.small))

        Column(modifier = Modifier.weight(1f)) {
            val displayName = user.displayName?.takeIf { it.isNotBlank() }
                ?: user.name?.takeIf { it.isNotBlank() }
            val title = displayName ?: remember(user.pubkey) { shortNpub(user.pubkey) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text       = title,
                    color      = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    style = AppTextStyles.body,
                    maxLines   = 1,
                    overflow   = TextOverflow.Ellipsis,
                    modifier   = if (impersonationRisk != null) {
                        Modifier.weight(1f, fill = false)
                    } else {
                        Modifier.fillMaxWidth()
                    },
                )
                if (impersonationRisk != null) {
                    Spacer(Modifier.width(Spacing.small))
                    WotImpersonationBadge(
                        risk = impersonationRisk,
                        showLabel = false,
                    )
                }
            }
            if (displayName != null) {
                Text(
                    text     = remember(user.pubkey) { shortNpub(user.pubkey) },
                    color    = TextSecondary,
                    style = AppTextStyles.footnote,
                )
            }
            if (thresholdNotice != null) {
                Text(thresholdNotice, color = TextSecondary, style = AppTextStyles.footnote)
            } else if (!user.about.isNullOrBlank()) {
                Text(
                    text     = user.about,
                    color    = TextSecondary,
                    style = AppTextStyles.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }

        if (thresholdNotice != null) {
            Spacer(Modifier.width(Spacing.small))
            Text("Open profile", color = Brand, style = AppTextStyles.bodySmall)
        } else if (wotLookup is WotLookup.Scored || wotLookup == WotLookup.Absent) {
            Spacer(Modifier.width(Spacing.small))
            Box(
                modifier = Modifier.width(WOT_SEARCH_SIGNAL_WIDTH),
                contentAlignment = Alignment.CenterEnd,
            ) {
                WotSearchSignal(lookup = wotLookup)
            }
        }
    }
}

// ── Helper composables ───────────────────────────────────────────────────────

@Composable
private fun rememberEngagement(
    reactions: EngagementActionState,
    reposts: EngagementActionState,
    zappedIds: Set<String>,
    isNwcConfigured: Boolean,
    zapLoadingIds: Set<String>,
    optimisticSats: Map<String, Long>,
    zapFlash: NoteActionsViewModel.ZapFlashState?,
): EngagementSnapshot = remember(reactions, reposts, zappedIds, isNwcConfigured, zapLoadingIds, optimisticSats, zapFlash) {
    EngagementSnapshot(
        reactedIds = reactions.confirmed,
        pendingReactionIds = reactions.pending,
        pendingRepostIds = reposts.pending,
        repostedIds = reposts.confirmed, zappedIds = zappedIds,
        isNwcConfigured = isNwcConfigured, zapLoadingIds = zapLoadingIds,
        optimisticZapSats = optimisticSats, zapFlash = zapFlash,
    )
}

// ── Trending discovery (empty state) ─────────────────────────────────────────

@Composable
internal fun SearchDiscoveryContent(
    state: SearchDiscoveryState,
    staticBottomPadding: Dp,
    staticTopPadding: Dp = 0.dp,
    listState: LazyListState = rememberLazyListState(),
    onRetry: () -> Unit,
    onHashtagClick: (String) -> Unit,
    onUserClick: (String) -> Unit,
) {
    val emptyPeople = state.peopleMinimum?.takeIf {
        state.users.isEmpty() && state.candidatePubkeys.isNotEmpty()
    }?.let { "No suggested people meet your minimum WoT score of $it." }
    when {
        state.hasContent -> TrendingDiscovery(
            staticTopPadding = staticTopPadding,
            listState = listState,
            staticBottomPadding = staticBottomPadding,
            hashtags = state.hashtags,
            users = state.users,
            wotLookups = state.wotLookups,
            hashtagTitle = if (state.hashtagSource == DiscoverySource.Provider) "TRENDING TOPICS" else "RECENT TOPICS",
            onHashtagClick = onHashtagClick,
            onUserClick = onUserClick,
            missingSection = when {
                state.users.isEmpty() -> emptyPeople ?: discoverySectionMessage("People", state.peopleStatus)
                state.hashtags.isEmpty() -> discoverySectionMessage("Topics", state.hashtagStatus)
                else -> null
            },
            onRetry = onRetry,
            retryEnabled = !state.refreshing,
        )
        state.loading -> Box(Modifier.padding(top = staticTopPadding)
            .semantics { contentDescription = "Loading suggestions" }) {
            ShimmerTrendingDiscovery()
        }
        else -> Box(Modifier.padding(top = staticTopPadding)) {
            DiscoveryRetryMessage(
                message = emptyPeople ?: if (state.unavailable) "Suggestions unavailable" else "No suggestions available yet",
                onRetry = onRetry,
                enabled = !state.refreshing,
            )
        }
    }
}

private fun discoverySectionMessage(section: String, status: DiscoveryStatus): String? = when (status) {
    DiscoveryStatus.Unavailable -> "$section unavailable"
    DiscoveryStatus.Empty -> "No ${section.lowercase()} available yet"
    else -> null
}

@Composable
private fun DiscoveryRetryMessage(message: String, onRetry: () -> Unit, enabled: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(Spacing.large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.small),
    ) {
        Text(text = message, color = Text3, style = AppTextStyles.body)
        androidx.compose.material3.TextButton(onClick = onRetry, enabled = enabled) {
            Text("Retry")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrendingDiscovery(
    staticBottomPadding: Dp,
    staticTopPadding: Dp,
    listState: LazyListState,
    hashtags: List<Pair<String, Int>>,
    users: List<UserEntity>,
    wotLookups: Map<String, WotLookup>,
    hashtagTitle: String,
    onHashtagClick: (String) -> Unit,
    onUserClick: (String) -> Unit,
    missingSection: String?,
    onRetry: () -> Unit,
    retryEnabled: Boolean,
) {
    AvatarLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = staticTopPadding, bottom = Spacing.xl + staticBottomPadding),
    ) {
        if (hashtags.isNotEmpty()) {
            item {
                // Source-aware topics heading, retaining the original typography.
                Row(
                    modifier = Modifier.padding(
                        start = Spacing.medium, end = Spacing.medium,
                        top = Spacing.medium, bottom = Spacing.small,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.small),
                ) {
                    Icon(
                        imageVector = Icons.Filled.ElectricBolt,
                        contentDescription = null,
                        tint = Zap,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text           = hashtagTitle,
                        color          = Text3,
                        style = AppTextStyles.caption,
                        fontWeight     = FontWeight.Medium,
                        fontFamily     = FontFamily.Monospace,
                        letterSpacing  = 1.5.appSp,
                    )
                }
            }
            item {
                FlowRow(
                    modifier = Modifier.padding(horizontal = Spacing.medium),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.micro),
                    verticalArrangement = Arrangement.spacedBy(Spacing.micro),
                ) {
                    hashtags.forEachIndexed { index, (tag, count) ->
                        HashtagPill(
                            tag = tag,
                            count = count,
                            filled = index == 0,
                            onClick = { onHashtagClick(tag) },
                        )
                    }
                }
            }
        }

        if (users.isNotEmpty()) {
            item {
                // Section header: VOICES TO FOLLOW
                Row(
                    modifier = Modifier.padding(
                        start = Spacing.medium, end = Spacing.medium,
                        top = Spacing.large, bottom = Spacing.small,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.small),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Mic,
                        contentDescription = null,
                        tint = Zap,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text           = "VOICES TO FOLLOW",
                        color          = Text3,
                        style = AppTextStyles.caption,
                        fontWeight     = FontWeight.Medium,
                        fontFamily     = FontFamily.Monospace,
                        letterSpacing  = 1.5.appSp,
                    )
                }
            }
            items(users.size) { index ->
                val user = users[index]
                TrendingUserRow(
                    user = user,
                    wotLookup = wotLookups[user.pubkey],
                    onClick = { onUserClick(user.pubkey) },
                )
                if (index < users.lastIndex) {
                    HorizontalDivider(
                        color     = com.unsilence.app.ui.theme.DividerColor,
                        thickness = 1.dp,
                        modifier  = Modifier.padding(horizontal = Spacing.medium),
                    )
                }
            }
        }
        if (missingSection != null) item {
            DiscoveryRetryMessage(missingSection, onRetry, retryEnabled)
        }
    }
}

@Composable
private fun HashtagPill(tag: String, count: Int, filled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .then(
                if (filled) {
                    Modifier.background(BrandSoft, RoundedCornerShape(50))
                } else {
                    Modifier.border(1.dp, BorderSubtle, RoundedCornerShape(50))
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text       = "#$tag",
            color      = if (filled) Brand else TextPrimary,
            style = AppTextStyles.caption,
            fontWeight = if (filled) FontWeight.Medium else FontWeight.Normal,
        )
        if (count > 1) {
            Text(
                text       = formatCount(count.toLong()),
                color      = Text3,
                style = AppTextStyles.caption,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun TrendingUserRow(
    user: UserEntity,
    wotLookup: WotLookup?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(Sizing.avatar)
                .clip(CircleShape),
        ) {
            IdentIcon(pubkey = user.pubkey, modifier = Modifier.fillMaxSize())
            if (!user.picture.isNullOrBlank()) {
                AvatarAsyncImage(
                    model              = rememberAvatarImageRequest(user.picture, Sizing.avatar, user.pubkey),
                    contentDescription = null,
                    modifier           = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.width(Spacing.small))

        Column(modifier = Modifier.weight(1f)) {
            val displayName = user.displayName?.takeIf { it.isNotBlank() }
                ?: user.name?.takeIf { it.isNotBlank() }
            if (displayName != null) {
                Text(
                    text       = displayName,
                    color      = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    style = AppTextStyles.body,
                    maxLines   = 1,
                    overflow   = TextOverflow.Ellipsis,
                )
            }
            // npub + follower count in mono
            val npub = remember(user.pubkey) { shortNpub(user.pubkey) }
            val followerCount = trendingFollowerCountLabel(user.followerCount, wotLookup)
            val meta = buildString {
                append(npub)
                if (followerCount != null) {
                    append(" \u00B7 ")
                    append(followerCount)
                    append(" followers")
                }
            }
            Text(
                text       = meta,
                color      = Text3,
                style = AppTextStyles.caption,
                fontFamily = FontFamily.Monospace,
                maxLines   = 1,
                overflow   = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatCount(count: Long): String = when {
    count >= 1_000_000 -> "${count / 1_000_000}.${(count % 1_000_000) / 100_000}M"
    count >= 1_000     -> "${count / 1_000}.${(count % 1_000) / 100}k"
    else               -> count.toString()
}

private fun shortNpub(pubkeyHex: String): String {
    val npub = runCatching { pubkeyHex.hexToByteArray().toNpub() }.getOrNull()
    val value = npub ?: pubkeyHex
    return if (value.length > 18) "${value.take(10)}\u2026${value.takeLast(6)}" else value
}

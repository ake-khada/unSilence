package com.unsilence.app.ui.profile

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.unsilence.app.ui.shared.ResumedEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.common.AvatarAsyncImage
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.repository.MuteResult
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import com.unsilence.app.ui.common.rememberSizedImageRequest
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.relay.formatFollowerCount
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.shared.shareNostrLink
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.ShimmerNoteCard
import com.unsilence.app.ui.common.tabSwipe
import com.unsilence.app.ui.feed.FullScreenVideoDialog
import com.unsilence.app.ui.feed.NoteActionsViewModel
import com.unsilence.app.ui.feed.ReportTypeSheet
import com.unsilence.app.ui.feed.engagementId
import com.unsilence.app.ui.shared.EngagementSnapshot
import com.unsilence.app.ui.feed.EventCardActions
import com.unsilence.app.ui.feed.eventCardHost
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.NostrAddressDisplay
import com.unsilence.app.ui.shared.SelfDeclaredNostrAddressText
import com.unsilence.app.ui.shared.selfDeclaredNostrAddressPresentation
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.shared.eventFeedItems
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.ui.shared.rememberVideoPlaybackScope
import com.unsilence.app.ui.shared.threadParentVideoSourceCandidateIds
import com.unsilence.app.ui.shared.WotBreakdownProvenance
import com.unsilence.app.ui.shared.WotImpersonationBadge
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.shared.WotInlineLabel
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.Chat
import com.unsilence.app.ui.common.EmptyState
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

private val BANNER_HEIGHT       = 200.dp   // φ³ region — taller for visual impact
private val PROFILE_AVATAR_SIZE = 85.dp
private val PROFILE_IMPERSONATION_INLINE_SLOT_WIDTH = 116.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserProfileScreen(
    onArticleClick: (FeedRow) -> Unit,
    pubkey: String,
    entryId: String,
    onDismiss: () -> Unit,
    onNoteClick: (String) -> Unit = {},
    onComment: (String) -> Unit = {},
    onAuthorClick: (pubkey: String) -> Unit = {},
    onQuote: (String) -> Unit = {},
    onConnectionsClick: (ConnectionsTab) -> Unit = {},
    onRelaysClick: () -> Unit = {},
    onHashtagClick: (String) -> Unit = {},
    viewModel: UserProfileViewModel = hiltViewModel(
        key = "user-profile-${LocalAppSessionKey.current}-$pubkey",
    ),
    actionsViewModel: NoteActionsViewModel = hiltViewModel(
        key = "note-actions-${LocalAppSessionKey.current}",
    ),
) {
    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(viewModel.displayWindowReporter)
    LifecycleResumeEffect(viewModel, pubkey) {
        viewModel.loadProfile(pubkey)
        viewModel.setScreenActive(true)
        onPauseOrDispose { viewModel.setScreenActive(false) }
    }

    val pubkeyHex       by viewModel.pubkeyHex.collectAsStateWithLifecycle()
    val nip05Verifier = LocalNip05VerificationController.current
    LaunchedEffect(nip05Verifier, pubkeyHex) {
        pubkeyHex?.let(nip05Verifier::markProfileOpened)
    }
    val user            by viewModel.userFlow.collectAsStateWithLifecycle(initialValue = null)
    val posts           by viewModel.tabPostsFlow.collectProfilePostsAsState()
    val sensitiveMode   by viewModel.sensitiveContentMode.collectAsStateWithLifecycle()
    val selectedTab     by viewModel.selectedTab.collectAsStateWithLifecycle()
    val isLoadingPosts  by viewModel.isLoadingPosts.collectAsStateWithLifecycle()
    val reactions by actionsViewModel.reactions.collectAsStateWithLifecycle()
    val reposts     by actionsViewModel.reposts.collectAsStateWithLifecycle()
    val zappedIds       by actionsViewModel.zappedEventIds.collectAsStateWithLifecycle()
    val zapLoadingIds   by actionsViewModel.zapLoading.collectAsStateWithLifecycle()
    val optimisticSats  by actionsViewModel.optimisticZapSats.collectAsStateWithLifecycle()
    val zapFlash        by actionsViewModel.zapFlashState.collectAsStateWithLifecycle()
    val isNwcConfigured = actionsViewModel.isNwcConfigured
    val context = LocalContext.current
    val clipboard        = LocalClipboardManager.current
    val showSnackbar     = LocalShowSnackbar.current
    val followState    by viewModel.followState.collectAsStateWithLifecycle()
    val followLoading  by viewModel.followLoading.collectAsStateWithLifecycle()
    val followerCount  by viewModel.followerCount.collectAsStateWithLifecycle()
    val relayCount     by viewModel.relayCount.collectAsStateWithLifecycle()
    val isMuted        by viewModel.isMuted.collectAsStateWithLifecycle()
    val isOwnProfile   by viewModel.isOwnProfile.collectAsStateWithLifecycle()
    val wotLookup = rememberCardWotLookup(viewModel.wotLookups)
    val profileWotLookup by viewModel.profileWotLookup.collectAsStateWithLifecycle()
    val impersonationRisk by viewModel.impersonationRisk.collectAsStateWithLifecycle()
    val wotProvenance  by viewModel.wotProvenance.collectAsStateWithLifecycle()
    val feedWotDisplayMode by viewModel.feedWotDisplayMode.collectAsStateWithLifecycle()

    val listState = rememberLazyListState()
    val cardWidthPx = LocalWindowInfo.current.containerSize.width
    var actionsRow by remember { mutableStateOf<FeedRow?>(null) }
    var showProfileActions by remember(pubkey) { mutableStateOf(false) }
    var showReportSheet by remember { mutableStateOf(false) }
    var showWotBreakdown by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // ── Emoji reaction picker state ─────────────────────────────────────────
    var emojiReactTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showFullEmojiPicker by remember { mutableStateOf(false) }
    val openEmojiSettings = com.unsilence.app.ui.common.LocalOpenEmojiSettings.current
    val pinnedShortcodes by actionsViewModel.pinnedEmojiShortcodes.collectAsStateWithLifecycle()

    // ── Action failure snackbar ──────────────────────────────────────────────
    ResumedEffect(Unit) {
        actionsViewModel.actionError.collect { showSnackbar(it) }
    }
    ResumedEffect(Unit) {
        viewModel.followFeedback.collect { showSnackbar(it) }
    }

    // Intercept avatar tap: same pubkey → scroll to top, different → navigate
    val interceptedAuthorClick: (String) -> Unit = remember(pubkey, scope, listState, onAuthorClick) {
        { tappedPubkey ->
            if (tappedPubkey == pubkey) {
                scope.launch { listState.animateScrollToItem(0) }
            } else {
                onAuthorClick(tappedPubkey)
            }
        }
    }
    val showThreadParents = selectedTab == ProfileTab.REPLIES

    // ── Shared video playback — replaces ~80 lines of duplicated state ────────
    val videoScope = rememberVideoPlaybackScope(
        ownerId = "userprofile-$entryId",
        holder = actionsViewModel.sharedPlayerHolder,
        events = posts,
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
    val pinnedEmojis by actionsViewModel.pinnedEmojis.collectAsStateWithLifecycle()
    val cardHost = remember(
        viewModel,
        actionsViewModel,
        pubkey,
        pinnedEmojis,
        wotLookup,
        feedWotDisplayMode,
        videoScope,
        sensitiveMode,
        onNoteClick,
        onComment,
        interceptedAuthorClick,
        onHashtagClick,
        onArticleClick,
        onQuote,
    ) {
        actionsViewModel.eventCardHost(
            actions = EventCardActions(
                onNoteClick = onNoteClick,
                onComment = { _, model -> onComment(model.navigateId) },
                onAuthorClick = interceptedAuthorClick,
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
            pollActions = actionsViewModel.pollActionCallbacks(),
            onWotSubjectsVisible = viewModel::requestWotHydration,
        )
    }

    // Trigger loadMore() when scrolled near bottom
    val shouldLoadMore = remember {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val totalItems = listState.layoutInfo.totalItemsCount
            totalItems > 0 && lastVisible >= totalItems / 2
        }
    }

    ResumedEffect(Unit) {
        snapshotFlow {
            if (shouldLoadMore.value) posts.lastOrNull()?.createdAt else null
        }
            .distinctUntilChanged()
            .collect { oldestVisiblePageCursor ->
                if (oldestVisiblePageCursor != null) {
                    viewModel.loadMore()
                }
            }
    }

    // Viewport tracking for zone-aware hydration
    @OptIn(FlowPreview::class)
    ResumedEffect(Unit) {
        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            Triple(first, last, listState.isScrollInProgress)
        }.sample(100).collect { (first, last, isScrolling) ->
            viewModel.onViewportChanged(first, last, isScrolling)
        }
    }


    val engagementRetryRevision by actionsViewModel.engagementRetryRevision.collectAsStateWithLifecycle()
    @OptIn(FlowPreview::class)
    ResumedEffect(posts, cardWidthPx, engagementRetryRevision) {
        if (posts.isEmpty()) viewModel.displayWindowReporter.clear()
        val eventOffset = 3
        fun warmVisibleRange(first: Int, last: Int) {
            val dataFirst = (first - eventOffset).coerceAtLeast(0)
            val dataLast = (last - eventOffset).coerceAtMost(posts.lastIndex)
            if (dataFirst <= dataLast) {
                actionsViewModel.warmCardWindow(
                    displayWindowReporter = viewModel.displayWindowReporter,
                    visibleIds = listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet(),
                    rows = posts,
                    first = dataFirst,
                    last = dataLast,
                    cardWidthPx = cardWidthPx,
                    hydrateEngagement = true,
                )
            } else {
                viewModel.displayWindowReporter.clear()
            }
        }

        if (posts.isNotEmpty() && cardWidthPx > 0) {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: eventOffset
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: (eventOffset + 8)
            warmVisibleRange(first, last)
        }

        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            first to last
        }.sample(100).collect { (first, last) ->
            warmVisibleRange(first, last)
        }
    }

    val displayName = user?.displayName?.takeIf { it.isNotBlank() }
        ?: user?.name?.takeIf { it.isNotBlank() }
        ?: pubkeyHex?.let { "${it.take(6)}…${it.takeLast(4)}" }

    val npub = remember(pubkey, pubkeyHex) {
        if (pubkeyHex == pubkey && pubkey.length == 64) viewModel.npub else null
    }
    val copyUserId: (String) -> Unit = { id ->
        clipboard.setText(AnnotatedString(id))
        showSnackbar("Copied npub")
    }
    val scoredWotInline = profileWotLookup as? WotLookup.Scored

    val tabs = ProfileTab.entries

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        // ── Scrollable content ────────────────────────────────────────────────
        AvatarLazyColumn(
            state               = listState,
            modifier            = Modifier
                .fillMaxSize()
                .tabSwipe(
                    key = selectedTab,
                    onPrevious = { tabs.getOrNull(tabs.indexOf(selectedTab) - 1)?.let { viewModel.selectedTab.value = it } },
                    onNext = { tabs.getOrNull(tabs.indexOf(selectedTab) + 1)?.let { viewModel.selectedTab.value = it } },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Space for top bar (statusBar + topBarHeight)
            item { Spacer(Modifier.statusBarsPadding().height(Sizing.topBarHeight + 8.dp)) }

            // ── Profile header ────────────────────────────────────────────────
            item {
                ProfileHeaderStack(Modifier.fillMaxWidth().padding(bottom = Spacing.small)) {
                    // Banner + avatar overlap
                    Box(
                        modifier         = Modifier
                            .fillMaxWidth()
                            .height(BANNER_HEIGHT + PROFILE_AVATAR_SIZE / 2),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(BANNER_HEIGHT)
                                .align(Alignment.TopStart),
                        ) {
                            val bannerUrl = user?.banner
                            if (!bannerUrl.isNullOrBlank()) {
                                val bannerDensity = LocalDensity.current
                                val bannerWidthPx = LocalWindowInfo.current.containerSize.width.coerceAtLeast(1)
                                val bannerHeightPx = with(bannerDensity) { 200.dp.roundToPx() }
                                ProfileBannerImage(
                                    model = rememberSizedImageRequest(bannerUrl, bannerWidthPx, bannerHeightPx),
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Surface1),
                                )
                            }
                        }

                        val avatarBorderColor = if (user?.banner.isNullOrBlank())
                            TextPrimary.copy(alpha = 0.2f) else Background
                        Box(
                            modifier = Modifier
                                .size(PROFILE_AVATAR_SIZE)
                                .clip(CircleShape)
                                .border(1.dp, avatarBorderColor, CircleShape),
                        ) {
                            if (pubkeyHex != null) {
                                IdentIcon(pubkey = pubkeyHex!!, modifier = Modifier.fillMaxSize())
                            }
                            if (!user?.picture.isNullOrBlank()) {
                                AvatarAsyncImage(
                                    model              = rememberAvatarImageRequest(user?.picture, 85.dp, pubkey),
                                    contentDescription = null,
                                    contentScale       = ContentScale.Crop,
                                    modifier           = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }

                    if (displayName != null) {
                        val risk = impersonationRisk
                        if (risk != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.medium),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Spacer(Modifier.width(PROFILE_IMPERSONATION_INLINE_SLOT_WIDTH))
                                ProfileDisplayName(
                                    name = displayName,
                                    isFollowing = !isOwnProfile && followState.isFollowing == true,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier.width(PROFILE_IMPERSONATION_INLINE_SLOT_WIDTH),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    WotImpersonationBadge(risk = risk)
                                }
                            }
                        } else {
                            ProfileDisplayName(
                                name = displayName,
                                isFollowing = !isOwnProfile && followState.isFollowing == true,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.medium),
                            )
                        }
                    }

                    // npub — tappable row with copy icon
                    if (npub != null) {
                        Row(
                            modifier = Modifier
                                .clickable { copyUserId(npub) }
                                .padding(horizontal = Spacing.medium),
                            verticalAlignment     = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text     = "${npub.take(6)}…${npub.takeLast(4)}",
                                color    = TextSecondary,
                                fontSize = 10.5.appSp,
                                fontFamily = FontFamily.Monospace,
                            )
                            if (scoredWotInline != null) {
                                Text(
                                    text = " · ",
                                    color = Text3,
                                    fontSize = 10.5.appSp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                )
                                WotInlineLabel(
                                    assertion = scoredWotInline.assertion,
                                    onClick = { showWotBreakdown = true },
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector        = Icons.Outlined.ContentCopy,
                                contentDescription = "Copy npub",
                                tint               = TextSecondary,
                                modifier           = Modifier.size(14.dp),
                            )
                        }

                    }

                    val nostrAddress = remember(user?.nip05) {
                        selfDeclaredNostrAddressPresentation(user?.nip05, NostrAddressDisplay.FULL)
                    }
                    if (nostrAddress != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SelfDeclaredNostrAddressText(
                                pubkey = pubkeyHex.orEmpty(),
                                presentation = nostrAddress,
                                fontSize = AppType.bodySmall,
                            )
                        }
                    }

                    ProfileLightningAddress(user?.lud16)

                    val about = user?.about?.takeIf { it.isNotBlank() }
                    if (about != null) {
                        ProfileBio(
                            content = about,
                            lookupProfile = actionsViewModel::lookupProfile,
                            onAuthorClick = interceptedAuthorClick,
                            onHashtagClick = onHashtagClick,
                        )
                    }

                    // Following / Followers / Relays identity facts

                    Row(
                        modifier              = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.medium),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        StatLabel(
                            label = "Following",
                            value = followState.followingCount?.toString() ?: "—",
                            onClick = { onConnectionsClick(ConnectionsTab.Following) },
                        )
                        Spacer(Modifier.size(Spacing.large))
                        StatLabel(
                            label = "Followers",
                            value = formatFollowerCount(followerCount),
                            onClick = { onConnectionsClick(ConnectionsTab.Followers) },
                        )
                        Spacer(Modifier.size(Spacing.large))
                        StatLabel(
                            label = "Relays",
                            value = relayCount?.toString(),
                            onClick = onRelaysClick,
                        )
                    }
                    ProfileSocialContext(
                        verifiedFollowers = (profileWotLookup as? WotLookup.Scored)?.assertion?.verifiedFollowers,
                        relationship = followState.relationship.takeUnless { isOwnProfile },
                    )

                }
            }

            // ── Profile tabs ──────────────────────────────────────────────────
            item {
                ProfileTabRow(
                    selectedTab   = selectedTab,
                    onTabSelected = { viewModel.selectedTab.value = it },
                )
            }

            // ── Post list ─────────────────────────────────────────────────────
            if (posts.isEmpty() && isLoadingPosts) {
                items(3) { ShimmerNoteCard(showMedia = it == 0) }
            } else if (posts.isEmpty()) {
                item {
                    EmptyState(
                        icon    = when (selectedTab) {
                            ProfileTab.NOTES    -> Icons.Outlined.Chat
                            ProfileTab.REPLIES  -> Icons.AutoMirrored.Outlined.Reply
                            ProfileTab.LONGFORM -> Icons.Outlined.Article
                        },
                        message = when (selectedTab) {
                            ProfileTab.NOTES    -> "No notes yet"
                            ProfileTab.REPLIES  -> "No replies yet"
                            ProfileTab.LONGFORM -> "No articles yet"
                        },
                        modifier = Modifier.height(200.dp),
                    )
                }
            } else {
                eventFeedItems(
                    events = posts,
                    engagement = engagement,
                    host = cardHost,
                    role = CardRole.Profile,
                    showThreadParents = showThreadParents,
                )
            }

            item { Spacer(Modifier.height(Spacing.xl)) }
        }

        // ── Top bar overlay ───────────────────────────────────────────────────
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(Background)
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Sizing.topBarHeight)
                    .padding(horizontal = Spacing.medium),
                verticalAlignment     = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text       = "Profile",
                    color      = TextPrimary,
                    style = AppTextStyles.subheading,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!isOwnProfile) {
                    Box {
                        IconButton(onClick = { showProfileActions = true }) {
                            Icon(
                                imageVector        = Icons.Filled.MoreVert,
                                contentDescription = "Profile actions",
                                tint               = TextPrimary,
                                modifier           = Modifier.size(22.dp),
                            )
                        }
                        ProfileActionsMenu(
                            subject = pubkeyHex,
                            state = followState,
                            loading = followLoading,
                            expanded = showProfileActions,
                            onDismissRequest = { showProfileActions = false },
                            onSetFollowing = viewModel::setFollowing,
                        ) {
                            if (npub != null) {
                                DropdownMenuItem(
                                    text = { Text("Copy user ID", style = AppTextStyles.body, color = TextPrimary) },
                                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, null, Modifier.size(20.dp), tint = TextSecondary) },
                                    onClick = {
                                        showProfileActions = false
                                        copyUserId(npub)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Share profile", style = AppTextStyles.body, color = TextPrimary) },
                                    leadingIcon = { Icon(Icons.Outlined.Share, null, Modifier.size(20.dp), tint = TextSecondary) },
                                    onClick = {
                                        showProfileActions = false
                                        shareNostrLink(context, npub)
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text     = if (isMuted) "Unmute user" else "Mute user",
                                        color    = TextPrimary,
                                        style = AppTextStyles.body,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector        = Icons.AutoMirrored.Filled.VolumeOff,
                                        contentDescription = null,
                                        tint               = Zap,
                                        modifier           = Modifier.size(20.dp),
                                    )
                                },
                                onClick = {
                                    showProfileActions = false
                                    val wasMuted = isMuted
                                    scope.launch {
                                        when (if (wasMuted) viewModel.unmuteUser() else viewModel.muteUser()) {
                                            MuteResult.Queued ->
                                                showSnackbar(if (wasMuted) "Unmuted" else "Muted")
                                            MuteResult.PendingSync ->
                                                showSnackbar(
                                                    if (wasMuted) {
                                                        "Unmuted locally — will sync when the mute list is ready"
                                                    } else {
                                                        "Muted locally — will sync when the mute list is ready"
                                                    },
                                                )
                                            MuteResult.Unavailable ->
                                                showSnackbar("Mute action unavailable — try again")
                                            null -> showSnackbar("Action unavailable")
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text     = "Report profile",
                                        color    = TextPrimary,
                                        style = AppTextStyles.body,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector        = Icons.Filled.Flag,
                                        contentDescription = null,
                                        tint               = Zap,
                                        modifier           = Modifier.size(20.dp),
                                    )
                                },
                                onClick = {
                                    showProfileActions = false
                                    showReportSheet = true
                                },
                            )
                        }
                    }
                }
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

    if (showReportSheet) {
        ReportTypeSheet(
            onDismiss = { showReportSheet = false },
            onTypeSelected = { type ->
                viewModel.reportProfile(type)
                showSnackbar("Profile report queued")
            },
        )
    }

    val scoredWot = profileWotLookup as? WotLookup.Scored
    if (showWotBreakdown && scoredWot != null) {
        ModalBottomSheet(onDismissRequest = { showWotBreakdown = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.medium)
                    .padding(bottom = Spacing.xl),
            ) {
                Text(
                    text = "Web of trust",
                    color = TextPrimary,
                    style = AppTextStyles.subheading,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(Spacing.medium))
                ScoredStanding(scoredWot.assertion)
                Spacer(Modifier.height(Spacing.medium))
                WotBreakdownProvenance(
                    text = "Via ${wotProvenance.providerName} grapevine · ${profileWotConfirmation(scoredWot, LocalMinuteClock.current.value)}",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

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

internal fun profileWotConfirmation(score: WotLookup.Scored, now: Long): String {
    val age = (now - score.assertion.confirmedAt).coerceAtLeast(0L)
    return if (score.cached) "Cached · last confirmed ${age / 3_600_000L}h ago"
    else profileWotSyncedAgo(score.assertion.confirmedAt, now)
}

internal fun profileWotSyncedAgo(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    if (timestamp <= 0L) return "never synced"
    val ageMs = (now - timestamp).coerceAtLeast(0L)
    val minutes = ageMs / 60_000L
    val hours = ageMs / 3_600_000L
    val days = ageMs / 86_400_000L
    return when {
        minutes < 1L -> "synced just now"
        hours < 1L -> "synced ${minutes}m ago"
        days < 1L -> "synced ${hours}h ago"
        else -> "synced ${days}d ago"
    }
}

@Composable
private fun StatLabel(label: String, value: String?, onClick: (() -> Unit)? = null) {
    Row(
        modifier = (if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        value?.let {
            Text(
                text       = it,
                color      = TextPrimary,
                style = AppTextStyles.bodySmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.size(4.dp))
        }
        Text(
            text     = label,
            color    = TextSecondary,
            style = AppTextStyles.bodySmall,
        )
    }
}

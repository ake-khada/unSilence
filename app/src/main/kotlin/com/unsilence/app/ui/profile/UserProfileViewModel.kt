package com.unsilence.app.ui.profile

import com.unsilence.app.ui.shared.CardDataFlow

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.memory.EventStats
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.ReactionInfo
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.ZapDetail
import com.unsilence.app.data.model.ReportType
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.FollowerCount
import com.unsilence.app.data.relay.ImpersonationRisk
import com.unsilence.app.data.relay.ProtectedProfile
import com.unsilence.app.data.relay.detectImpersonationRisk
import com.unsilence.app.data.relay.isProtectedWotLookup
import com.unsilence.app.data.relay.protectedProfileFor
import com.unsilence.app.data.relay.NostrFilter
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.SubRequest
import com.unsilence.app.data.relay.TimelineMerge
import com.unsilence.app.data.relay.TimelineService
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.reconciledFollowerCount
import com.unsilence.app.data.relay.wotLookupSnapshot
import com.unsilence.app.data.relay.wotSubjectsForFeedRows
import com.unsilence.app.data.relay.wotVerifiedFollowers
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.data.repository.FollowBatchPublisher
import com.unsilence.app.data.repository.FollowPublishResult
import com.unsilence.app.data.repository.MuteListRepository
import com.unsilence.app.data.repository.MuteResult
import com.unsilence.app.data.repository.ReportRepository
import com.unsilence.app.ui.feed.FeedContentFilter
import com.unsilence.app.ui.shared.TimelineCardData
import com.unsilence.app.ui.shared.collectLatestWhileActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ProfileWotProvenance(
    val providerName: String,
    val relayHint: String,
    val lastFetchAt: Long,
)

@HiltViewModel
class UserProfileViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val userRepository: UserRepository,
    private val memoryEventStore: MemoryEventStore,
    private val relayPool: RelayPool,
    private val keyManager: KeyManager,
    private val followBatchPublisher: FollowBatchPublisher,
    private val relayPreferencesStore: com.unsilence.app.data.relay.RelayPreferencesStore,
    private val timelineService: TimelineService,
    private val profilePipeline: com.unsilence.app.data.relay.ProfilePipeline,
    private val wotHydrationCoalescer: WotHydrationCoalescer,
    private val timelineCardData: TimelineCardData,
    private val muteListRepository: MuteListRepository,
    private val reportRepository: ReportRepository,
) : ViewModel() {
    internal val displayWindowReporter = com.unsilence.app.ui.shared.DisplayWindowReporter(memoryEventStore)
        .also { addCloseable(it) }


    private val _pubkeyHex = MutableStateFlow<String?>(null)
    val pubkeyHex: StateFlow<String?> = _pubkeyHex.asStateFlow()
    private val myPubkey: String? = keyManager.getPublicKeyHex()

    val npub: String?
        get() = _pubkeyHex.value?.let { hex ->
            runCatching { hex.hexToByteArray().toNpub() }.getOrNull()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    val userFlow: Flow<UserEntity?> = _pubkeyHex
        .filterNotNull()
        .flatMapLatest { memoryEventStore.userEntityFlow(it) }

    // ── Timeline state (mirrors FeedViewModel pattern) ───────────────────────

    private val _events = MutableStateFlow<List<NostrEvent>>(emptyList())
    private val _isLoading = MutableStateFlow(false)
    private val _isAtTop = MutableStateFlow(true)
    private val _contentFilter = MutableStateFlow(FeedContentFilter.NOTES_ONLY)
    private var currentHandle: TimelineService.TimelineHandle? = null
    private val screenActive = MutableStateFlow(false)
    @Volatile private var subscriptionGeneration = 0L

    fun setScreenActive(active: Boolean) {
        if (screenActive.value == active) return
        screenActive.value = active
        if (active) {
            memoryEventStore.viewedPubkey = _pubkeyHex.value
            wotHydrationCoalescer.requestHydration(_wotSubjects.value)
        } else {
            subscriptionGeneration++
            currentHandle?.close()
            currentHandle = null
            if (memoryEventStore.viewedPubkey == _pubkeyHex.value) {
                memoryEventStore.viewedPubkey = null
            }
        }
    }
    private val _wotSubjects = MutableStateFlow<Set<String>>(emptySet())

    val isLoadingPosts: StateFlow<Boolean> = _isLoading.asStateFlow()

    @OptIn(FlowPreview::class)
    val tabPostsFlow: StateFlow<List<FeedRow>> =
        combine(
            _events,
            _contentFilter,
            userFlow,
            memoryEventStore.feedSignalFlow,
            memoryEventStore.ownMuteListFlow(),
        ) { events, cf, profile, _, muteList ->
            if (events.isEmpty()) return@combine emptyList()
            val displayed = events.asSequence()
                .filterNot { memoryEventStore.isDeleted(it) }
                .filter {
                    isVisibleProfileTimelineEvent(
                        event = it,
                        filter = cf,
                        muteList = muteList,
                        eventProvider = memoryEventStore::getNostrEvent,
                    )
                }
                .take(FEED_DISPLAY_CAP)
                .toList()
            if (displayed.isEmpty()) return@combine emptyList()
            val ids = displayed.map { it.id }.toSet()
            val rowsById = memoryEventStore.feedRowsByIds(ids).associateBy { it.id }
            displayed.map { evt ->
                (rowsById[evt.id] ?: memoryEventStore.synthesizeFeedRow(evt))
                    .withProfileAuthorSnapshot(profile)
            }
        }
            .sample(FEED_SAMPLE_MS)
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** NIP-36 sensitive-content display mode (shared with feed). */
    val sensitiveContentMode: StateFlow<com.unsilence.app.data.memory.SensitiveContentMode> =
        relayPreferencesStore.sensitiveContentMode

    val wotLookups: StateFlow<Map<String, WotLookup>> =
        combine(_wotSubjects, memoryEventStore.wotSignalFlow) { subjects, _ ->
            wotLookupSnapshot(subjects, memoryEventStore::displayWotFor)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val profileWotLookup: StateFlow<WotLookup> =
        combine(_pubkeyHex, memoryEventStore.wotSignalFlow) { target, _ ->
            target?.let { memoryEventStore.displayWotFor(it) } ?: WotLookup.Pending
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WotLookup.Pending)

    val impersonationRisk: StateFlow<ImpersonationRisk?> =
        combine(
            userFlow,
            profileWotLookup,
            memoryEventStore.wotSignalFlow,
            memoryEventStore.profileSignalFlow,
        ) { user, lookup, _, _ ->
            user?.let {
                detectImpersonationRisk(
                    candidate = it,
                    lookup = lookup,
                    protectedProfiles = buildProtectedProfiles(),
                )
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val wotProvenance: StateFlow<ProfileWotProvenance> =
        combine(
            memoryEventStore.wotSignalFlow,
            memoryEventStore.profileSignalFlow,
            relayPreferencesStore.lastWotFetchAtFlow(),
        ) { _, _, lastFetchAt ->
            val provider = memoryEventStore.activeWotProvider()
            val profile = memoryEventStore.getUserEntity(provider.providerPubkey)
            ProfileWotProvenance(
                providerName = profile?.displayName?.takeIf { it.isNotBlank() }
                    ?: profile?.name?.takeIf { it.isNotBlank() }
                    ?: "Provider ${provider.providerPubkey.take(8)}…",
                relayHint = provider.relayHint,
                lastFetchAt = lastFetchAt,
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            ProfileWotProvenance("Provider", "", 0L),
        )

    val feedWotDisplayMode: StateFlow<FeedWotDisplayMode> =
        relayPreferencesStore.feedWotDisplayModeFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FeedWotDisplayMode.NUMBERS)

    @OptIn(ExperimentalCoroutinesApi::class)
    val relayCount: StateFlow<Int?> = _pubkeyHex
        .filterNotNull()
        .flatMapLatest(memoryEventStore::profileRelayCountFlow)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // ── Profile tabs ─────────────────────────────────────────────────────

    val selectedTab = MutableStateFlow(savedStateHandle.get<ProfileTab>("profileTab") ?: ProfileTab.NOTES)

    // Track last subscription group to optimize Notes↔Replies (filter-only swap)
    private var lastSubGroup: SubGroup? = null
    private var lastSubPubkey: String? = null

    // ── Profile lookup for repost original authors ───────────────────────

    fun profileFlow(pubkey: String): CardDataFlow<UserEntity?> =
        timelineCardData.profileFlow(pubkey)

    // ── Per-event stats (matches FeedViewModel.statsFlow) ────────────────

    fun statsFlow(eventId: String): CardDataFlow<EventStats> =
        timelineCardData.statsFlow(eventId)

    fun zapDetailsForEvent(eventId: String): List<ZapDetail> =
        timelineCardData.zapDetailsForEvent(eventId)
    fun repostPubkeysForEvent(eventId: String): List<String> =
        timelineCardData.repostPubkeysForEvent(eventId)
    fun reactionsForEvent(eventId: String): List<ReactionInfo> =
        timelineCardData.reactionsForEvent(eventId)

    private val indexedFollowerCount = MutableStateFlow<Long?>(null)
    internal val followerCount: StateFlow<FollowerCount> = combine(
        _pubkeyHex,
        indexedFollowerCount,
        memoryEventStore.followsSignalFlow,
        memoryEventStore.wotSignalFlow,
    ) { target, indexed, _, _ ->
        reconciledFollowerCount(
            indexedCount = indexed,
            knownFollowers = target?.let { memoryEventStore.followersOf(it).size } ?: 0,
            trustedFollowerEstimate = target?.let { wotVerifiedFollowers(memoryEventStore.wotFor(it)) },
        )
    }.distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FollowerCount.Unknown)

    /** One stored-list projection for count, relationship and the follow action. */
    internal val followState: StateFlow<ProfileFollowState> = combine(
        _pubkeyHex,
        memoryEventStore.followsSignalFlow,
    ) { target, _ ->
        profileFollowState(
            target = target,
            viewer = myPubkey,
            targetFollows = target?.let(memoryEventStore::getFollows),
            viewerFollows = myPubkey?.let(memoryEventStore::getFollows),
        )
    }.distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ProfileFollowState())

    val isOwnProfile: StateFlow<Boolean> = _pubkeyHex
        .map { target -> target != null && target == myPubkey }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val isMuted: StateFlow<Boolean> = combine(
        _pubkeyHex,
        memoryEventStore.ownMuteListFlow(),
    ) { target, muteList ->
        target != null && muteList.mutesPubkey(target)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val followLoading = MutableStateFlow(false)
    private val followFeedbackChannel = Channel<String>(capacity = Channel.BUFFERED)
    val followFeedback = followFeedbackChannel.receiveAsFlow()

    init {
        viewModelScope.launch {
            selectedTab.collect { tab ->
                savedStateHandle["profileTab"] = tab
                _contentFilter.value = if (tab == ProfileTab.REPLIES) {
                    FeedContentFilter.REPLIES_ONLY
                } else FeedContentFilter.NOTES_ONLY
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            _pubkeyHex.filterNotNull().collectLatest { pubkey ->
                if (pubkey == myPubkey) {
                    userRepository.fetchProfilesWithFanout(listOf(pubkey))
                    return@collectLatest
                }
                val queried = relayPool.fetchOpenedProfile(pubkey)
                screenActive.collectLatest { active ->
                    if (active) memoryEventStore.missingPictureRelayHints(pubkey).collect { hints ->
                        val newHints = hints.filterNot(queried::contains)
                        if (newHints.isNotEmpty()) relayPool.fetchVerifiedProfileHints(pubkey, newHints)
                    }
                }
            }
        }
        // Notes/Replies share a subscription. Covering stops it; returning retains
        // loaded pages and subscribes anew. The handle cannot outlive this collector.
        viewModelScope.launch {
            com.unsilence.app.data.relay.profileRelayRoutes(
                _pubkeyHex.filterNotNull(), selectedTab.map(::subGroupFor).distinctUntilChanged(),
                memoryEventStore::writeRelaysFlow,
            ).collectLatestWhileActive(screenActive) { route ->
                collectProfileSubscription(route.pubkey, route.group, route.urls)
            }
        }
    }

    fun loadProfile(pubkey: String) {
        if (_pubkeyHex.value == pubkey) return
        // Reset subscription tracking for new profile
        currentHandle?.close()
        currentHandle = null
        lastSubGroup = null
        lastSubPubkey = null
        indexedFollowerCount.value = null
        _pubkeyHex.value = pubkey
        memoryEventStore.viewedPubkey = pubkey
        if (savedStateHandle.get<String>("profilePubkey") != pubkey) {
            selectedTab.value = ProfileTab.NOTES
        }
        savedStateHandle["profilePubkey"] = pubkey
        _events.value = emptyList()
        _contentFilter.value = if (selectedTab.value == ProfileTab.REPLIES) {
            FeedContentFilter.REPLIES_ONLY
        } else FeedContentFilter.NOTES_ONLY
        _wotSubjects.value = setOf(pubkey)
        wotHydrationCoalescer.requestProfileHydration(pubkey)

        // Fetch the integrity-checked follower count (MES-cached and pipeline-deduped).
        viewModelScope.launch(Dispatchers.IO) {
            profilePipeline.fetchFollowerCount(pubkey)?.let { indexedFollowerCount.value = it }
        }
        viewModelScope.launch(Dispatchers.IO) {
            profilePipeline.fetchProfileRelayFacts(pubkey)
        }

        // Refresh the kind-3 that drives the reactive following count.
        viewModelScope.launch(Dispatchers.IO) {
            relayPool.refreshFollowList(pubkey)
        }

        // Eager pipeline: refs + engagement pre-fetched in batch.
        // viewedPubkey is set above (line 181) BEFORE this call —
        // the pipeline's eviction anchor relies on it being set so that
        // events arriving during fetch are protected from mid-fetch eviction.
        val isOwn = pubkey == myPubkey
        viewModelScope.launch(Dispatchers.IO) {
            profilePipeline.loadProfile(
                pubkey = pubkey,
                isOwn = isOwn,
                anchorPolicy = if (isOwn) com.unsilence.app.data.relay.AnchorPolicy.OWN
                    else com.unsilence.app.data.relay.AnchorPolicy.VIEWED,
            )
        }
    }

    // ── User actions ─────────────────────────────────────────────────────

    suspend fun muteUser(): MuteResult? {
        val targetPubkey = _pubkeyHex.value ?: return null
        if (targetPubkey == myPubkey) return null
        return muteListRepository.muteUser(targetPubkey)
    }

    suspend fun unmuteUser(): MuteResult? {
        val targetPubkey = _pubkeyHex.value ?: return null
        if (targetPubkey == myPubkey) return null
        return muteListRepository.unmuteUser(targetPubkey)
    }

    fun reportProfile(type: ReportType) {
        val targetPubkey = _pubkeyHex.value ?: return
        if (targetPubkey == myPubkey) return
        reportRepository.reportProfile(targetPubkey, type)
    }

    fun onViewportChanged(first: Int, last: Int, isScrolling: Boolean = false) {
        val atTop = first <= 0
        if (_isAtTop.value != atTop) _isAtTop.value = atTop
        requestVisibleWotHydration(first, last)
        // Recent engagement is eager; the screen's card-window hydrator covers
        // older posts as they enter the viewport.
    }

    private fun requestVisibleWotHydration(first: Int, last: Int) {
        val viewed = _pubkeyHex.value
        val posts = tabPostsFlow.value
        val dataFirst = (first - PROFILE_EVENT_OFFSET).coerceAtLeast(0)
        val dataLast = (last - PROFILE_EVENT_OFFSET).coerceAtMost(posts.lastIndex)
        val subjects = buildSet {
            viewed?.let { add(it) }
            if (dataFirst <= dataLast) {
                addAll(
                    wotSubjectsForFeedRows(
                        posts.subList(dataFirst, dataLast + 1),
                        cachedModelProvider = memoryEventStore::getEventModel,
                    )
                )
            }
        }
        _wotSubjects.value = subjects
        wotHydrationCoalescer.requestHydration(subjects)
    }

    fun requestWotHydration(pubkeys: Collection<String>) {
        if (pubkeys.isEmpty()) return
        _wotSubjects.update { current -> current + pubkeys }
        if (screenActive.value) wotHydrationCoalescer.requestHydration(pubkeys)
    }

    private fun buildProtectedProfiles(): List<ProtectedProfile> {
        val own = myPubkey ?: return emptyList()
        val protectedPubkeys = LinkedHashSet<String>()
        protectedPubkeys.addAll(memoryEventStore.getFollows(own).orEmpty())
        memoryEventStore.getWotAssertions().values
            .filter { isProtectedWotLookup(WotLookup.Scored(it)) }
            .forEach { protectedPubkeys.add(it.subjectPubkey) }
        return protectedPubkeys.mapNotNull { pubkey ->
            memoryEventStore.getUserEntity(pubkey)?.let(::protectedProfileFor)
        }
    }

    fun loadMore() {
        val generation = subscriptionGeneration
        viewModelScope.loadOlderProfilePage(
            currentHandle?.timelineKey,
            _events,
            acceptsPage = { screenActive.value && subscriptionGeneration == generation },
            fetchOlder = timelineService::fetchOlderTimeline,
        )
    }

    // ── Tab → subscription logic ─────────────────────────────────────────

    private suspend fun collectProfileSubscription(pubkey: String, group: SubGroup, writeRelays: List<String>) {
        val sameTimeline = lastSubPubkey == pubkey && lastSubGroup == group
        val tab = if (group == SubGroup.LONGFORM) ProfileTab.LONGFORM else ProfileTab.NOTES
        val generation = ++subscriptionGeneration
        fun acceptsEvents() = screenActive.value && subscriptionGeneration == generation

        val kinds = profileKindsForTab(tab)
        val limit = if (tab == ProfileTab.LONGFORM) 100 else 300

        // Pre-seed with MES-cached events for instant tab switching;
        // relay subscription merges on top as batches arrive.
        if (!sameTimeline) {
            _events.value = kotlinx.coroutines.withContext(Dispatchers.Default) {
                memoryEventStore.userEvents(pubkey, kinds.toSet(), 300)
            }
        }
        _isLoading.value = _events.value.isEmpty()
        lastSubPubkey = pubkey
        lastSubGroup = group

        val subRequests = listOf(SubRequest(
            urls = writeRelays,
            filter = NostrFilter(
                kinds = kinds,
                authors = listOf(pubkey),
                limit = limit,
            ),
        ))

        val handle = timelineService.subscribeTimeline(
                subRequests = subRequests,
                onEvents = { batch, eosed ->
                    if (!acceptsEvents()) return@subscribeTimeline
                    if (batch.isNotEmpty()) {
                        // Always route through merge — handles dedup, sort, and
                        // cap uniformly whether _events is empty or populated.
                        _events.update { current -> TimelineMerge.merge(current, batch) }
                    }
                    if (_events.value.isNotEmpty()) _isLoading.value = false
                    if (eosed) _isLoading.value = false
                },
                onNew = { event ->
                    if (!acceptsEvents()) return@subscribeTimeline
                    _events.update { current -> TimelineMerge.merge(current, listOf(event)) }
                },
            )
        try {
            currentCoroutineContext().ensureActive()
            currentHandle = handle
            awaitCancellation()
        } finally {
            if (subscriptionGeneration == generation) subscriptionGeneration++
            handle.close()
            if (currentHandle === handle) currentHandle = null
        }
    }

    // ── Follow / Unfollow ────────────────────────────────────────────────

    fun setFollowing(following: Boolean) {
        val targetPubkey = _pubkeyHex.value ?: return
        if (myPubkey == null) return
        if (followLoading.value) return
        followLoading.value = true

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = followBatchPublisher.setFollowing(targetPubkey, following)
                followFeedbackChannel.send(profileFollowFeedback(result, targetPubkey))
            } finally {
                followLoading.value = false
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun MuteList?.mutesPubkey(pubkey: String): Boolean =
        this != null && (pubkey in pubkeys || pubkey in privatePubkeys)

    override fun onCleared() {
        setScreenActive(false)
        currentHandle?.close()
        currentHandle = null
        super.onCleared()
    }

    private companion object {
        const val FEED_DISPLAY_CAP = 500
        const val FEED_SAMPLE_MS = 100L
        const val PROFILE_EVENT_OFFSET = 3

        enum class SubGroup { NOTES_REPLIES, LONGFORM }

        fun subGroupFor(tab: ProfileTab): SubGroup = when (tab) {
            ProfileTab.NOTES, ProfileTab.REPLIES -> SubGroup.NOTES_REPLIES
            ProfileTab.LONGFORM -> SubGroup.LONGFORM
        }

    }
}

internal fun profileFollowFeedback(
    result: FollowPublishResult,
    targetPubkey: String,
): String = when (result) {
    is FollowPublishResult.Success ->
        if (targetPubkey in result.follows) "Following" else "Unfollowed"
    FollowPublishResult.AccountUnavailable ->
        "Account key unavailable. Sign in again and try once more."
    FollowPublishResult.FollowsUnavailable ->
        "Follow list not loaded yet. Check your connection and try again."
    FollowPublishResult.SigningFailed ->
        "Follow update was not signed. Try again."
    FollowPublishResult.ChangedWhileSigning ->
        "Follow list changed while signing. Review it and try again."
    is FollowPublishResult.NoRelayAccepted ->
        if (result.rollbackRestored) {
            "Follow update did not reach any relay. Your previous list was restored."
        } else {
            "Follow update did not reach any relay. A newer follow list was kept."
        }
}

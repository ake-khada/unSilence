package com.unsilence.app.ui.feed

import com.unsilence.app.domain.model.quotedMediaPolicy

import com.unsilence.app.ui.shared.CardDataFlow

import android.os.Bundle
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.FeedQuery
import com.unsilence.app.data.memory.isMuted
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.isNotesRowRoot
import com.unsilence.app.data.memory.EventStats
import com.unsilence.app.data.memory.ReactionInfo
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.RelaySet
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.ZapDetail
import com.unsilence.app.data.relay.FollowingHistoryPlan
import com.unsilence.app.data.relay.FollowingHistoryRouting
import com.unsilence.app.data.relay.FollowingHistoryScope
import com.unsilence.app.data.relay.NostrFilter
import com.unsilence.app.data.relay.followingCoverageLosses
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.runningFold
import com.unsilence.app.data.relay.CardHydrator
import com.unsilence.app.data.relay.ConnectionPurpose
import com.unsilence.app.data.relay.ENGAGEMENT_LOOKAHEAD
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.GLOBAL_RELAY_URLS
import com.unsilence.app.data.relay.OutboxRelayResolver
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.SubRequest
import com.unsilence.app.data.relay.TimelineMerge
import com.unsilence.app.data.relay.TimelineRef
import com.unsilence.app.data.relay.TimelineService
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.data.relay.wotLookupSnapshot
import com.unsilence.app.data.relay.wotSubjectsForFeedRows
import com.unsilence.app.data.model.ReportType
import com.unsilence.app.data.model.RepostPayload
import com.unsilence.app.data.repository.MuteListRepository
import com.unsilence.app.data.repository.MuteResult
import com.unsilence.app.data.repository.ReportRepository
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.data.repository.NotificationRepository
import com.unsilence.app.data.repository.GraphOnboardingRepository
import com.unsilence.app.data.repository.GraphOnboardingPrompt
import com.unsilence.app.domain.model.FeedFilter
import com.unsilence.app.domain.model.GlobalFeedLens
import com.unsilence.app.domain.model.ShowType
import com.unsilence.app.ui.shared.TimelineCardData
import com.unsilence.app.ui.shared.collectLatestWhileActive
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

private const val TAG = "FeedVM"
private const val TRACE_FEED_VM = false

private inline fun feedTrace(message: () -> String) {
    if (TRACE_FEED_VM) Log.d(TAG, message())
}

internal fun effectiveGlobalFeedLens(
    stored: GlobalFeedLens,
    automaticTrustedFallback: Boolean,
): GlobalFeedLens = if (automaticTrustedFallback) GlobalFeedLens.TRUSTED else stored

internal fun shouldUseAutomaticTrustedGlobal(follows: Set<String>?): Boolean =
    follows.isNullOrEmpty()

internal fun shouldSurfaceTrustedHydrationFailure(
    failedSubjects: Set<String>,
    requestedSubjects: Set<String>,
    lookup: (String) -> WotLookup,
): Boolean = failedSubjects.any { subject ->
    subject in requestedSubjects && lookup(subject) == WotLookup.Pending
}

internal fun shouldShowFeedLoading(
    resetView: Boolean,
    hadActiveHandle: Boolean,
    hasVisibleEvents: Boolean,
): Boolean = when {
    hasVisibleEvents -> false
    resetView -> true
    else -> !hadActiveHandle
}

sealed class FeedType {
    data object Global    : FeedType()
    data object Following : FeedType()
    data class  RelaySet(val dTag: String, val name: String) : FeedType()
    class SingleRelay private constructor(val url: String, val label: String) : FeedType() {
        val displayLabel: String get() = label

        override fun equals(other: Any?): Boolean =
            other is SingleRelay && url == other.url && label == other.label

        override fun hashCode(): Int = 31 * url.hashCode() + label.hashCode()

        override fun toString(): String = "SingleRelay(url=$url, label=$label)"

        companion object {
            // Single choke point: every SingleRelay url is canonicalized (normalizeRelayEndpoint strips
            // the trailing slash + scheme). Without this, a favorited relay (MES-normalized, no
            // slash) and the same relay from Browse (wss://nos.lol/) compare unequal — breaking
            // source selection and transient-browse dedup. Normalize once,
            // here, not in scattered comparisons.
            operator fun invoke(url: String, label: String): SingleRelay =
                SingleRelay(normalizeRelayEndpoint(url) ?: url, label)
        }
    }
}

enum class FeedContentFilter(val value: Int) {
    NOTES_ONLY(1),
    REPLIES_ONLY(2),
}

/**
 * THE feed ViewModel -- sole owner of feed-screen state.
 *
 * Owns:
 *   - UI state: feedType, contentFilter, coldStart, splash, userAvatar,
 *     userSets, pinnedRelays, hasFollows, filter
 *   - Timeline state: _events, _newEvents, feedRows, showDot, pendingCount,
 *     isLoading, isLoadingMore (mirrors Jumble NoteList component state)
 *   - Actions: setFeedType, setContentFilter, updateFilter,
 *     onViewportChanged, showNewest, loadMore, refresh
 *   - pinnedRelays = the user's kind-10012 favorite relay feeds
 */
@OptIn(FlowPreview::class)
@HiltViewModel
class FeedViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val keyManager: KeyManager,
    private val memoryEventStore: MemoryEventStore,
    private val timelineService: TimelineService,
    private val outboxResolver: OutboxRelayResolver,
    private val userRepository: UserRepository,
    private val timelineCardData: TimelineCardData,
    private val relayPreferencesStore: RelayPreferencesStore,
    private val initGate: InitGate,
    private val cardHydrator: CardHydrator,
    private val wotHydrationCoalescer: WotHydrationCoalescer,
    private val relayPool: RelayPool,
    private val muteListRepository: MuteListRepository,
    private val reportRepository: ReportRepository,
    private val notificationRepository: NotificationRepository,
    private val graphOnboardingRepository: GraphOnboardingRepository,
) : ViewModel() {

    private val restoredSession = decodeFeedSession(
        savedStateHandle.get<Bundle>(FEED_STATE_KEY)?.getString(FEED_JSON_KEY),
        keyManager.getPublicKeyHex().orEmpty(),
    )
    private var hasFeedChoice = restoredSession != null
    private var restoreTimelineOnSubscribe = restoredSession != null
    private var pendingRestoredSession = restoredSession

    val hasNewNotifications = notificationRepository.unread(keyManager.getPublicKeyHex().orEmpty(), wotHydrationCoalescer::requestHydration)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), false)
    val graphOnboardingPrompt = graphOnboardingRepository.prompts(keyManager.getPublicKeyHex().orEmpty())
        .stateIn(viewModelScope, SharingStarted.Eagerly, GraphOnboardingPrompt())

    // ── Timeline state (mirrors Jumble NoteList component state) ──────────────

    /** Main timeline events, sorted by createdAt-DESC. */
    private val _timeline = MutableStateFlow(FeedTimeline())

    /** Pending events buffer — populated when user is scrolled away from top. */
    private val _newEvents = MutableStateFlow<List<NostrEvent>>(emptyList())

    private val _isAtTop = MutableStateFlow(restoredSession?.isAtTop ?: true)
    val isAtTop: StateFlow<Boolean> = _isAtTop.asStateFlow()
    private val _isLoading = MutableStateFlow(false)
    private val _isLoadingMore = MutableStateFlow(false)
    private var loadMoreJob: Job? = null
    private var loadMoreToken: Any? = null
    private var openingPageSpent = restoredSession?.pagingPages?.let { it > 0 } ?: false
    private var loadingOpeningPage = false
    private val _trustedOpeningDragged = MutableStateFlow(restoredSession?.isAtTop == false)
    val trustedOpeningDragged = _trustedOpeningDragged.asStateFlow()

    fun markTrustedFeedDrag() {
        _trustedOpeningDragged.value = true
        openingPageSpent = true
    }

    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()


    val rawEventCount: StateFlow<Int> = _timeline
        .map { it.events.size }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** IDs of events that arrived via live-tail (not initial load, snapshot, or Load More). */
    private val _liveArrivalIds = MutableStateFlow<Set<String>>(emptySet())
    val liveArrivalIds: StateFlow<Set<String>> = _liveArrivalIds.asStateFlow()

    /** Non-null when the current SingleRelay feed's relay is auth-unavailable. */
    private val _authUnavailableRelay = MutableStateFlow<String?>(null)
    val authUnavailableRelay: StateFlow<String?> = _authUnavailableRelay.asStateFlow()

    // -- Feed type + Global lens (must be before feedRows) --------------------

    private val _feedType = MutableStateFlow<FeedType>(
        restoredSession?.source?.restore()
            ?: if (keyManager.getPublicKeyHex() != null) FeedType.Following else FeedType.Global,
    )
    val feedType: StateFlow<FeedType> = _feedType.asStateFlow()

    private val storedGlobalFeedLens = relayPreferencesStore.globalFeedLensFlow()
        .map<GlobalFeedLens, GlobalFeedLens?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val automaticTrustedGlobal = MutableStateFlow(restoredSession?.automaticTrustedGlobal ?: false)
    private val resolvedGlobalFeedLens = combine(
        storedGlobalFeedLens,
        automaticTrustedGlobal,
    ) { stored, automatic -> stored?.let { effectiveGlobalFeedLens(it, automatic) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val globalFeedLens: StateFlow<GlobalFeedLens> = resolvedGlobalFeedLens
        .map { it ?: GlobalFeedLens.TRUSTED }
        .stateIn(viewModelScope, SharingStarted.Eagerly, GlobalFeedLens.TRUSTED)

    private val globalFeedPolicy = GlobalFeedPolicy()
    private val trustedSweepRequested: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _wotSubjects = MutableStateFlow<Set<String>>(emptySet())
    val checkingTrustedScores = combine(wotHydrationCoalescer.checkingSubjects, _wotSubjects) { batch, _ ->
        batch.any(trustedSweepRequested::contains)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), false)
    private val _globalFeedDropCounters = MutableStateFlow(GlobalFeedDropCounters())
    internal val globalFeedDropCounters: StateFlow<GlobalFeedDropCounters> =
        _globalFeedDropCounters.asStateFlow()
    private val failedTrustedSubjects = MutableStateFlow<Set<String>>(emptySet())
    val trustedHydrationFailed = failedTrustedSubjects.map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setFeedType(type: FeedType) {
        resetPaging()
        hasFeedChoice = true
        pendingRestoredSession = null
        restoreTimelineOnSubscribe = false
        automaticTrustedGlobal.value = false
        val restored = restoreFeedTypeOrGlobal(type)
        feedTrace { "setFeedType: ${_feedType.value} → $restored" }
        _authUnavailableRelay.value = null
        _feedType.value = restored
        relayPool.setActiveFeedRelayHints(activeRelayHintsFor(restored))
        if (_coldStartState.value == ColdStartState.LOADING) {
            _coldStartState.value = if (restored is FeedType.Following)
                ColdStartState.READY_FOLLOWING else ColdStartState.READY_GLOBAL
        }
    }

    fun setGlobalFeedLens(lens: GlobalFeedLens) {
        hasFeedChoice = true
        pendingRestoredSession = null
        restoreTimelineOnSubscribe = false
        val wasAutomatic = automaticTrustedGlobal.value
        automaticTrustedGlobal.value = false
        if (!wasAutomatic && lens == storedGlobalFeedLens.value) return
        resetPaging()
        viewModelScope.launch { relayPreferencesStore.setGlobalFeedLens(lens) }
    }

    private fun selectAutomaticTrustedGlobal(reason: String) {
        if (hasFeedChoice) {
            finishColdStart()
            return
        }
        automaticTrustedGlobal.value = true
        _feedType.value = FeedType.Global
        _coldStartState.value = ColdStartState.READY_GLOBAL
        feedTrace { "cold-start: $reason -> Trusted Global" }
    }

    private fun finishColdStart() {
        _coldStartState.value = if (_feedType.value is FeedType.Following)
            ColdStartState.READY_FOLLOWING else ColdStartState.READY_GLOBAL
    }

    private fun selectInitialFollowing() {
        if (!hasFeedChoice) _feedType.value = FeedType.Following
        finishColdStart()
    }

    fun clearLiveArrival(id: String) {
        _liveArrivalIds.update { it - id }
    }

    private var currentHandle: TimelineService.TimelineHandle? = null
    private var lastFeedType: FeedType? = null

    /** URL we tagged as FEED_SUB for the current single-relay feed.
     *  Tracked so we can cleanly remove the tag when switching feeds. */
    @Volatile private var feedSubPersistentUrl: String? = null

    // -- Content filter (must be before feedRows which references it) ----------

    private val _contentFilter = MutableStateFlow(
        FeedContentFilter.entries.firstOrNull { it.value == restoredSession?.contentFilter }
            ?: FeedContentFilter.NOTES_ONLY,
    )
    val contentFilter: StateFlow<FeedContentFilter> = _contentFilter.asStateFlow()

    private val _filter = MutableStateFlow(restoredSession?.filter ?: FeedFilter())
    val filterFlow: StateFlow<FeedFilter> = _filter.asStateFlow()

    // ── feedRows derivation (incremental row cache) ────────────────────────────

    /** Bounded row cache — retains rows across slice swaps so pull-refresh hits instead of re-synth. */
    private val feedRowCache = androidx.collection.LruCache<String, FeedRow>(FEED_ROW_CACHE_SIZE)
    // The last projection itself, not another body cache; combine runs serially.
    private var previousFeedRows: List<FeedRow> = emptyList()
    // One bounded paged timeline plus the pending window. Weak entries retain no
    // bodies; the reference-exclusion working set keeps its existing 2,000 bound.
    private val moderationCache = FeedModerationCache(
        FeedPagingWindow.MAX_RAW_LIMIT + TimelineMerge.EVENTS_CAP,
        maxReferenceExclusions = 2 * TimelineMerge.EVENTS_CAP,
    )

    val sensitiveContentMode: StateFlow<SensitiveContentMode> =
        relayPreferencesStore.sensitiveContentMode

    private data class FeedProjectionInput(
        val events: List<NostrEvent>,
        val filter: FeedFilter,
        val type: FeedType,
        val lens: GlobalFeedLens,
        val restorationReady: Boolean,
        val paging: FeedPagingWindow,
        val trustRevision: Long,
    )

    private val eventsWithFilter = combine(
        _timeline,
        _filter,
        _feedType,
        resolvedGlobalFeedLens,
        memoryEventStore.wotSignalFlow,
    ) { timeline, filter, type, lens, wotRevision ->
        FeedProjectionInput(
            timeline.events, filter, type, lens ?: GlobalFeedLens.TRUSTED,
            timeline.isSeededFor(type, filter) && (type != FeedType.Global || lens != null),
            timeline.paging,
            if (type == FeedType.Global && lens != GlobalFeedLens.RAW) wotRevision else 0L,
        )
    }.distinctUntilChanged()
    private val feedSafetyFlow = combine(
        memoryEventStore.ownMuteListFlow(),
        relayPreferencesStore.hashtagCapFlow(),
        relayPreferencesStore.sensitiveContentModeFlow(),
        relayPreferencesStore.wotScoreFilter.filterNotNull(),
    ) { muteList, hashtagCap, sensitiveMode, scoreFilter ->
        FeedSafety(muteList, hashtagCap, sensitiveMode, scoreFilter)
    }.distinctUntilChanged()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val presentation: StateFlow<FeedPresentation> =
        combine(
            eventsWithFilter,
            _contentFilter,
            feedSafetyFlow,
        ) { input, cf, safety ->
            memoryEventStore.projectFeedOnChange(input.filter) { reads -> projectFeed(input, cf, safety, reads) }
        }.flatMapLatest { it }
            .conflate()
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, FeedPresentation())

    private fun projectFeed(
        input: FeedProjectionInput,
        cf: FeedContentFilter,
        safety: FeedSafety,
        reads: FeedStoreReads,
    ): FeedPresentation {
        val events = input.events
        val filter = input.filter
        val projected = FeedPresentation(
            selection = FeedSelection(input.type.savedSource(), filter, cf.value),
            restorationReady = input.restorationReady,
            paging = input.paging,
        )
        if (events.isEmpty()) {
            previousFeedRows = emptyList()
            feedRowCache.evictAll()
            _globalFeedDropCounters.value = GlobalFeedDropCounters()
            requestTrustedCandidateSweep(emptyList())
            return projected
        }
        val baseCandidates = baseFeedCandidates(events, filter, cf, safety, reads)

        val policyMode = feedPolicyMode(input.type, input.lens)
        val trustedGlobal = policyMode == FeedPolicyMode.TRUSTED
        val policyProjection = globalFeedPolicy.project(
            candidates = baseCandidates,
            applyHeuristics = policyMode != FeedPolicyMode.NONE,
            trustLookup = if (trustedGlobal) memoryEventStore::wotFor else null,
            scoreFilter = safety.scoreFilter,
        )
        _globalFeedDropCounters.value = policyProjection.counters
        requestTrustedCandidateSweep(
            if (trustedGlobal) policyProjection.pendingAuthorPubkeys else emptyList(),
        )

        val preActivityCandidates = policyProjection.accepted
        requestActivityCandidateSweep(filter, preActivityCandidates)

        val page = input.paging.project(
            preActivityCandidates.filter { matchesActivityThresholds(it, filter, reads) }, previousFeedRows)
        val displayed = page.events
        if (displayed.isEmpty()) {
            previousFeedRows = emptyList()
            feedRowCache.evictAll()
            return projected
        }

        return projected.copy(
            rows = resolveFeedRows(displayed, feedRowCache,
                memoryEventStore::feedRowsByIds, memoryEventStore::synthesizeFeedRow,
                previousFeedRows).also { previousFeedRows = it },
            nextBufferedEnd = page.nextBufferedEnd,
        )
    }

    private val feedRows = presentation.map { it.rows }.distinctUntilChanged()

    // Count the pending buffer with the same safety/filter policy as displayed
    // rows. This is a bounded Default-dispatcher projection, never a scroll read.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pendingCount: StateFlow<Int> = combine(
        _newEvents, eventsWithFilter, _contentFilter, feedSafetyFlow,
    ) { pending, input, cf, safety ->
        if (pending.isEmpty()) return@combine flowOf(0)
        val existingIds = input.events.mapTo(HashSet()) { it.id }
        memoryEventStore.projectFeedOnChange(input.filter) { reads ->
            val candidates = baseFeedCandidates(pending, input.filter, cf, safety, reads)
                .filterNot { it.id in existingIds }
            val policy = feedPolicyMode(input.type, input.lens)
            globalFeedPolicy.project(
                candidates,
                applyHeuristics = policy != FeedPolicyMode.NONE,
                trustLookup = if (policy == FeedPolicyMode.TRUSTED) memoryEventStore::wotFor else null,
                scoreFilter = safety.scoreFilter,
            ).accepted.count { matchesActivityThresholds(it, input.filter, reads) }
        }
    }.flatMapLatest { it }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), 0)

    val showDot: StateFlow<Boolean> = pendingCount.map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), false)

    private fun baseFeedCandidates(
        events: List<NostrEvent>,
        filter: FeedFilter,
        cf: FeedContentFilter,
        safety: FeedSafety,
        reads: FeedStoreReads,
    ): List<NostrEvent> {
        val hideSensitive = safety.sensitiveMode == SensitiveContentMode.HIDE
        val enabledKinds = filter.enabledKinds
        val moderation = moderationCache.forPolicy(safety.muteList, safety.hashtagCap)
        reads.observeReferenceExclusions(moderation)
        val targetResolver = reads::target
        return buildList {
            for ((index, event) in events.withIndex()) {
                // Cache the entire bounded reading window, not just its first
                // 1,000 rows; pending passes have their own capacity headroom.
                if (memoryEventStore.isDeleted(event)) continue
                if (moderation.excludes(event, targetResolver, cacheResult = index < FeedPagingWindow.MAX_RAW_LIMIT)) continue
                if (!matchesFeedFilterBeforeActivity(event, filter, reads, enabledKinds)) continue
                if (!matchesContentFilter(event, cf)) continue
                if (hideSensitive && event.hasContentWarning) continue
                add(event)
            }
        }
    }

    // -- Relay-metadata version (triggers resubscribe on kind-10002 arrival) ---

    /**
     * Relevant write-set revisions, coalesced with the existing debounce. Same-size
     * migrations reroute; unrelated/read-only updates do not rebuild Following.
     */
    private val screenActive = MutableStateFlow(false)
    private class FollowingHistoryContext(
        val scope: FollowingHistoryScope,
        val routing: FollowingHistoryRouting,
        val filter: NostrFilter,
    )
    private val followingHistoryContext = MutableStateFlow<FollowingHistoryContext?>(null)
    private val followingHistoryReady = MutableStateFlow(false)

    private val followingFallbackDependencies = MutableStateFlow<Set<String>>(emptySet())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val relayMetadataVersion: StateFlow<Int> = run {
        val ownPubkey = keyManager.getPublicKeyHex()
        val revisions = if (ownPubkey == null) {
            MutableStateFlow(0).asStateFlow()
        } else {
            com.unsilence.app.data.relay.followingRelayMetadataRevision(
                memoryEventStore.allRelayListsFlow(), memoryEventStore.followsFlow(ownPubkey),
            ).flowOn(Dispatchers.Default)
                .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
        }
        val watched = combine(screenActive, followingFallbackDependencies) { active, dependencies ->
            if (active) dependencies else emptySet()
        }.distinctUntilChanged()
        val healthy = watched.flatMapLatest { dependencies ->
            if (dependencies.isEmpty()) flowOf(emptySet()) else merge(
                relayPool.connectionStates.map { Unit },
                relayPool.onRelayReconnected.map { Unit },
                relayPool.relayAuthUnavailable.map { Unit },
            ).map { relayPool.healthyReadRelayUrls() }.distinctUntilChanged()
        }.flowOn(Dispatchers.Default)
        merge(
            revisions.drop(1).map { Unit },
            followingCoverageLosses(watched, healthy),
        ).runningFold(0) { version, _ -> version + 1 }
            .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    }

    // -- Content filter --------------------------------------------------------

    fun setContentFilter(f: FeedContentFilter) {
        if (_contentFilter.value == f) return
        resetPaging()
        pendingRestoredSession = null
        restoreTimelineOnSubscribe = false
        feedTrace { "setContentFilter: ${_contentFilter.value} → $f" }
        _contentFilter.value = f
        // Pure client-side projection — feedRows recomposes via its own
        // combine on _contentFilter. NO subscription restart. See CG-R1.
    }

    fun updateFilter(filter: FeedFilter) {
        if (filter != _filter.value) {
            resetPaging()
            pendingRestoredSession = null
            restoreTimelineOnSubscribe = false
        }
        _filter.value = filter
    }

    // -- Cold-start ------------------------------------------------------------

    enum class ColdStartState { LOADING, READY_FOLLOWING, READY_GLOBAL }

    private val _coldStartState = MutableStateFlow(ColdStartState.LOADING)
    val coldStartState: StateFlow<ColdStartState> = _coldStartState.asStateFlow()
    val splashDone: StateFlow<Boolean> = _coldStartState
        .map { it != ColdStartState.LOADING }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _hasFollows = MutableStateFlow(false)
    val hasFollows: StateFlow<Boolean> = _hasFollows.asStateFlow()
    private val _followsVersion = MutableStateFlow(0L)

    // -- User avatar -----------------------------------------------------------

    val userAvatarUrl: StateFlow<String?> = keyManager.getPublicKeyHex()?.let { pubkey ->
        userRepository.userFlow(pubkey)
            .map { it?.picture }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    } ?: MutableStateFlow(null)

    val wotLookups: StateFlow<Map<String, WotLookup>> =
        combine(_wotSubjects, memoryEventStore.wotSignalFlow) { subjects, _ ->
            wotLookupSnapshot(subjects, memoryEventStore::displayWotFor)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val wotScoreFilter = relayPreferencesStore.wotScoreFilter

    val feedWotDisplayMode =
        relayPreferencesStore.feedWotDisplayModeFlow()
            .stateIn(viewModelScope, SharingStarted.Eagerly, FeedWotDisplayMode.NUMBERS)

    // -- Profile lookup for repost original authors ----------------------------

    fun profileFlow(pubkey: String): CardDataFlow<UserEntity?> =
        timelineCardData.profileFlow(pubkey)

    // -- Per-event stats lookup (replyCount, reactionCount, etc.) -------------

    fun statsFlow(eventId: String): CardDataFlow<EventStats> =
        timelineCardData.statsFlow(eventId)

    // -- Engagement contributor accessors (delegates to MES indexes) ------------

    fun zapDetailsForEvent(eventId: String): List<ZapDetail> =
        timelineCardData.zapDetailsForEvent(eventId)

    fun repostPubkeysForEvent(eventId: String): List<String> =
        timelineCardData.repostPubkeysForEvent(eventId)

    fun reactionsForEvent(eventId: String): List<ReactionInfo> =
        timelineCardData.reactionsForEvent(eventId)

    // -- User relay sets (kind-30002) ------------------------------------------

    val userSetsFlow: StateFlow<List<RelaySet>> =
        keyManager.getPublicKeyHex()?.let { pk ->
            memoryEventStore.getAllSetsFlow(pk)
                // Eagerly, NOT WhileSubscribed: the end-of-restore relay-set signal bump fires
                // while the UI subscriber may not yet be collecting; WhileSubscribed would drop the
                // upstream and lose the bump, leaving the slide-up empty until a later relay fetch
                // happens to coincide with a live subscriber. Eagerly keeps the upstream alive.
                .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
        } ?: MutableStateFlow(emptyList())

    // -- Carousel single-relay feeds = the user's kind-10012 favorite relays ---
    // Sourced LIVE from MES (not a separate pinned-relay store): favoriting a relay anywhere —
    // relay settings, the §05 detail star, discovery's Add — surfaces it in the feed slide-up
    // immediately, and un-favoriting removes it. The old local pinnedRelays store is retired.

    val pinnedRelays: StateFlow<List<FeedType.SingleRelay>> =
        keyManager.getPublicKeyHex()?.let { pk ->
            memoryEventStore.favoriteRelayConfigsFlow(pk)
                .map { favs ->
                    favs.mapNotNull { it.url }
                        .filterNot(::isLegacyPopularRelay)
                        .map { url -> FeedType.SingleRelay(url, feedRelayLabel(url)) }
                }
                // Eagerly (see userSetsFlow): never lapse, so the end-of-restore config-signal
                // bump isn't lost during cold-start.
                .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
        } ?: MutableStateFlow(emptyList())

    private fun feedRelayLabel(url: String): String =
        url.removePrefix("wss://").removePrefix("ws://").removeSuffix("/")

    // -- Carousel navigation ---------------------------------------------------

    val feedTypeLabel: String get() = when (val t = _feedType.value) {
        is FeedType.Global    -> "Global"
        is FeedType.Following -> "Following"
        is FeedType.RelaySet  -> t.name
        is FeedType.SingleRelay -> t.displayLabel
    }

    /** True when there are queued new posts (used by nav bar dot indicator). */
    val hasNewTopPost: Boolean get() = showDot.value

    // -- Warm-zone hydration ---------------------------------------------------

    internal val displayWindowReporter = com.unsilence.app.ui.shared.DisplayWindowReporter(memoryEventStore)

    fun setScreenActive(active: Boolean) {
        screenActive.value = active
        if (!active && loadingOpeningPage) cancelLoadMore()
        if (active) wotHydrationCoalescer.requestHydration(_wotSubjects.value)
    }

    private val _hydrationViewport = MutableStateFlow(FeedCardViewport(0, 0, 0))
    private val engagementRetryRevision = MutableStateFlow(0L)

    /** Called only by the visible screen; retries re-use its latest bounded viewport. */
    fun retryVisibleEngagement(revision: Long) { engagementRetryRevision.value = revision }

    init {
        // One finite plan survives ordinary handle replacement/cover/uncover.
        // It is cancelled while Following is not the interactive surface.
        viewModelScope.launch {
            var plan: FollowingHistoryPlan? = null
            combine(followingHistoryContext, followingHistoryReady, _feedType) { context, ready, type ->
                context.takeIf { ready && type is FeedType.Following }
            }.distinctUntilChanged().collectLatestWhileActive(screenActive) { context ->
                if (context == null) return@collectLatestWhileActive
                val current = plan?.takeIf { it.scope == context.scope } ?: FollowingHistoryPlan(
                    context.scope, context.routing.candidates, context.filter, System.currentTimeMillis() / 1000,
                ).also { plan = it }
                current.updateCandidates(context.routing.candidates)
                fun isCurrent() = screenActive.value && _feedType.value is FeedType.Following &&
                    followingHistoryContext.value === context &&
                    keyManager.getPublicKeyHex() == current.scope.account && _filter.value == current.scope.filter
                withContext(Dispatchers.Default) {
                    timelineService.catchUpFollowing(current, relayPool::fetchFollowingHistoryPage,
                        onHistory = { history ->
                            // Recheck inside CAS as setup can retire the context
                            // before collectLatest processes its cancellation.
                            _timeline.update { old ->
                                if (isCurrent() && old.source is FeedType.Following && old.filter == current.scope.filter)
                                    old.merge(history) else old
                            }
                        }, isCurrent = ::isCurrent)
                }
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            combine(feedRows, _hydrationViewport, _filter) { rows, viewport, _ -> rows to viewport }
                .conflate()
                .collectLatestWhileActive(screenActive) { (rows, viewport) ->
                    val warmBelow = if (_feedType.value is FeedType.Following) WARM_ZONE_BELOW else WARM_ZONE_BELOW_CHURNY
                    observeFeedCardWindow(
                        rows, viewport, warmBelow, engagementRetryRevision,
                        report = displayWindowReporter::report,
                        warmAssets = {
                            if (viewport.cardWidthPx > 0) warmFeedAssets(rows, viewport)
                        },
                        hydrate = { engagementRows ->
                            val first = viewport.first.coerceIn(0, rows.lastIndex)
                            val last = viewport.last.coerceIn(first, rows.lastIndex)
                            val zoneStart = (first - WARM_ZONE_ABOVE).coerceAtLeast(0)
                            val zoneEnd = (first + warmBelow).coerceAtMost(rows.size)
                            val warmRows = rows.subList(zoneStart, zoneEnd)
                            val vpStart = first - zoneStart
                            val vpEnd = (last - zoneStart + 1).coerceAtLeast(vpStart + MEDIA_VIEWPORT_SIZE)
                                .coerceAtMost(warmRows.size)
                            val engEnd = (vpEnd + ENGAGEMENT_LOOKAHEAD).coerceAtMost(warmRows.size)
                            val mediaIds = warmRows.subList(vpStart, engEnd).map { it.id }.toSet()
                            requestVisibleWotHydration(warmRows)
                            cardHydrator.hydrateVisibleCards(warmRows, viewportIds = mediaIds, engagementRows = engagementRows)
                        },
                    )
                }
        }
    }

    private suspend fun warmFeedAssets(rows: List<FeedRow>, viewport: FeedCardViewport) {
        val first = viewport.first.coerceIn(0, rows.lastIndex)
        val last = viewport.last.coerceIn(first, rows.lastIndex)
        val lookahead = if (_feedType.value is FeedType.Following) ASSET_WARM_LOOKAHEAD else ASSET_WARM_LOOKAHEAD_CHURNY
        val start = (first - ASSET_WARM_ABOVE).coerceAtLeast(0)
        val end = (last + 1 + lookahead).coerceAtMost(rows.size)
        val visibleEnd = (last + 1).coerceAtMost(end)
        val warmRows = buildList {
            addAll(rows.subList(first, visibleEnd))
            if (start < first) addAll(rows.subList(start, first))
            if (visibleEnd < end) addAll(rows.subList(visibleEnd, end))
        }
        cardHydrator.warmUpcomingAssets(
            events = warmRows,
            cardWidthPx = viewport.cardWidthPx,
            maxRows = ASSET_WARM_MAX_ROWS,
            fromFeed = true,
            maxImagePrefetches = ASSET_WARM_IMAGE_CAP,
            maxOgFetches = ASSET_WARM_OG_CAP,
            quotedMediaPolicy = { _filter.value.quotedMediaPolicy() },
        )
    }

    private fun requestVisibleWotHydration(rows: List<FeedRow>) {
        val subjects = wotSubjectsForFeedRows(rows, cachedModelProvider = memoryEventStore::getEventModel)
        _wotSubjects.value = subjects
        wotHydrationCoalescer.requestHydration(subjects)
    }

    fun requestWotHydration(pubkeys: Collection<String>) {
        if (pubkeys.isEmpty()) return
        _wotSubjects.update { current -> current + pubkeys }
        if (screenActive.value) wotHydrationCoalescer.requestHydration(pubkeys)
    }

    // ── Subscription lifecycle (mirrors Jumble NoteList useEffect) ────────────

    /**
     * Single resubscribe entry point. Called by the deps collector in init{}.
     *
     * Mirrors Jumble NoteList's useEffect on [subRequests, refreshCount, ...]:
     *   1. Close prior handle (= effect cleanup)
     *   2. Reset state ONLY on actual feed switch (= React component remount via key)
     *   3. Capture `since` from existing events (= jumble's `const since = events[0]?.created_at`)
     *   4. Subscribe; route batched events via handleBatch, live-tail via handleNew
     *
     * MES seeds the feed only when [resetView] is true. Background metadata resubscriptions
     * widen relay coverage without re-injecting relay-agnostic cached events mid-session.
     */
    private suspend fun setupSubscription(key: ResubKey, resetView: Boolean) {
        followingHistoryReady.value = false
        followingHistoryContext.value = null
        refreshTimeoutJob?.cancel()
        cancelLoadMore()
        lastFeedType = key.type

        // Manage FEED_SUB tag: remove from previous, add to new.
        val newSingleRelayUrl = (key.type as? FeedType.SingleRelay)?.url?.let { normalizeRelayEndpoint(it) }
        val prev = feedSubPersistentUrl
        if (prev != null && prev != newSingleRelayUrl) {
            relayPool.removePurpose(prev, ConnectionPurpose.FEED_SUB)
        }
        if (newSingleRelayUrl != null && newSingleRelayUrl != prev) {
            relayPool.addPurpose(newSingleRelayUrl, ConnectionPurpose.FEED_SUB)
        }
        feedSubPersistentUrl = newSingleRelayUrl

        relayPool.activeSingleRelayFeedUrl = newSingleRelayUrl
        relayPool.setActiveFeedRelayHints(activeRelayHintsFor(key.type))

        feedTrace { "setupSubscription: type=${key.type} ver=${key.ver} refresh=${key.refresh}" }

        // Close previous handle (= useEffect cleanup)
        val hadActiveHandle = currentHandle != null
        currentHandle?.close()
        currentHandle = null

        // Seed from MES only for a user-initiated reset. Background resubscriptions retain
        // the live list and admit subsequent content exclusively through their relay REQs.
        lastActivitySweepKey = null
        if (resetView) resetTrustedCandidateSweep()
        val restoring = restoredSession?.takeIf {
            resetView && restoreTimelineOnSubscribe && it.source.restore() == key.type && it.filter == key.filter
        }
        val cachedEvents = if (resetView) withContext(Dispatchers.Default) {
            initialFeedCache(
                snapshotReady = initGate.snapshotReady || memoryEventStore.snapshotRestoredFlow.value > 0L ||
                    keyManager.getPublicKeyHex() == null,
            ) { loadCachedEvents(key.type, key.filter, restoring) }
        } else emptyList()
        if (resetView) {
            restoreTimelineOnSubscribe = false
            val paging = FeedPagingWindow(
                pages = restoring?.pagingPages ?: 0,
                through = restoring?.pagingThrough,
                generation = _timeline.value.paging.generation + 1,
            )
            _timeline.value = FeedTimeline(
                events = paging.merge(
                    restoring?.eventIds.orEmpty().mapNotNull(memoryEventStore::getNostrEvent),
                    cachedEvents,
                ),
                source = key.type,
                filter = key.filter,
                paging = paging,
            )
            _newEvents.value = emptyList()
            _liveArrivalIds.value = emptySet()
            setAtTop(restoring?.isAtTop ?: true)
        }

        val subRequests = buildSubRequests(key.type, key.filter)
        if (subRequests.isEmpty()) {
            _isLoading.value = false
            feedTrace { "setupSubscription: no subRequests, idle" }
            return
        }

        _isLoading.value = shouldShowFeedLoading(
            resetView = resetView,
            hadActiveHandle = hadActiveHandle,
            hasVisibleEvents = _timeline.value.events.isNotEmpty(),
        )

        // Admission gate for relay batches arriving after subscription starts.
        // resetView=true (user-initiated switch): null → TimelineMerge.merge handles
        //   dedup; no since filter rejects events the cache may have missed.
        // resetView=false (metaVer resub): head-since from current _events — relay
        //   newer data follows the live-arrival path; recovered history still
        //   merges in place without reseeding MES or moving the reading position.
        // Clamped to now — defense against poisoned future-dated events in snapshot.
        val since: Long? = if (resetView) null else _timeline.value.events.firstOrNull()?.createdAt
            ?.coerceAtMost(System.currentTimeMillis() / 1000L)

        val historyContext = followingHistoryContext.value
        currentHandle = timelineService.subscribeTimeline(
            subRequests = subRequests,
            onEvents = { batch, eosed ->
                if (_isRefreshing.value && (batch.isNotEmpty() || eosed)) {
                    _isRefreshing.value = false
                    refreshTimeoutJob?.cancel()
                }
                handleBatch(batch, eosed, since)
                if ((batch.isNotEmpty() || eosed) && followingHistoryContext.value === historyContext) {
                    followingHistoryReady.value = true
                }
            },
            onNew    = { event -> handleNew(event) },
            seedHead = _timeline.value.events.firstOrNull()?.createdAt,
            onHistory = ::handleHistory,
        )
        feedTrace { "setupSubscription: started subs=${subRequests.size} since=$since cached=${cachedEvents.size} events=${_timeline.value.events.size}" }

        if (_isRefreshing.value) {
            refreshTimeoutJob = viewModelScope.launch {
                delay(8_000)
                _isRefreshing.value = false
            }
        }
    }

    /**
     * Mirrors Jumble NoteList:onEvents:
     *   if (events.length > 0) {
     *     if (!since)  setEvents(events)              // bulk replace
     *     else         handleNewEvents(filtered)      // refresh path
     *   }
     *   if (eosed)    setInitialLoading(false)
     */
    private fun handleBatch(batch: List<NostrEvent>, eosed: Boolean, since: Long?) {
        feedTrace { "handleBatch: size=${batch.size} eosed=$eosed since=$since current=${_timeline.value.events.size}" }
        if (batch.isNotEmpty()) {
            if (since == null) {
                _timeline.update { it.merge(batch) }
            } else {
                val history = batch.filter { it.createdAt < since }
                if (history.isNotEmpty()) {
                    handleHistory(history)
                }
                val newer = batch.filter { it.createdAt >= since }
                if (newer.isNotEmpty()) {
                    handleNewBatch(newer)
                }
            }
        }
        if (eosed) {
            _isLoading.value = false
        }
        if (_timeline.value.events.isNotEmpty()) {
            _isLoading.value = false
        }
    }

    private fun handleHistory(history: List<NostrEvent>) {
        _timeline.update { it.merge(history) }
    }

    private fun handleNew(event: NostrEvent) = handleNewBatch(listOf(event))

    private fun handleNewBatch(newEvents: List<NostrEvent>) {
        if (_isAtTop.value) {
            mergeLive(newEvents)
        } else {
            _newEvents.update { current -> TimelineMerge.merge(current, newEvents) }
            // The reader can return to the top while a relay callback is enqueuing.
            if (_isAtTop.value) flushPending()
        }
    }

    private fun mergeLive(events: List<NostrEvent>) {
        val ids = events.map { it.id }
        _liveArrivalIds.update { it + ids }
        _timeline.update { it.merge(events) }
    }

    // ── User actions ──────────────────────────────────────────────────────────

    fun onViewportChanged(idx: Int) {
        _hydrationViewport.value = FeedCardViewport(idx, idx, 0)
    }

    fun onViewportChanged(first: Int, last: Int, cardWidthPx: Int, visibleIds: Set<String> = emptySet()) {
        _hydrationViewport.value = FeedCardViewport(
            first = first.coerceAtLeast(0),
            last = last.coerceAtLeast(first),
            cardWidthPx = cardWidthPx.coerceAtLeast(0),
            visibleIds = visibleIds,
        )
    }

    /** Intent-based at-top setter — called from FeedScreen's gesture-driven
     *  snapshotFlow and from explicit user actions (Home tap, dot tap).
     *  Never called from idle layout changes (prepends). */
    fun setAtTop(atTop: Boolean) {
        val wasAtTop = _isAtTop.value
        _isAtTop.value = atTop
        if (atTop && (!wasAtTop || _timeline.value.paging.pages > 0)) {
            cancelLoadMore()
            _timeline.update { it.resetPaging() }
            flushPending()
        }
    }

    fun showNewest() = setAtTop(true)

    private fun flushPending() {
        val pending = _newEvents.getAndUpdate { emptyList() }
        if (pending.isNotEmpty()) mergeLive(pending)
    }

    fun loadMore() = loadPage(opening = false)

    fun fillTrustedOpening() {
        if (!openingPageSpent && screenActive.value && isAtTop.value &&
            _feedType.value == FeedType.Global && globalFeedLens.value == GlobalFeedLens.TRUSTED &&
            failedTrustedSubjects.value.isEmpty()
        ) loadPage(opening = true)
    }

    private fun loadPage(opening: Boolean) {
        if (_isLoadingMore.value) return
        val timeline = _timeline.value
        val window = timeline.paging
        val projected = presentation.value
        // Do not act on a projection from a previous selection or paging step.
        if (!window.canLoadMore || projected.paging != window ||
            projected.selection != FeedSelection(_feedType.value.savedSource(), _filter.value, _contentFilter.value.value)
        ) return

        val bufferedEnd = projected.nextBufferedEnd
        if (bufferedEnd != null && timeline.events.any { it.id == bufferedEnd.id }) {
            openingPageSpent = true
            _timeline.update { if (it.paging == window) it.copy(paging = window.advance(bufferedEnd)) else it }
            return
        }
        val handle = currentHandle ?: return
        val until = timeline.events.lastOrNull()?.createdAt ?: return
        if (!_isLoadingMore.compareAndSet(false, true)) return
        openingPageSpent = true
        loadingOpeningPage = opening
        val token = Any()
        loadMoreToken = token
        loadMoreJob = viewModelScope.launch {
            try {
                val older = timelineService.fetchOlderTimeline(handle.timelineKey, until, FeedPagingWindow.PAGE_SIZE, manualGapRepair = !opening)
                if (loadMoreToken === token && currentHandle === handle && older.isNotEmpty()) {
                    _timeline.update {
                        if (it.paging == window) it.copy(paging = window.advance(older.last().pageCursor())).merge(older)
                        else it
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Older feed page failed", failure)
            } finally {
                if (loadMoreToken === token) {
                    loadingOpeningPage = false
                    loadMoreToken = null
                    _isLoadingMore.value = false
                }
            }
        }
    }

    private fun cancelLoadMore() {
        loadingOpeningPage = false
        loadMoreToken = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        _isLoadingMore.value = false
    }

    private fun resetPaging() {
        openingPageSpent = false
        _trustedOpeningDragged.value = false
        cancelLoadMore()
        _timeline.update { it.resetPaging() }
    }

    fun refresh() {
        resetPaging()
        pendingRestoredSession = null
        restoreTimelineOnSubscribe = false
        if (failedTrustedSubjects.value.isNotEmpty()) retryTrustedHydration()
        _refreshCounter.value = _refreshCounter.value + 1
    }

    fun retryTrustedHydration() {
        val pending = trustedSweepRequested.filter {
            memoryEventStore.wotFor(it) == WotLookup.Pending
        }
        trustedSweepRequested.removeAll(pending.toSet())
        failedTrustedSubjects.value = emptySet()
        requestTrustedCandidateSweep(pending)
    }

    private val _refreshCounter = MutableStateFlow(0)

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()
    private var refreshTimeoutJob: Job? = null
    private var lastRefreshAt = 0L

    /** Pull-to-refresh entry. Debounce collapses mashing; deliberate retries pass. */
    fun triggerRefresh() {
        val now = System.currentTimeMillis()
        if (_isRefreshing.value) return
        if (now - lastRefreshAt < REFRESH_DEBOUNCE_MS) return
        resetPaging()
        pendingRestoredSession = null
        restoreTimelineOnSubscribe = false
        lastRefreshAt = now
        if (failedTrustedSubjects.value.isNotEmpty()) retryTrustedHydration()
        _isRefreshing.value = true
        _refreshCounter.value = _refreshCounter.value + 1
    }

    // -- Init: cold-start + feedType subscription ------------------------------

    init {
        feedTrace { "init: ownPubkey=${keyManager.getPublicKeyHex()?.take(8)}" }

        // Serialize only when Android saves the Activity, not on each scroll frame.
        savedStateHandle.setSavedStateProvider(FEED_STATE_KEY) {
            Bundle().apply {
                if (_coldStartState.value != ColdStartState.LOADING || pendingRestoredSession != null) {
                    val current = SavedFeedSession(
                        owner = keyManager.getPublicKeyHex().orEmpty(),
                        source = _feedType.value.savedSource(),
                        filter = _filter.value,
                        contentFilter = _contentFilter.value.value,
                        automaticTrustedGlobal = automaticTrustedGlobal.value,
                        isAtTop = _isAtTop.value,
                    )
                    putString(FEED_JSON_KEY, encodeFeedSession(
                        feedSessionForSave(current, pendingRestoredSession, presentation.value,
                            _hydrationViewport.value.first),
                    ))
                }
            }
        }

        // Surface auth-unavailable for SingleRelay feeds
        viewModelScope.launch {
            relayPool.relayAuthUnavailable.collect { unavailableUrl ->
                val current = _feedType.value
                if (current is FeedType.SingleRelay &&
                    normalizeRelayEndpoint(current.url) == normalizeRelayEndpoint(unavailableUrl)) {
                    _authUnavailableRelay.value = unavailableUrl
                }
            }
        }

        viewModelScope.launch {
            wotHydrationCoalescer.failedSubjects.collect { failed ->
                if (shouldSurfaceTrustedHydrationFailure(
                        failedSubjects = failed,
                        requestedSubjects = trustedSweepRequested,
                        lookup = memoryEventStore::wotFor,
                    )
                ) {
                    failedTrustedSubjects.update { it + failed.filter(trustedSweepRequested::contains) }
                }
            }
        }

        val ownPubkey = keyManager.getPublicKeyHex()

        // Cold-start: figure out initial feed type FIRST (no resubscribe yet),
        // then the resubscribe collector fires once coldStartState leaves LOADING.
        viewModelScope.launch {
            if (restoredSession != null) {
                // Unlike snapshotRestoredFlow, this also completes for a missing or
                // rejected file. Seed once, after the local data has actually settled.
                if (ownPubkey != null) initGate.awaitSnapshot()
                _hasFollows.value = ownPubkey?.let(memoryEventStore::getFollows)?.isNotEmpty() == true
                finishColdStart()
                return@launch
            }
            if (ownPubkey != null) {
                // Fast path: snapshot already has follows — skip relay wait
                val snapshotFollows = memoryEventStore.getFollows(ownPubkey)
                if (snapshotFollows?.isNotEmpty() == true) {
                    _hasFollows.value = true
                    selectInitialFollowing()
                    feedTrace { "cold-start: ${snapshotFollows.size} follows in snapshot -> Following" }
                } else if (keyManager.isGraphKnownEmpty()) {
                    selectAutomaticTrustedGlobal("completed empty graph")
                } else {
                    // Local follows-section completion can release selection early;
                    // otherwise await bootstrap's authoritative kind-3 attempt.
                    // Do not flash Global while follows are still unknown; keep the
                    // user's intent on Following and let the existing feed hydrate
                    // when the contact list arrives.
                    initGate.awaitInitialFollows()
                    val follows = memoryEventStore.getFollows(ownPubkey)
                    if (shouldUseAutomaticTrustedGlobal(follows)) {
                        val reason = if (follows == null) {
                            "follows unresolved after bounded discovery"
                        } else {
                            "no follows"
                        }
                        selectAutomaticTrustedGlobal(reason)
                    } else {
                        _hasFollows.value = true
                        // Wait briefly for own kind-10002 (best-effort, optional)
                        withTimeoutOrNull(2_000L) {
                            memoryEventStore.readWriteRelayConfigsFlow(ownPubkey)
                                .filter { it.isNotEmpty() }
                                .first()
                        }
                        selectInitialFollowing()
                        feedTrace { "cold-start: ${follows.orEmpty().size} follows from relay -> Following" }
                    }
                }
            } else {
                _coldStartState.value = ColdStartState.READY_GLOBAL
            }
        }

        // Track follows reactively without changing the visible feed. If Following is
        // active, the subscription collector uses _followsVersion to resubscribe as
        // the contact list is resolved or edited. Feed-type switching remains driven
        // by startup default resolution or explicit user actions.
        if (ownPubkey != null) {
            viewModelScope.launch {
                memoryEventStore.followsFlow(ownPubkey).distinctUntilChanged().collect { follows ->
                    val hasFollows = follows.isNotEmpty()
                    _hasFollows.value = hasFollows
                    _followsVersion.value = _followsVersion.value + 1
                    // The fallback is provisional only. A late kind-3 may arrive after
                    // the bounded discovery window; honor it unless the user has made
                    // any explicit feed or lens choice in the meantime.
                    if (hasFollows && automaticTrustedGlobal.value) {
                        automaticTrustedGlobal.value = false
                        _feedType.value = FeedType.Following
                        _coldStartState.value = ColdStartState.READY_FOLLOWING
                        feedTrace { "late follows resolved (${follows.size}) -> Following" }
                    }
                }
            }
        }

        // Subscription deps collector. contentFilter is intentionally NOT a
        // dep: Notes↔Conversations is a pure client-side projection in
        // feedRows via matchesContentFilter. Adding it would force a full
        // WS REQ/CLOSE round across all relays on every tab flip
        // (audit finding CG-R1). Pull-to-refresh (triggerRefresh) is the
        // explicit refresh mechanism.
        viewModelScope.launch {
            var prevKey: ResubKey? = null
            val feedSelection = combine(_feedType, _followsVersion) { type, followsVersion ->
                type to if (type is FeedType.Following) followsVersion else 0L
            }
            combine(
                _coldStartState,
                feedSelection,
                relayMetadataVersion,
                _refreshCounter,
                _filter,
            ) { state, selection, ver, refresh, filter ->
                val (type, followsVersion) = selection
                ResubKey(
                    state = state,
                    type = type,
                    followsVersion = followsVersion,
                    ver = ver,
                    refresh = refresh,
                    filter = filter,
                )
            }
                .filter { it.state != ColdStartState.LOADING }
                .distinctUntilChangedBy {
                    it.subscriptionIdentity
                }
                .collectLatest { key ->
                    val userInitiated = prevKey?.let {
                        key.type != it.type || key.filter != it.filter || key.refresh != it.refresh
                    } ?: true   // first emission = cold start = load at top
                    prevKey = key
                    setupSubscription(key, resetView = userInitiated)
                }
        }

        // One-shot: merge cached events when snapshot restore completes.
        viewModelScope.launch {
            memoryEventStore.snapshotRestoredFlow.filter { it > 0L }.first()
            // Restored sessions seed after awaitSnapshot; do not race that seed.
            val cached = completedSnapshotCache(
                currentEventCount = _timeline.value.events.size,
                savedFeedSeedPending = restoredSession != null && restoreTimelineOnSubscribe,
            ) {
                loadCachedEvents(_feedType.value, _filter.value)
            }
            if (cached.isNotEmpty()) {
                feedTrace { "snapshot restored: merging ${cached.size} cached events into ${_timeline.value.events.size} current" }
                _timeline.update { it.merge(cached) }
            }
        }
    }

    private fun loadCachedEvents(
        type: FeedType,
        filter: FeedFilter,
        restoring: SavedFeedSession? = null,
    ): List<NostrEvent> {
        val kinds = filter.enabledKinds.toSet()
        if (kinds.isEmpty()) return emptyList()
        // Rebuild a deep window during the existing one-shot restore seed, not
        // by carrying thousands of IDs through Binder or fetching relay pages.
        val through = restoring?.pagingThrough?.takeIf {
            !restoring.isAtTop && restoring.pagingPages > 0
        }
        if (through != null) {
            val query = when (type) {
                FeedType.Following -> FeedQuery(kinds = kinds, followedPubkeys =
                    keyManager.getPublicKeyHex()?.let(memoryEventStore::getFollows).orEmpty())
                FeedType.Global -> FeedQuery(kinds = kinds)
                is FeedType.SingleRelay -> FeedQuery(kinds = kinds, relayUrls = setOf(type.url))
                is FeedType.RelaySet -> {
                    val urls = keyManager.getPublicKeyHex()
                        ?.let { memoryEventStore.getSetMembers(it, type.dTag) }.orEmpty()
                        .mapNotNull(::normalizeRelayEndpoint).toSet()
                    if (urls.isEmpty()) return emptyList()
                    FeedQuery(kinds = kinds, relayUrls = urls)
                }
            }
            return memoryEventStore.feedEvents(query,
                limit = FeedPagingWindow(restoring.pagingPages).rawLimit,
                through = TimelineRef(through.id, through.createdAt))
        }
        return when (type) {
            is FeedType.Following -> {
                val follows = keyManager.getPublicKeyHex()
                    ?.let { memoryEventStore.getFollows(it) }
                    ?: emptySet()
                if (follows.isEmpty()) emptyList()
                else memoryEventStore.eventsByAuthors(follows, kinds)
            }
            is FeedType.Global -> {
                val muteList = keyManager.getPublicKeyHex()
                    ?.let { memoryEventStore.getMuteList(it) }
                val hideSensitive = sensitiveContentMode.value == SensitiveContentMode.HIDE
                memoryEventStore.recentEventsWithDisplayableFloor(
                    kinds = kinds,
                    isDisplayable = { e ->
                        !isMuted(e, muteList, memoryEventStore::getNostrEvent) &&
                            (!hideSensitive || !e.hasContentWarning)
                    },
                )
            }
            is FeedType.SingleRelay -> memoryEventStore.eventsByRelay(type.url, kinds)
            is FeedType.RelaySet -> {
                val members = keyManager.getPublicKeyHex()
                    ?.let { memoryEventStore.getSetMembers(it, type.dTag) }
                    ?: emptySet()
                val urls = members.mapNotNull { normalizeRelayEndpoint(it) }
                if (urls.isEmpty()) emptyList()
                else {
                    urls.flatMap { memoryEventStore.eventsByRelay(it, kinds, 100) }
                        .distinctBy { it.id }
                        .sortedByDescending { it.createdAt }
                        .take(300)
                }
            }
        }
    }

    private suspend fun buildSubRequests(type: FeedType, filter: FeedFilter): List<SubRequest> {
        followingFallbackDependencies.value = emptySet()
        val ownPubkey = keyManager.getPublicKeyHex()
        val blockedRelays = ownPubkey
            ?.let { memoryEventStore.getBlockedRelayUrls(it).toSet() }
            ?: emptySet()
        val readRelays = ownPubkey
            ?.let(memoryEventStore::readRelaysFor)
            ?: emptyList()
        // Narrow relays by the session feed filter where NIP-01 can express it
        // (kinds + since). FeedRows remains the source of truth because kind-1
        // media type and activity thresholds are local policy.
        val kinds = filter.enabledKinds
        if (kinds.isEmpty()) return emptyList()
        val filterSince = filter.sinceHours?.let { hours ->
            (System.currentTimeMillis() / 1000L) - hours * 60L * 60L
        }
        val config = OutboxRelayResolver.Config(
            kinds = kinds,
            limit = 300,
            since = filterSince,
        )
        return when (type) {
            is FeedType.Following -> {
                val follows = ownPubkey
                    ?.let { memoryEventStore.getFollows(it) }
                    ?: emptySet()
                if (follows.isEmpty()) return emptyList()
                val live = outboxResolver.resolveFollowing(
                    authors = follows,
                    fallbackRelays = readRelays.ifEmpty { GLOBAL_RELAY_URLS },
                    blockedRelays = blockedRelays,
                    config = config,
                    healthyRelayUrls = withContext(Dispatchers.Default) { relayPool.healthyReadRelayUrls() },
                    onFallbackDependencies = { followingFallbackDependencies.value = it },
                )
                val routing = outboxResolver.resolveFollowingHistory(follows, live, blockedRelays)
                if (ownPubkey != null) followingHistoryContext.value = FollowingHistoryContext(
                    FollowingHistoryScope(ownPubkey, routing.writes, filter), routing,
                    NostrFilter(kinds = kinds, limit = config.limit, since = filterSince, tags = config.tags),
                )
                live
            }
            is FeedType.Global -> outboxResolver.resolveGlobal(
                readRelays = readRelays,
                fallbackRelays = GLOBAL_RELAY_URLS,
                blockedRelays = blockedRelays,
                config = config,
            )
            is FeedType.SingleRelay -> outboxResolver.resolveSingleRelay(
                url = type.url,
                config = config,
            )
            is FeedType.RelaySet -> {
                val members = ownPubkey
                    ?.let { memoryEventStore.getSetMembers(it, type.dTag) }
                    ?: emptySet()
                val setUrls = members.mapNotNull { normalizeRelayEndpoint(it) }
                    .filter { it !in blockedRelays }
                    .ifEmpty { readRelays.ifEmpty { GLOBAL_RELAY_URLS } }
                outboxResolver.resolveGlobal(
                    readRelays = setUrls,
                    fallbackRelays = GLOBAL_RELAY_URLS,
                    blockedRelays = blockedRelays,
                    config = config,
                )
            }
        }
    }

    private fun activeRelayHintsFor(type: FeedType): List<String> = when (type) {
        is FeedType.SingleRelay -> listOf(type.url)
        is FeedType.RelaySet -> keyManager.getPublicKeyHex()
            ?.let { memoryEventStore.getSetMembers(it, type.dTag) }
            .orEmpty()
            .mapNotNull(::normalizeRelayEndpoint)
        is FeedType.Following,
        is FeedType.Global,
        -> emptyList()
    }

    override fun onCleared() {
        displayWindowReporter.close()
        super.onCleared()
        moderationCache.clear()
        currentHandle?.close()
        currentHandle = null
        feedSubPersistentUrl?.let { relayPool.removePurpose(it, ConnectionPurpose.FEED_SUB) }
        feedSubPersistentUrl = null
        relayPool.activeSingleRelayFeedUrl = null
        relayPool.setActiveFeedRelayHints(emptyList())
    }

    private fun matchesContentFilter(evt: NostrEvent, cf: FeedContentFilter): Boolean {
        return when (cf) {
            FeedContentFilter.NOTES_ONLY -> evt.isNotesRowRoot()
            FeedContentFilter.REPLIES_ONLY -> !evt.isNotesRowRoot()
        }
    }

    private fun matchesFeedFilterBeforeActivity(
        evt: NostrEvent,
        filter: FeedFilter,
        reads: FeedStoreReads,
        enabledKinds: List<Int>,
    ): Boolean {
        if (evt.kind !in enabledKinds) return false
        val specificShowFilter = ShowType.ALL !in filter.showTypes
        val model = if (
            (evt.kind == 1 && filter.needsMediaFilter) ||
            ((evt.kind == 6 || evt.kind == 16) && specificShowFilter)
        ) {
            reads.model(evt.id)
        } else {
            null
        }
        val repostInfo = model?.repost
        val resolvedRepostTarget = if (
            specificShowFilter &&
            (evt.kind == 6 || evt.kind == 16) &&
            repostInfo != null &&
            repostInfo.payload is RepostPayload.ReferenceOnly
        ) {
            val targetId = repostInfo.targetId ?: evt.rootId
            val targetEvent = targetId?.let(reads::target)
            val targetModel = targetId?.let(reads::model)
            if (targetEvent != null && targetModel != null) {
                ResolvedRepostTarget(targetEvent.content, targetModel)
            } else {
                null
            }
        } else {
            null
        }
        val matchesShowType = matchesShowTypes(
            evt.kind,
            evt.content,
            model,
            filter,
            resolvedRepostTarget,
            enabledKinds,
        )
        if (!matchesShowType) return false
        return reads.matchesSince(evt.createdAt)
    }

    private fun matchesActivityThresholds(evt: NostrEvent, filter: FeedFilter, reads: FeedStoreReads): Boolean {
        if (!filter.hasActivityThresholds()) return true
        // Repost wrappers do not receive the meaningful replies/reactions/zaps;
        // those land on the target note/article. If a malformed repost has no
        // target id, keep it visible rather than killing it as "zero activity".
        val targetId = activityStatsTargetId(evt.kind, evt.id, evt.rootId) ?: return true
        return reads.matchesActivity(targetId)
    }

    private var lastActivitySweepKey: ActivitySweepKey? = null

    private fun requestActivityCandidateSweep(filter: FeedFilter, candidates: List<NostrEvent>) {
        if (!filter.hasActivityThresholds()) {
            lastActivitySweepKey = null
            return
        }
        val sweepCandidates = candidates.take(ACTIVITY_SWEEP_CANDIDATE_LIMIT)
        val ids = sweepCandidates
            .asSequence()
            .mapNotNull { activityStatsTargetId(it.kind, it.id, it.rootId) }
            .distinct()
            .toList()
        if (ids.isEmpty()) return

        val key = ActivitySweepKey(filter, ids)
        if (key == lastActivitySweepKey) return

        val candidateIds = sweepCandidates.map { it.id }.toSet()
        val rowsById = memoryEventStore.feedRowsByIds(candidateIds).associateBy { it.id }
        val rows = sweepCandidates.mapNotNull { event ->
            rowsById[event.id] ?: memoryEventStore.synthesizeFeedRow(event)
        }
        if (rows.isEmpty()) return

        lastActivitySweepKey = key
        // Activity filters must not depend on viewport rendering: if a Popular
        // filter hides a row before it renders, the normal viewport-scoped
        // engagement hydration would never fetch that row's counts. Sweep a
        // bounded newest candidate window through the existing engagement
        // coalescer, while the filter predicate itself reads only MES's current
        // snapshots. The feed can fill in as stats arrive, without blocking UI
        // on hydration or deadlocking into an empty list.
        cardHydrator.hydrateEngagement(rows, first = 0, last = rows.lastIndex)
    }

    private fun requestTrustedCandidateSweep(pendingAuthors: List<String>) {
        val subjects = pendingAuthors.take(TRUSTED_SWEEP_CANDIDATE_LIMIT)
        if (subjects.isEmpty()) {
            resetTrustedCandidateSweep()
            return
        }
        if (failedTrustedSubjects.value.isNotEmpty()) {
            failedTrustedSubjects.update { failed -> subjects.filterTo(mutableSetOf(), failed::contains) }
        }
        val newlyRequested = subjects.filter { trustedSweepRequested.add(it) }
        if (newlyRequested.isEmpty()) return
        _wotSubjects.update { current -> current + newlyRequested }
        wotHydrationCoalescer.requestHydration(newlyRequested)
    }

    private fun resetTrustedCandidateSweep() {
        trustedSweepRequested.clear()
        failedTrustedSubjects.value = emptySet()
    }

    // ── Mute / Report actions ──────────────────────────────────────────────

    suspend fun muteUser(pubkey: String): MuteResult = muteListRepository.muteUser(pubkey)

    fun reportEvent(eventId: String, authorPubkey: String, type: ReportType) =
        reportRepository.reportEvent(eventId, authorPubkey, type)

    private data class FeedSafety(
        val muteList: MuteList?,
        val hashtagCap: Int?,
        val sensitiveMode: SensitiveContentMode,
        val scoreFilter: WotScoreFilter,
    )

    private data class ResubKey(
        val state: ColdStartState,
        val type: FeedType,
        val followsVersion: Long,
        val ver: Int,
        val refresh: Int,
        val filter: FeedFilter,
    ) {
        val subscriptionIdentity: SubscriptionIdentity
            get() = SubscriptionIdentity(
                type = type,
                followsVersion = followsVersion,
                ver = ver,
                refresh = refresh,
                enabledKinds = filter.enabledKinds,
                sinceHours = filter.sinceHours,
            )
    }

    private data class SubscriptionIdentity(
        val type: FeedType,
        val followsVersion: Long,
        val ver: Int,
        val refresh: Int,
        val enabledKinds: List<Int>,
        val sinceHours: Int?,
    )

    private data class ActivitySweepKey(
        val filter: FeedFilter,
        val ids: List<String>,
    )

    private companion object {
        const val FEED_STATE_KEY = "feed_session"
        const val FEED_JSON_KEY = "json"
        const val WARM_ZONE_ABOVE = 10
        const val WARM_ZONE_BELOW = 50
        /** Churny feeds (Global, SingleRelay) — narrower warm zone to reduce speculative fetches. */
        const val WARM_ZONE_BELOW_CHURNY = 30
        const val ASSET_WARM_ABOVE = com.unsilence.app.ui.shared.DISPLAY_WINDOW_ABOVE
        const val ASSET_WARM_LOOKAHEAD = 12
        const val ASSET_WARM_LOOKAHEAD_CHURNY = 8
        const val ASSET_WARM_MAX_ROWS = 16
        const val ASSET_WARM_IMAGE_CAP = 4
        const val ASSET_WARM_OG_CAP = 4
        /** Preserve the existing media-dimension warm-up independently of engagement. */
        const val MEDIA_VIEWPORT_SIZE = 8
        const val ACTIVITY_SWEEP_CANDIDATE_LIMIT = 150
        const val TRUSTED_SWEEP_CANDIDATE_LIMIT = 150
        /** Debounce window — collapses frantic mashing, not deliberate retries. */
        const val REFRESH_DEBOUNCE_MS = 1_500L
        /** Retain synthesized rows across slice swaps (pull-refresh, feed switch) so they hit
         *  instead of re-synthesizing. Covers the EVENTS_CAP window with headroom. */
        const val FEED_ROW_CACHE_SIZE = 1000
    }
}

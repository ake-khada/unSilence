package com.unsilence.app.ui.feed

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.repository.RelayPublishOutcome
import com.unsilence.app.data.repository.awaitPublishOutcome
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.settings.SettingsStore
import com.unsilence.app.data.memory.CustomEmoji
import com.unsilence.app.data.memory.EventEntity
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.SnapshotScheduler
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.relay.GLOBAL_RELAY_URLS
import com.unsilence.app.data.relay.CardHydrator
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.recipientPublishRelays
import com.unsilence.app.data.relay.normalizeRelayUrl
import com.unsilence.app.data.relay.OgFetcher
import com.unsilence.app.data.relay.toEventJson
import com.unsilence.app.data.relay.OgMetadata
import com.unsilence.app.data.relay.ProfilePipeline
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.boundedSeenRelayHints
import com.unsilence.app.data.relay.bridgeFallbackRelayTargets
import com.unsilence.app.data.relay.wotSubjectsForFeedRows
import com.unsilence.app.data.model.eventAddressableCoordinate
import com.unsilence.app.data.model.ReportType
import com.unsilence.app.data.repository.MuteListRepository
import com.unsilence.app.data.repository.MuteResult
import com.unsilence.app.data.repository.ReportRepository
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.ui.shared.relayProvenanceItems
import java.util.concurrent.ConcurrentHashMap
import com.unsilence.app.data.wallet.NwcManager
import com.unsilence.app.data.wallet.WalletPaymentPendingException
import com.unsilence.app.data.wallet.ZapRepository
import com.unsilence.app.data.wallet.ZapRequest
import com.unsilence.app.data.wallet.ZapPreferencesStore
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip18Reposts.RepostEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import javax.inject.Inject

private const val CARD_WINDOW_WARM_ABOVE = com.unsilence.app.ui.shared.DISPLAY_WINDOW_ABOVE
private const val CARD_WINDOW_WARM_LOOKAHEAD = 12
private const val CARD_WINDOW_WARM_MAX_ROWS = 18
private const val CARD_WINDOW_IMAGE_CAP = 4
private const val CARD_WINDOW_OG_CAP = 4
private const val CARD_WINDOW_VIDEO_THUMB_CAP = 8
private const val CARD_WINDOW_PROFILE_CAP = 16
private const val CARD_WINDOW_REFERENCE_CAP = 4
private const val CARD_WINDOW_ARTICLE_CAP = 2
private const val CARD_WINDOW_ENGAGEMENT_LOOKAHEAD = com.unsilence.app.data.relay.ENGAGEMENT_LOOKAHEAD
private const val CARD_WINDOW_ENGAGEMENT_DEBOUNCE_MS = 250L
private const val ENGAGEMENT_PUBLISH_MAX_OWN_WRITE = 4
private const val ENGAGEMENT_PUBLISH_MAX_AUTHOR_READ = 4
private const val ENGAGEMENT_PUBLISH_MAX_RELAYS = 8
private const val ZAP_REQUEST_MAX_RELAYS = 6
private const val ZAP_REQUEST_MAX_AUTHOR_WRITE_RELAYS = 4
private const val ZAP_REQUEST_MAX_OWN_READ_RELAYS = 2
private const val ZAP_REQUEST_MAX_SOURCE_RELAYS = 2
private const val ZAP_REQUEST_MAX_HINT_RELAYS = 1
internal const val ENGAGEMENT_ACK_TIMEOUT_MS = 6_000L

data class EngagementActionState(val confirmed: Set<String> = emptySet(), val pending: Set<String> = emptySet())

private enum class EngagementChange(val label: String, val missingOriginal: String? = null, val successNotice: String? = null) {
    Reaction("Reaction"),
    Vote("Vote", successNotice = "Vote confirmed"),
    Unlike("Reaction removal", "Unlike failed — original reaction not found"),
    Boost("Boost", "Repost failed — original note not found", "Boosted"),
    UndoBoost("Boost removal", "Unboost failed — original repost not found", "Boost removed"),
}

private const val POLL_RESPONSE_REFRESH_MS = 60_000L

/**
 * Shared ViewModel for note actions (react, repost) that works across FeedScreen and ThreadScreen.
 * Scoped to the Activity, so a single instance is shared by all NoteCard composables.
 */
@HiltViewModel
class NoteActionsViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val initGate: InitGate,
    private val signingManager: SigningManager,
    private val relayPool: RelayPool,
    private val relayPreferencesStore: RelayPreferencesStore,
    private val profilePipeline: ProfilePipeline,
    private val eventReferenceResolver: EventReferenceResolver,
    private val userRepository: UserRepository,
    private val memoryEventStore: MemoryEventStore,
    private val cardHydrator: CardHydrator,
    private val wotHydrationCoalescer: WotHydrationCoalescer,
    private val snapshotScheduler: SnapshotScheduler,
    private val ogFetcher: OgFetcher,
    private val nwcManager: NwcManager,
    private val zapRepository: ZapRepository,
    private val zapPreferencesStore: ZapPreferencesStore,
    private val settingsStore: SettingsStore,
    private val muteListRepository: MuteListRepository,
    private val reportRepository: ReportRepository,
    val sharedPlayerHolder: SharedPlayerHolder,
    val videoThumbnailCache: VideoThumbnailCache,
    val imageDimensionCache: ImageDimensionCache,
) : ViewModel() {

    private val pubkeyHex: String? = keyManager.getPublicKeyHex()
    val currentPubkey: String? get() = pubkeyHex
    val zapPreferences = zapPreferencesStore.state

    init {
        viewModelScope.launch { settingsStore.initialize() }
    }

    /** Shared wallet changes update every action surface, independently of navigation callbacks. */
    var isNwcConfigured by mutableStateOf(nwcManager.walletState.value.isConfigured)
        private set

    init {
        viewModelScope.launch {
            nwcManager.walletState.collect { isNwcConfigured = it.isConfigured }
        }
    }

    /** MES sidecar cache lookup — pre-computed at EventProcessor insert time. */
    fun getVideoRenderModels(eventId: String) = memoryEventStore.getVideoRenderModels(eventId)

    /** MES sidecar cache lookup — image aspect ratios from imeta dims at insert time. */
    fun getImetaImageDims(eventId: String) = memoryEventStore.getImetaImageDims(eventId)

    /** MES sidecar cache lookup — pre-parsed EventModel for rendering. */
    fun getEventModel(eventId: String) = memoryEventStore.getOrParseEventModel(eventId)

    /** Live row for a quoted long-form coordinate. */
    fun articleRowFlow(coord: String): Flow<FeedRow?> = memoryEventStore.articleRowByCoordFlow(coord)

    /** Exact cached event identity, including repost envelopes; no navigation-time network fetch. */
    fun eventRowFlow(eventId: String): Flow<FeedRow?> = memoryEventStore.eventEntityFlow(eventId)
        .map { memoryEventStore.feedRowsByIds(setOf(eventId)).firstOrNull() }
        .flowOn(Dispatchers.Default)

    /**
     * Resolve a quoted long-form through its author relays and configured indexers.
     * This is fire-and-forget so composition observes [articleRowFlow] rather than
     * holding UI state around a network request.
     */
    fun ensureArticle(coord: String, author: String, dTag: String, hints: List<String>) {
        if (memoryEventStore.articleRowByCoord(coord) != null) return
        viewModelScope.launch {
            val relays = buildSet {
                addAll(hints)
                addAll(memoryEventStore.lookupWriteRelaysFor(author))
                addAll(relayPreferencesStore.indexerRelayUrlsSnapshot())
            }.toList()
            relayPool.fetchArticleByCoord(relays, author, dTag)
            if (memoryEventStore.articleRowByCoord(coord) == null) {
                val bridgeTargets = bridgeFallbackRelayTargets(relays)
                if (bridgeTargets.isNotEmpty()) {
                    relayPool.fetchArticleByCoord(bridgeTargets, author, dTag)
                }
            }
        }
    }

    /** Hydrate a resolved top-level article, subject to shared freshness/backoff. */
    fun hydrateEngagement(rows: List<FeedRow>) {
        if (rows.isEmpty()) return
        cardHydrator.hydrateEngagement(rows, 0, rows.lastIndex)
    }

    val engagementRetryRevision = cardHydrator.engagementRetryRevision

    /** Read at action-sheet open so relay observations that arrived after card creation are included. */
    fun relayProvenance(eventId: String) = relayProvenanceItems(
        relays = memoryEventStore.getNostrEvent(eventId)?.relaysSeen?.toList().orEmpty(),
        iconUrlFor = { url -> memoryEventStore.getRelayHealth(url)?.iconUrl },
    )

    /**
     * CACHE-ONLY EventModel lookup (no parse). Returns null if the model has not
     * already been parsed. Safe to call per-row on the UI path — unlike
     * [getEventModel], it never triggers ContentParser on the composition thread.
     * Used by VideoPlaybackScope to discover quote-only video rows.
     */
    fun getCachedEventModel(eventId: String) = memoryEventStore.getEventModel(eventId)

    /** Cache-only trusted event metadata, including the upstream content-warning flag. */
    fun getCachedEvent(eventId: String) = memoryEventStore.getEventEntity(eventId)

    fun pollResponsesFlow(pollId: String): Flow<List<NostrEvent>> =
        memoryEventStore.pollResponsesFlow(pollId)

    private val pendingVoteChoices = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val pendingVotes = pendingVoteChoices.asStateFlow()

    private val pollResponsesFetchedAt = ConcurrentHashMap<String, Long>()

    fun loadPollResponses(pollId: String, relays: List<String>, endsAt: Long?) {
        val targets = relays.mapNotNull(::normalizeRelayUrl).distinct().take(6)
        if (targets.isEmpty()) return
        val now = System.currentTimeMillis()
        val previous = pollResponsesFetchedAt[pollId]
        if (previous != null && now - previous < POLL_RESPONSE_REFRESH_MS) return
        pollResponsesFetchedAt[pollId] = now
        relayPool.fetchPollResponses(pollId, targets, endsAt)
    }

    fun votePoll(
        pollId: String,
        pollAuthorPubkey: String,
        selectedOptionIds: Set<String>,
        validOptionIds: Set<String>,
        multipleChoice: Boolean,
        responseRelays: List<String>,
        endsAt: Long?,
    ) {
        val nowSeconds = System.currentTimeMillis() / 1000L
        if (endsAt != null && nowSeconds > endsAt) {
            _actionError.tryEmit("This poll has ended")
            return
        }
        val tags = buildPollResponseTags(pollId, selectedOptionIds, validOptionIds, multipleChoice)
        if (tags.size < 2) return
        val choices = tags.drop(1).mapTo(linkedSetOf()) { it[1] }
        publishEngagement(pollId, pollAuthorPubkey, pendingVoteChoices, choices, EngagementChange.Vote,
            responseRelays = responseRelays,
        ) { _, _ ->
            EventTemplate<Event>(createdAt = nowSeconds, kind = 1018, tags = tags, content = "")
        }
    }

    fun votePoll(request: PollVoteRequest) = votePoll(
        pollId = request.pollId,
        pollAuthorPubkey = request.pollAuthorPubkey,
        selectedOptionIds = request.selectedOptionIds,
        validOptionIds = request.validOptionIds,
        multipleChoice = request.multipleChoice,
        responseRelays = request.responseRelays,
        endsAt = request.endsAt,
    )

    /**
     * Shared pre-viewport card warm path for non-feed surfaces that still render
     * through EventCard/eventFeedItems: profile timelines, search results,
     * threads, article comments, nested reposts/quotes, and longform embeds.
     *
     * The feed ViewModel has its own high-frequency lane because it owns the
     * subscription window. Other screens call this from LazyList viewport samples.
     */
    internal fun warmCardWindow(
        displayWindowReporter: com.unsilence.app.ui.shared.DisplayWindowReporter,
        rows: List<FeedRow>,
        first: Int,
        last: Int,
        cardWidthPx: Int,
        hydrateEngagement: Boolean = true,
        maxRows: Int = CARD_WINDOW_WARM_MAX_ROWS,
        visibleIds: Set<String>? = null,
        contextRows: List<FeedRow> = emptyList(),
    ) {
        val displayed = visibleIds ?: if (rows.isEmpty()) emptySet() else
            rows.subList(first.coerceIn(0, rows.lastIndex), last.coerceIn(first.coerceIn(0, rows.lastIndex), rows.lastIndex) + 1)
                .mapTo(HashSet()) { it.id }
        if (!displayWindowReporter.prepareWarmWindow(rows, first, last, displayed, cardWidthPx, contextRows)) return
        val safeFirst = first.coerceIn(0, rows.lastIndex)
        val safeLast = last.coerceAtLeast(safeFirst).coerceAtMost(rows.lastIndex)
        val warmStart = (safeFirst - CARD_WINDOW_WARM_ABOVE).coerceAtLeast(0)
        val warmEnd = (safeLast + 1 + CARD_WINDOW_WARM_LOOKAHEAD).coerceAtMost(rows.size)
        if (warmStart >= warmEnd) return

        val key = CardWindowWarmKey(
            rowCount = rows.size,
            first = warmStart,
            last = warmEnd - 1,
            firstId = rows[warmStart].id,
            lastId = rows[warmEnd - 1].id,
            cardWidthPx = cardWidthPx,
            hydrateEngagement = hydrateEngagement,
        )
        val sameWindow = key == lastCardWindowWarmKey
        val retryRevision = engagementRetryRevision.value
        val previousHydration = lastCardWindowHydration
        val needsEngagement = hydrateEngagement && (
            previousHydration?.window != key || previousHydration.revision != retryRevision ||
                previousHydration.job.isCancelled
            )
        if (sameWindow && !needsEngagement) return
        lastCardWindowWarmKey = key

        if (!sameWindow) {
            val visibleEnd = (safeLast + 1).coerceAtMost(warmEnd)
            val warmRows = buildList {
                addAll(rows.subList(safeFirst, visibleEnd))
                if (warmStart < safeFirst) addAll(rows.subList(warmStart, safeFirst))
                if (visibleEnd < warmEnd) addAll(rows.subList(visibleEnd, warmEnd))
            }
            viewModelScope.launch(Dispatchers.Default) {
                // Search (and other non-feed surfaces) reaches this from Main.
                // Fill the shared trusted-model cache once, within the existing
                // asset budget, instead of reparsing uncached bodies on Main.
                val boundedRows = warmRows.take(maxRows.coerceAtLeast(0))
                for (row in boundedRows) {
                    currentCoroutineContext().ensureActive()
                    memoryEventStore.getOrParseEventModel(row.id)
                }
                wotHydrationCoalescer.requestHydration(
                    wotSubjectsForFeedRows(
                        boundedRows,
                        cachedModelProvider = memoryEventStore::getEventModel,
                    )
                )
                cardHydrator.warmUpcomingAssets(
                    events = warmRows,
                    cardWidthPx = cardWidthPx,
                    maxRows = maxRows,
                    maxImagePrefetches = CARD_WINDOW_IMAGE_CAP,
                    maxOgFetches = CARD_WINDOW_OG_CAP,
                    maxVideoThumbnails = CARD_WINDOW_VIDEO_THUMB_CAP,
                    maxProfileFetches = CARD_WINDOW_PROFILE_CAP,
                    maxReferenceFetches = CARD_WINDOW_REFERENCE_CAP,
                    maxArticleFetches = CARD_WINDOW_ARTICLE_CAP,
                )
            }
        }

        if (!needsEngagement) return
        val engagementEnd = (safeLast + 1 + CARD_WINDOW_ENGAGEMENT_LOOKAHEAD).coerceAtMost(rows.size)
        if (safeFirst >= engagementEnd) return
        val engagementRows = rows.subList(safeFirst, engagementEnd).toList()
        val viewportIds = engagementRows.map { it.id }.toSet()
        previousHydration?.job?.cancel()
        val job = viewModelScope.launch(Dispatchers.Default) {
            delay(CARD_WINDOW_ENGAGEMENT_DEBOUNCE_MS)
            cardHydrator.hydrateVisibleCards(engagementRows, viewportIds = viewportIds)
        }
        // Only actual engagement work owns this revision. Asset-only calls cannot
        // consume it, and a cancelled debounce never counts as completed hydration.
        lastCardWindowHydration = CardWindowHydration(key, retryRevision, job)
    }

    private data class CardWindowWarmKey(
        val rowCount: Int,
        val first: Int,
        val last: Int,
        val firstId: String,
        val lastId: String,
        val cardWidthPx: Int,
        val hydrateEngagement: Boolean,
    )

    private var lastCardWindowWarmKey: CardWindowWarmKey? = null
    private data class CardWindowHydration(val window: CardWindowWarmKey, val revision: Long, val job: Job)
    private var lastCardWindowHydration: CardWindowHydration? = null

    // ── Custom emoji picker data ─────────────────────────────────────────────

    /** All resolved custom emoji for the logged-in user (inline + subscribed sets). */
    fun getSubscribedEmojis(): List<CustomEmoji> =
        pubkeyHex?.let { memoryEventStore.resolvedEmojisFor(it) } ?: emptyList()

    /** Emojis grouped by set name — for category-headed picker rendering. */
    fun getSubscribedEmojisBySet(): List<Pair<String, List<CustomEmoji>>> =
        pubkeyHex?.let { memoryEventStore.resolvedEmojisBySet(it) } ?: emptyList()

    /** Pinned emoji shortcodes (DataStore-backed). */
    val pinnedEmojiShortcodes: StateFlow<Set<String>> = settingsStore.pinnedEmojiShortcodes

    /** Reacts to both pin changes and late kind-30030/10030 emoji-set hydration. */
    val pinnedEmojis: StateFlow<List<CustomEmoji>> = pubkeyHex?.let { pk ->
        pinnedEmojisFlow(
            pinnedShortcodes = settingsStore.pinnedEmojiShortcodes,
            resolvedEmojis = memoryEventStore.resolvedEmojisFlow(pk),
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    } ?: MutableStateFlow(emptyList())

    /** Toggle pin state for a shortcode. */
    fun togglePinnedEmoji(shortcode: String) {
        viewModelScope.launch {
            val current = settingsStore.pinnedEmojiShortcodes.value
            val updated = if (shortcode in current) current - shortcode else current + shortcode
            settingsStore.setPinnedEmojiShortcodes(updated)
        }
    }

    /**
     * Set of event IDs the current user has reacted to.
     * MES re-emits via _actionSignal on every kind-7 insert.
     */
    private val pendingReactionIds = MutableStateFlow<Map<String, Unit>>(emptyMap())
    val reactions: StateFlow<EngagementActionState> = pubkeyHex?.let { owner ->
        combine(memoryEventStore.reactedEventIdsFlow(owner), pendingReactionIds) { confirmed, pending ->
            EngagementActionState(confirmed, pending.keys)
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EngagementActionState())
    } ?: MutableStateFlow(EngagementActionState())

    /**
     * Set of event IDs the current user has reposted.
     * MES re-emits via _actionSignal on every kind-6 insert.
     */
    private val pendingRepostIds = MutableStateFlow<Map<String, Unit>>(emptyMap())
    val reposts: StateFlow<EngagementActionState> = pubkeyHex?.let { owner ->
        combine(memoryEventStore.repostedEventIdsFlow(owner), pendingRepostIds) { confirmed, pending ->
            EngagementActionState(confirmed, pending.keys)
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EngagementActionState())
    } ?: MutableStateFlow(EngagementActionState())

    /** Emitted when react / repost signing fails — screens collect and show a snackbar. */
    private val _actionError = MutableSharedFlow<String>(extraBufferCapacity = 10)
    val actionError: SharedFlow<String> = _actionError.asSharedFlow()

    /** Optimistic sats: per-event amount to add on top of MES zapTotalSats. */
    private val _optimisticZapSats = MutableStateFlow<Map<String, Long>>(emptyMap())
    val optimisticZapSats: StateFlow<Map<String, Long>> = _optimisticZapSats.asStateFlow()

    /** Event IDs currently being zapped (payment in flight). */
    private val _zapLoading = MutableStateFlow<Set<String>>(emptySet())
    val zapLoading: StateFlow<Set<String>> = _zapLoading.asStateFlow()

    /** Zap results: eventId → success(amountSats) or failure. */
    private val _zapResult = MutableSharedFlow<Pair<String, Result<Long>>>(extraBufferCapacity = 10)

    // Ephemeral, no replay: returning to a card/background resume must not buzz
    // for an old action. One root UI collector handles all visible destinations.
    private val _actionConfirmed = MutableSharedFlow<String?>(extraBufferCapacity = 10)
    val actionConfirmed: SharedFlow<String?> = _actionConfirmed.asSharedFlow()

    /**
     * Most recent zap result, lifted to screen-level observation.
     * Cards key their flash effect on this value instead of each collecting the SharedFlow.
     * The [tick] field ensures distinct emissions even if the same note is zapped twice.
     */
    @androidx.compose.runtime.Immutable
    data class ZapFlashState(val noteId: String, val success: Boolean, val message: String? = null, val tick: Long = System.nanoTime())

    private val _zapFlashState = MutableStateFlow<ZapFlashState?>(null)
    val zapFlashState: StateFlow<ZapFlashState?> = _zapFlashState.asStateFlow()

    init {
        viewModelScope.launch {
            _zapResult.collect { (id, result) ->
                if (result.isSuccess) {
                    _actionConfirmed.tryEmit(null)
                    _zapFlashState.value = ZapFlashState(
                        noteId = id,
                        success = true,
                    )
                } else {
                    val error = result.exceptionOrNull()
                    val message = if (error is WalletPaymentPendingException) {
                        error.message ?: "Wallet has not confirmed this zap yet"
                    } else {
                        "Zap failed: ${error?.message ?: "unknown error"}"
                    }
                    _actionError.emit(message)
                }
            }
        }
    }

    /**
     * Set of event IDs the current user has zapped.
     * MES re-emits via _actionSignal on every kind-9734 insert.
     */
    val zappedEventIds: StateFlow<Set<String>> =
        pubkeyHex?.let { pk ->
            memoryEventStore.zappedEventIdsFlow(pk)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
        } ?: MutableStateFlow(emptySet())

    // ── Public actions ────────────────────────────────────────────────────────

    /** Own outbox plus target-author inbox relays for engagement publishes. */
    private fun engagementTargets(targetAuthor: String): List<String> {
        val own = pubkeyHex
        return engagementPublishRelays(
            ownWrite         = own?.let { memoryEventStore.writeRelaysFor(it) } ?: emptyList(),
            targetAuthorRead = memoryEventStore.readRelaysFor(targetAuthor),
            blocked          = own?.let { memoryEventStore.getBlockedRelayUrls(it).toSet() } ?: emptySet(),
        ).ifEmpty { GLOBAL_RELAY_URLS }
    }

    /** Reach the original event's own-write and bounded recipient-read copies. */
    private fun ownEventDeletionTargets(original: NostrEvent): List<String> =
        originalEventDeletionRelays(
            original = original,
            ownWrite = memoryEventStore.writeRelaysFor(original.pubkey),
            cachedReadRelays = memoryEventStore::readRelaysFor,
            blocked = memoryEventStore.getBlockedRelayUrls(original.pubkey).toSet(),
        )

    /** Relay set for the NIP-57 zap-request ["relays", …] tag — where the wallet
     *  publishes the kind-9735 receipt. Mirrors the engagement READ path (target
     *  author WRITE + own READ + event seen/hints) so the receipt lands where the
     *  app actually fetches it; the inverse of [engagementTargets]. Falls back to
     *  GLOBAL only if empty. */
    private fun zapReceiptTargets(targetId: String, targetAuthor: String, fallbackHint: String?): List<String> {
        val own = pubkeyHex
        return zapReceiptRelays(
            targetAuthorWrite = memoryEventStore.writeRelaysFor(targetAuthor),
            ownRead           = own?.let { memoryEventStore.readRelaysFor(it) } ?: emptyList(),
            eventSeen         = memoryEventStore.getNostrEvent(targetId)?.relaysSeen?.toList() ?: emptyList(),
            relayHints        = memoryEventStore.relayHintsForEvent(targetId),
            fallbackHint      = fallbackHint,
            blocked           = own?.let { memoryEventStore.getBlockedRelayUrls(it).toSet() } ?: emptySet(),
            maxRelays         = ZAP_REQUEST_MAX_RELAYS,
            maxAuthorWrite    = ZAP_REQUEST_MAX_AUTHOR_WRITE_RELAYS,
            maxOwnRead        = ZAP_REQUEST_MAX_OWN_READ_RELAYS,
            maxSourceRelays   = ZAP_REQUEST_MAX_SOURCE_RELAYS,
            maxRelayHints     = ZAP_REQUEST_MAX_HINT_RELAYS,
        ).ifEmpty { GLOBAL_RELAY_URLS }
    }

    fun react(
        eventId: String,
        eventPubkey: String,
        emoji: String = "+",
        customEmojiUrl: String? = null,
    ) = publishEngagement(eventId, eventPubkey, pendingReactionIds, Unit, EngagementChange.Reaction,
        removal = {
            EngagementChange.Unlike.takeIf { emoji == "+" && customEmojiUrl == null && hasOwnReactionForTarget(eventId) }
        },
    ) { owner, action ->
        if (action == EngagementChange.Unlike) {
            ownReactionsForTarget(owner, eventId).takeIf { it.isNotEmpty() }?.let(::deletionTemplate)
        } else {
            val target = memoryEventStore.getNostrEvent(eventId)
            EventTemplate<Event>(
                createdAt = System.currentTimeMillis() / 1000L,
                kind = ReactionEvent.KIND,
                tags = buildReactionTags(eventId, eventPubkey, target?.kind,
                    target?.tags?.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1), emoji, customEmojiUrl),
                content = emoji,
            )
        }
    }

    fun repost(eventId: String, eventPubkey: String, eventRelayUrl: String) =
        publishEngagement(eventId, eventPubkey, pendingRepostIds, Unit, EngagementChange.Boost,
            removal = { EngagementChange.UndoBoost.takeIf { hasOwnRepostForTarget(eventId) } },
        ) { owner, action ->
            if (action == EngagementChange.UndoBoost) {
                ownRepostsForTarget(owner, eventId).takeIf { it.isNotEmpty() }?.let(::deletionTemplate)
            } else {
                repostTemplate(eventId, eventPubkey, eventRelayUrl)
            }
        }

    private fun repostTemplate(eventId: String, eventPubkey: String, eventRelayUrl: String): EventTemplate<out Event>? {
        val original = memoryEventStore.getNostrEvent(eventId) ?: return null
        val originalJson = nostrEventToJson(original)
        // Prefer a relay the original was seen on — the passed eventRelayUrl may be
        // the repost-wrapper row's relay, not the original's.
        val relayHint = original.relaysSeen.firstOrNull { it.isNotBlank() }
            ?: original.relayUrl.takeIf { it.isNotBlank() }
            ?: eventRelayUrl

        // NIP-18 kind + tags (pure, unit-tested in buildRepostDescriptor).
        val dTag = original.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.getOrNull(1)
        val desc = buildRepostDescriptor(
            targetId = eventId,
            targetPubkey = eventPubkey,
            targetKind = original.kind,
            targetDTag = dTag,
            relayHint = relayHint,
        )
        val now = System.currentTimeMillis() / 1000L
        return if (desc.kind == RepostEvent.KIND) {
            EventTemplate<RepostEvent>(now, desc.kind, desc.tags, originalJson)
        } else {
            EventTemplate<Event>(now, desc.kind, desc.tags, originalJson)
        }
    }

    private fun <T> publishEngagement(
        eventId: String,
        eventPubkey: String,
        pending: MutableStateFlow<Map<String, T>>,
        pendingValue: T,
        addition: EngagementChange,
        removal: () -> EngagementChange? = { null },
        responseRelays: List<String> = emptyList(),
        prepare: (String, EngagementChange) -> EventTemplate<out Event>?,
    ) {
        val owner = pubkeyHex ?: return
        val session = initGate.currentSession
        if (!initGate.isCurrent(session, owner)) return
        val previous = pending.getAndUpdate { current ->
            if (eventId in current) current else current + (eventId to pendingValue)
        }
        if (eventId in previous) return
        viewModelScope.launch(Dispatchers.IO) {
            var action = addition
            var queued = false
            fun canSend() = initGate.isCurrent(session, owner) && keyManager.getPublicKeyHex() == owner
            fun ifOwner(block: () -> Unit) = initGate.ifCurrent(session, owner) {
                if (keyManager.getPublicKeyHex() == owner) block()
            }
            try {
                action = removal() ?: addition
                val template = prepare(owner, action)
                if (template == null) {
                    ifOwner { _actionError.tryEmit(action.missingOriginal ?: "${action.label} not sent") }
                    return@launch
                }
                val signed = signingManager.sign(template, expectedPubkey = owner)
                if (signed == null) {
                    ifOwner { _actionError.tryEmit("${action.label} not signed") }
                    return@launch
                }
                if (!canSend()) return@launch
                val blocked = memoryEventStore.getBlockedRelayUrls(owner).mapNotNull(::normalizeRelayUrl).toSet()
                val declared = responseRelays.asSequence().mapNotNull(::normalizeRelayUrl).distinct().take(6).toSet()
                val targets = declared.ifEmpty { engagementTargets(eventPubkey).mapNotNull(::normalizeRelayUrl).toSet() } - blocked
                val outcome = awaitPublishOutcome(
                    targetRelays = targets,
                    timeoutMs = ENGAGEMENT_ACK_TIMEOUT_MS,
                    register = { callback -> relayPool.registerPublishCallback(signed.id, callback) },
                    unregister = { relayPool.unregisterPublishCallback(signed.id) },
                    dispatch = {
                        relayPool.publish(toEventJson(signed), targets.toList(), ::canSend).also { queued = it.isNotEmpty() }
                    },
                )
                ifOwner {
                    when (outcome) {
                        RelayPublishOutcome.Accepted -> {
                            val rootId = eventId.takeIf { action == EngagementChange.Boost || action == EngagementChange.Vote }
                            memoryEventStore.insert(signedEventToNostrEvent(signed, rootId))
                            snapshotScheduler.scheduleImmediate()
                            _actionConfirmed.tryEmit(action.successNotice)
                        }
                        RelayPublishOutcome.NotSent -> _actionError.tryEmit("${action.label} not sent")
                        RelayPublishOutcome.Rejected -> _actionError.tryEmit("${action.label} rejected")
                        RelayPublishOutcome.Unconfirmed -> _actionError.tryEmit("${action.label} unconfirmed")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ifOwner { _actionError.tryEmit(if (queued) "${action.label} unconfirmed" else "${action.label} not sent") }
            } finally {
                pending.update { it - eventId }
            }
        }
    }

    fun isOwnPubkey(pubkey: String): Boolean = pubkeyHex == pubkey

    suspend fun muteUser(pubkey: String): MuteResult = muteListRepository.muteUser(pubkey)

    fun reportEvent(eventId: String, authorPubkey: String, type: ReportType) {
        reportRepository.reportEvent(eventId, authorPubkey, type)
    }

    fun deleteEvent(eventId: String, eventPubkey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val own = pubkeyHex
            if (own == null || own != eventPubkey) {
                _actionError.tryEmit("Delete failed — only your own events can be deleted")
                return@launch
            }
            val original = memoryEventStore.getNostrEvent(eventId)
            if (original == null) {
                _actionError.tryEmit("Delete failed — event not found")
                return@launch
            }
            if (original.pubkey != own) {
                _actionError.tryEmit("Delete failed — event author mismatch")
                return@launch
            }
            publishDeletionRequest(
                deletedEvents = listOf(original),
                relayTargets = ownEventDeletionTargets(original),
                signingError = "Delete failed — signing rejected (check Amber permissions)",
            )
        }
    }

    private fun ownReactionsForTarget(owner: String, eventId: String): List<NostrEvent> =
        listOfNotNull(eventId, memoryEventStore.articleCoordForEvent(eventId)).distinct()
            .flatMap { memoryEventStore.reactionEventIdsForTarget(owner, it) }
            .distinct()
            .mapNotNull(memoryEventStore::getNostrEvent)
            .filter { it.pubkey == owner && it.kind == ReactionEvent.KIND }

    private fun hasOwnReactionForTarget(eventId: String): Boolean {
        val own = pubkeyHex ?: return false
        val targetKeys = listOfNotNull(eventId, memoryEventStore.articleCoordForEvent(eventId)).distinct()
        return targetKeys.any { memoryEventStore.reactionEventIdsForTarget(own, it).isNotEmpty() }
    }

    private fun ownRepostsForTarget(owner: String, eventId: String): List<NostrEvent> {
        val targetKeys = listOfNotNull(eventId, memoryEventStore.articleCoordForEvent(eventId)).distinct()
        return targetKeys
            .flatMap { memoryEventStore.repostEventIdsForTarget(owner, it) }
            .distinct()
            .mapNotNull { memoryEventStore.getNostrEvent(it) }
            .filter { it.pubkey == owner && (it.kind == RepostEvent.KIND || it.kind == 16) }
    }

    private fun hasOwnRepostForTarget(eventId: String): Boolean {
        val own = pubkeyHex ?: return false
        if (eventId in reposts.value.confirmed) return true
        val targetKeys = listOfNotNull(eventId, memoryEventStore.articleCoordForEvent(eventId)).distinct()
        return targetKeys.any { memoryEventStore.repostEventIdsForTarget(own, it).isNotEmpty() }
    }

    private fun deletionTemplate(events: List<NostrEvent>) = EventTemplate<Event>(
        createdAt = System.currentTimeMillis() / 1000L,
        kind = 5,
        tags = buildDeletionRequestTags(events),
        content = "",
    )

    private suspend fun publishDeletionRequest(
        deletedEvents: List<NostrEvent>,
        relayTargets: List<String>,
        signingError: String,
    ) {
        if (deletedEvents.isEmpty()) return
        val signed = signingManager.sign(deletionTemplate(deletedEvents)) ?: run {
            _actionError.tryEmit(signingError)
            return
        }

        memoryEventStore.insert(signedEventToNostrEvent(signed))
        snapshotScheduler.scheduleImmediate()
        relayPool.publish(toEventJson(signed), relayTargets)
    }

    fun zap(eventId: String, eventPubkey: String, relayUrl: String, request: ZapRequest) {
        if (eventId in _zapLoading.value) return
        val amountSats = request.amountSats
        _zapLoading.value = _zapLoading.value + eventId
        viewModelScope.launch(Dispatchers.IO) {
            // Outbox-targeted zap receipt: the wallet publishes the kind-9735 to the
            // zap-request ["relays", …] tag, so it must point at the engagement READ
            // path (recipient WRITE + own READ + event relays) — NOT the engagement
            // publish path (own write + recipient read) used for reactions/reposts.
            // Otherwise the receipt lands where this app never fetches it and the sats
            // count never updates.
            val zapTargets = zapReceiptTargets(eventId, eventPubkey, relayUrl)
            val result = zapRepository.zap(eventId, eventPubkey, relayUrl, request, zapTargets)
            if (result.isSuccess) {
                val signed = result.getOrThrow()
                // Optimistic insert → MES actor-index updates → zappedEventIdsFlow re-emits
                // Icon lights up immediately; sats display waits for a kind-9735 receipt
                // that passes the receipt-authority, request-signature, and amount gates.
                val nostrEvent = signedEventToNostrEvent(signed, rootId = eventId)
                // Private zaps are signed by a one-shot anon keypair. Override pubkey
                // to own so MES actor indexes correctly track "has zapped" state.
                val toInsert = if (request.isPrivate && pubkeyHex != null)
                    nostrEvent.copy(pubkey = pubkeyHex)
                else nostrEvent
                memoryEventStore.insert(toInsert)
                // Optimistic drawer chip — shows immediately before kind-9735 arrives.
                if (pubkeyHex != null) {
                    memoryEventStore.addOptimisticZapDetail(
                        eventId, pubkeyHex, amountSats, request.message,
                    )
                }
                // A private zap is anon-signed, so its kind-9735 receipt carries the
                // anon pubkey (== signed.pubKey), not ours. Register it so MES promotes
                // that receipt's drawer row → own (collapsing it against the optimistic
                // own row); also reconciles a receipt that already arrived. Sender-local.
                if (request.isPrivate && pubkeyHex != null && signed.pubKey != pubkeyHex) {
                    memoryEventStore.registerPendingPrivateZap(eventId, signed.pubKey)
                }
                snapshotScheduler.scheduleImmediate()
            }
            withContext(Dispatchers.Main) {
                _zapLoading.value = _zapLoading.value - eventId
                if (result.isSuccess) {
                    // Optimistic sats overlay — instant display until an authenticated
                    // kind-9735 receipt lands. At that point
                    // clearOptimisticOnReceipt removes the overlay so there's no double-count.
                    _optimisticZapSats.value = _optimisticZapSats.value +
                        (eventId to ((_optimisticZapSats.value[eventId] ?: 0L) + amountSats))
                    clearOptimisticOnReceipt(eventId)
                    _zapResult.emit(eventId to Result.success(amountSats))
                } else {
                    _zapResult.emit(eventId to Result.failure(
                        result.exceptionOrNull() ?: Exception("Zap failed")
                    ))
                }
            }
        }
    }

    /** In-flight receipt waiters keyed by eventId — re-zapping the same note
     *  cancels the previous waiter instead of leaking a suspended coroutine. */
    private val optimisticClearJobs = ConcurrentHashMap<String, Job>()

    /**
     * Auto-clear the optimistic sats overlay for [eventId] once OUR own kind-9735
     * receipt arrives. Identity-based: fires only for our own zap (public sender ==
     * own, or a private zap promoted anon→own in MES), so someone else's zap on the
     * same post doesn't clear our overlay.
     *
     * Race-safe SUBSCRIBE-THEN-CHECK: ownZapReceivedFlow is a replay-0 SharedFlow, so
     * a receipt processed before we subscribe would be missed. We start collecting
     * FIRST, then read the [hasOwnZapReceipt] state predicate — which reflects every
     * receipt processed up to that read. Anything in the gap is caught by the
     * already-active collector; the clear is idempotent so a double-fire is harmless.
     */
    private fun clearOptimisticOnReceipt(eventId: String) {
        optimisticClearJobs[eventId]?.cancel()
        val job = viewModelScope.launch {
            val collector = launch {
                memoryEventStore.ownZapReceivedFlow.first { it == eventId }
                _optimisticZapSats.value = _optimisticZapSats.value - eventId
            }
            // THEN check: a receipt seen before the collector subscribed is caught here.
            val already = withContext(Dispatchers.IO) { memoryEventStore.hasOwnZapReceipt(eventId) }
            if (already) {
                _optimisticZapSats.value = _optimisticZapSats.value - eventId
                collector.cancel()
            }
        }
        optimisticClearJobs[eventId] = job
        job.invokeOnCompletion { optimisticClearJobs.remove(eventId, job) }
    }

    /** Parse and persist a nostr+walletconnect:// URI. Returns true on success. */
    fun saveNwcUri(uri: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!nwcManager.save(uri, pubkeyHex)) _actionError.tryEmit("Couldn’t save the wallet connection.")
        }
    }

    // ── Lookups for NoteCard embedded content (mentions, quoted posts) ────────

    /**
     * Look up a profile by pubkey. Returns immediately if cached; otherwise
     * triggers a relay fetch and waits up to 5 seconds for the profile to
     * arrive via EventProcessor → MemoryEventStore.
     * Mirrors lookupEvent's fetch-then-wait pattern so embedded quote author
     * profiles resolve even when not pre-fetched by hydrateProfiles.
     */
    suspend fun lookupProfile(pubkey: String): UserEntity? {
        return lookupProfileWithHints(pubkey, emptyList())
    }

    suspend fun lookupProfileWithHints(
        pubkey: String,
        relayHints: List<String>,
    ): UserEntity? {
        val cached = memoryEventStore.getUserEntity(pubkey)
        if (cached != null && !cached.picture.isNullOrBlank()) return cached
        // Trigger profile fetch — fetchMissingProfiles pre-filters via
        // profileResolver.filterUnresolved() and has in-flight guards.
        val hints = boundedSeenRelayHints(
            seenRelays = relayHints,
            browseRelays = relayPool.activeFeedRelayHints(),
        )
        userRepository.fetchMissingProfiles(
            pubkeys = listOf(pubkey),
            relayHintsByPubkey = mapOf(pubkey to hints),
        )
        if (cached != null) {
            return withTimeoutOrNull(2_000L) {
                memoryEventStore.userEntityFlow(pubkey)
                    .filter { !it?.picture.isNullOrBlank() }
                    .first()
            } ?: cached
        }
        return withTimeoutOrNull(5_000L) {
            memoryEventStore.userEntityFlow(pubkey).filterNotNull().first()
        }
    }

    /** ID-only convenience path used by ordinary quotes and nevent references. */
    suspend fun lookupEvent(
        eventId: String,
        relayHints: List<String> = emptyList(),
        authorPubkey: String? = null,
    ): EventEntity? = lookupEvent(
        EventReferenceTarget(
            eventId = eventId,
            address = null,
            authorPubkey = authorPubkey,
            relayHints = relayHints,
        )
    )

    /**
     * Resolve a referenced event without treating an event-id miss as terminal for
     * addressable content. The exact-id phases stay batched in RelayPool; the address
     * phase selects the latest revision by coordinate.
     */
    suspend fun lookupEvent(target: EventReferenceTarget): EventEntity? =
        eventReferenceResolver.lookup(target)

    fun observeReference(target: EventReferenceTarget): Flow<ReferenceState<EventEntity>> =
        eventReferenceResolver.observe(target)

    suspend fun fetchOgMetadata(url: String): OgMetadata? =
        ogFetcher.fetch(url)

    fun hasCachedOgMetadata(url: String): Boolean =
        ogFetcher.hasCached(url)

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Reconstruct the original event's wire JSON from its stored EventEntity. */
    private fun entityToJson(entity: EventEntity): String = buildJsonObject {
        put("id",         entity.id)
        put("pubkey",     entity.pubkey)
        put("created_at", entity.createdAt)
        put("kind",       entity.kind)
        put("tags",       NostrJson.parseToJsonElement(entity.tags))
        put("content",    entity.content)
        put("sig",        entity.sig)
    }.toString()

    /** Reconstruct the original event's wire JSON from a stored NostrEvent (embedded
     *  in a repost's content so it renders without a refetch). */
    private fun nostrEventToJson(event: NostrEvent): String = buildJsonObject {
        put("id",         event.id)
        put("pubkey",     event.pubkey)
        put("created_at", event.createdAt)
        put("kind",       event.kind)
        put("tags", buildJsonArray {
            event.tags.forEach { tag ->
                add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } })
            }
        })
        put("content",    event.content)
        put("sig",        event.sig)
    }.toString()

    /**
     * Convert a signed Quartz event to the local store representation.
     * Parses NIP-10 e-tag threading to set rootId (used by repost + zap actor indexes).
     */
    private fun signedEventToNostrEvent(
        signed: Event,
        rootId: String? = null,
    ): NostrEvent {
        val tagsList = signed.tags.map { it.toList() }
        // If rootId not explicitly provided, try NIP-10 positional parse from e-tags
        val resolvedRootId = rootId ?: run {
            val eTags = tagsList.filter { it.size >= 2 && it[0] == "e" }
            when {
                eTags.isEmpty() -> null
                eTags.size == 1 -> eTags[0][1]
                else -> {
                    // Marker-based
                    eTags.firstOrNull { it.getOrNull(3) == "root" }?.get(1)
                    // Fallback: positional (first e-tag = root)
                        ?: eTags[0][1]
                }
            }
        }
        val now = System.currentTimeMillis()
        return NostrEvent(
            id = signed.id,
            pubkey = signed.pubKey,
            kind = signed.kind,
            content = signed.content,
            createdAt = signed.createdAt,
            tags = tagsList,
            sig = signed.sig,
            relayUrl = "",
            replyToId = null,
            rootId = resolvedRootId,
            hasContentWarning = false,
            contentWarningReason = null,
            firstSeenAt = now,
            relaysSeen = ConcurrentHashMap.newKeySet(),
        )
    }
}

internal fun buildPollResponseTags(
    pollId: String,
    selectedOptionIds: Set<String>,
    validOptionIds: Set<String>,
    multipleChoice: Boolean,
): Array<Array<String>> {
    val selected = selectedOptionIds.filter { it in validOptionIds }.sorted()
        .let { if (multipleChoice) it else it.take(1) }
    return buildList<Array<String>> {
        add(arrayOf("e", pollId))
        selected.forEach { add(arrayOf("response", it)) }
    }.toTypedArray()
}

/** NIP-25 reaction tags, including target kind and address when locally known. */
internal fun buildReactionTags(
    targetId: String,
    targetPubkey: String,
    targetKind: Int?,
    targetDTag: String?,
    emoji: String = "+",
    customEmojiUrl: String? = null,
): Array<Array<String>> = buildList {
    add(arrayOf("e", targetId))
    add(arrayOf("p", targetPubkey))
    targetKind?.let { kind ->
        add(arrayOf("k", kind.toString()))
        eventAddressableCoordinate(kind, targetPubkey, targetDTag)?.let { coordinate ->
            add(arrayOf("a", coordinate))
        }
    }
    if (customEmojiUrl != null) {
        add(arrayOf("emoji", emoji.removePrefix(":").removeSuffix(":"), customEmojiUrl))
    }
}.toTypedArray()

/** The repost kind + tags for a target, per NIP-18. Pure (unit-tested). */
internal data class RepostDescriptor(val kind: Int, val tags: Array<Array<String>>) {
    // data class with Array — equals/hashCode unused by callers/tests (we assert on
    // kind + tag contents directly), so the default reference-based ones are fine.
    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}

/** Routing uses original signed p tags; kind-5 tags remain only deletion references. */
internal fun originalEventDeletionRelays(
    original: NostrEvent,
    ownWrite: List<String>,
    cachedReadRelays: (String) -> List<String>,
    blocked: Set<String>,
): List<String> {
    val ownTargets = normalizedPublishRelays(ownWrite, blocked, Int.MAX_VALUE).ifEmpty { GLOBAL_RELAY_URLS }
    return recipientPublishRelays(ownTargets, original.pubkey, original.tags, cachedReadRelays, blocked)
}

internal fun buildDeletionRequestTags(events: List<NostrEvent>): Array<Array<String>> {
    val tags = mutableListOf<Array<String>>()
    events.distinctBy { it.id }.forEach { tags.add(arrayOf("e", it.id)) }
    events.map { it.kind }.distinct().forEach { tags.add(arrayOf("k", it.toString())) }
    events.mapNotNull { event ->
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.getOrNull(1)
        eventAddressableCoordinate(event.kind, event.pubkey, dTag)
    }
        .distinct()
        .forEach { tags.add(arrayOf("a", it)) }
    return tags.toTypedArray()
}

/**
 * NIP-18 repost descriptor:
 *  - kind-1 target → kind-6 note repost, tags e(id,relay) + p(author) + k("1").
 *  - any other kind → kind-16 generic repost, tags e + p + k(<originalKind>); an
 *    addressable target (has a non-blank d tag, e.g. 30023) also gets an
 *    a("<kind>:<pubkey>:<d>") coordinate. A non-note target without a d tag still
 *    publishes kind-16 with e/p/k (and the embedded JSON content), but no malformed a.
 */
internal fun buildRepostDescriptor(
    targetId: String,
    targetPubkey: String,
    targetKind: Int,
    targetDTag: String?,
    relayHint: String,
): RepostDescriptor {
    if (targetKind == 1) {
        return RepostDescriptor(
            kind = RepostEvent.KIND,
            tags = arrayOf(
                arrayOf("e", targetId, relayHint),
                arrayOf("p", targetPubkey),
                arrayOf("k", "1"),
            ),
        )
    }
    val tags = mutableListOf(
        arrayOf("e", targetId, relayHint),
        arrayOf("p", targetPubkey),
        arrayOf("k", targetKind.toString()),
    )
    if (!targetDTag.isNullOrBlank()) {
        tags.add(arrayOf("a", "$targetKind:$targetPubkey:$targetDTag", relayHint))
    }
    return RepostDescriptor(kind = 16, tags = tags.toTypedArray())
}

/**
 * Target relay set for publishing a reaction/repost: the user's own NIP-65 write
 * relays (their outbox) plus the target author's NIP-65 read relays (their inbox).
 * Both buckets are required for durable own-client state and recipient delivery.
 * Each bucket and the total are capped; event-seen relays and hints are deliberately
 * excluded because their speculative union caused unbounded, unconfigured fan-out.
 */
internal fun engagementPublishRelays(
    ownWrite: List<String>,
    targetAuthorRead: List<String>,
    blocked: Set<String>,
    maxOwnWrite: Int = ENGAGEMENT_PUBLISH_MAX_OWN_WRITE,
    maxAuthorRead: Int = ENGAGEMENT_PUBLISH_MAX_AUTHOR_READ,
    maxRelays: Int = ENGAGEMENT_PUBLISH_MAX_RELAYS,
): List<String> {
    if (maxRelays <= 0) return emptyList()
    val blockedNorm = blocked.mapNotNull { normalizeRelayUrl(it) }.toSet()
    val result = ArrayList<String>(maxRelays.coerceAtMost(8))

    fun append(urls: Iterable<String>, maxFromBucket: Int) {
        if (maxFromBucket <= 0 || result.size >= maxRelays) return
        var addedFromBucket = 0
        for (raw in urls) {
            if (addedFromBucket >= maxFromBucket || result.size >= maxRelays) break
            val normalized = normalizeRelayUrl(raw) ?: continue
            if (normalized in blockedNorm || normalized in result) continue
            result += normalized
            addedFromBucket++
        }
    }

    append(ownWrite, maxOwnWrite)
    append(targetAuthorRead, maxAuthorRead)
    return result
}

private fun normalizedPublishRelays(
    relayUrls: Iterable<String>,
    blocked: Set<String>,
    maxRelays: Int,
): List<String> {
    if (maxRelays <= 0) return emptyList()
    val blockedNorm = blocked.mapNotNull { normalizeRelayUrl(it) }.toSet()
    val result = ArrayList<String>(maxRelays.coerceAtMost(8))
    for (raw in relayUrls) {
        val normalized = normalizeRelayUrl(raw) ?: continue
        if (normalized in blockedNorm || normalized in result) continue
        result += normalized
        if (result.size >= maxRelays) break
    }
    return result
}

/**
 * Target relay set for the NIP-57 zap-request ["relays", …] tag — where the
 * recipient's wallet/LNURL provider publishes the kind-9735 receipt. This is the
 * deliberate INVERSE of [engagementPublishRelays]: the app FETCHES zap receipts
 * from the engagement READ path (target author WRITE + own READ, see
 * OutboxRelayResolver.resolveEngagementRelays), so the wallet must publish there
 * or the receipt lands where we never query and the sats count never updates.
 * = target author write + own read + the event's seen relays + stored hints +
 * an optional UI fallback; normalized, blocked-filtered, deduped. Pure + testable.
 * The caller snapshots relaysSeen via .toList() before passing it in (it's a
 * ConcurrentHashMap.newKeySet mutated on other threads).
 */
internal fun zapReceiptRelays(
    targetAuthorWrite: List<String>,
    ownRead: List<String>,
    eventSeen: Collection<String>,
    relayHints: Collection<String>,
    fallbackHint: String?,
    blocked: Set<String>,
    maxRelays: Int = Int.MAX_VALUE,
    maxAuthorWrite: Int = Int.MAX_VALUE,
    maxOwnRead: Int = Int.MAX_VALUE,
    maxSourceRelays: Int = Int.MAX_VALUE,
    maxRelayHints: Int = Int.MAX_VALUE,
): List<String> {
    val blockedNorm = blocked.mapNotNull { normalizeRelayUrl(it) }.toSet()
    if (maxRelays <= 0) return emptyList()
    val result = ArrayList<String>(maxRelays.coerceAtMost(8))

    fun append(urls: Iterable<String>, maxFromBucket: Int) {
        if (maxFromBucket <= 0 || result.size >= maxRelays) return
        var addedFromBucket = 0
        for (raw in urls) {
            if (addedFromBucket >= maxFromBucket || result.size >= maxRelays) break
            val normalized = normalizeRelayUrl(raw) ?: continue
            if (normalized in blockedNorm || normalized in result) continue
            result.add(normalized)
            addedFromBucket++
        }
    }

    append(targetAuthorWrite, maxAuthorWrite)
    append(ownRead, maxOwnRead)
    append(eventSeen, maxSourceRelays)
    append(relayHints, maxRelayHints)
    fallbackHint?.takeIf { it.isNotBlank() }?.let { append(listOf(it), 1) }
    return result
}

package com.unsilence.app.data.relay

import android.content.Context
import android.util.Log
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.size.Dimension
import coil3.size.Size
import com.unsilence.app.domain.model.QuotedMediaPolicy
import com.unsilence.app.data.media.MediaLoadingPolicy
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.network.parseAllowedUntrustedHttpUrl
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.ui.feed.ImageDimensionCache
import com.unsilence.app.ui.feed.VideoThumbnailCache
import com.unsilence.app.ui.feed.firstOpenablePreviewIndex
import dagger.hilt.android.qualifiers.ApplicationContext
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NEvent
import com.vitorpamplona.quartz.nip19Bech32.entities.NNote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CardHydrator"

/** Bound on each per-phase hydrated-id memo. Sized so a tall warm-zone
 *  fan-out (~150 events on aggressive scroll) plus a feed swap fits with
 *  headroom; oldest IDs evict FIFO when the set exceeds this. */
private const val HYDRATED_CAP = 500

private const val PREFETCH_KEY_CAP = 768
private const val MAX_PREFETCH_WIDTH_PX = 1600
internal const val MAX_MEDIA_PER_CARD = 4

internal data class AssetWarmBudget(
    val rows: Int,
    val images: Int,
    val og: Int,
    val videoThumbnails: Int,
    val profiles: Int,
    val references: Int,
    val articles: Int,
)

internal fun assetWarmBudget(
    maxRows: Int,
    maxImages: Int,
    maxOg: Int,
    maxVideoThumbnails: Int,
    maxProfiles: Int,
    maxReferences: Int,
    maxArticles: Int,
    constrained: Boolean,
    networkDown: Boolean,
): AssetWarmBudget = when {
    networkDown -> AssetWarmBudget(0, 0, 0, 0, 0, 0, 0)
    constrained -> AssetWarmBudget(
        rows = maxRows.coerceAtMost(4),
        images = 0,
        og = 0,
        videoThumbnails = 0,
        profiles = maxProfiles.coerceAtMost(4),
        references = maxReferences.coerceAtMost(1),
        articles = 0,
    )
    else -> AssetWarmBudget(
        maxRows, maxImages, maxOg, maxVideoThumbnails,
        maxProfiles, maxReferences, maxArticles,
    )
}

internal fun hasUsableAspectMetadata(aspectRatio: Float?): Boolean =
    aspectRatio?.let { it.isFinite() && it > 0f } == true

/** Front-door policy for speculative Coil work. The ImageClient network
 *  interceptor remains the per-hop backstop for redirects and DNS rebinding. */
internal fun allowedImagePrefetchUrl(url: String?): String? =
    parseAllowedUntrustedHttpUrl(url)?.toString()

/** Select and dispatch at most one OG warm-up; callback reports whether it spent budget. */
internal fun warmOgCandidate(model: EventModel, allowed: Boolean = true, warm: (String) -> Boolean): Boolean {
    if (!allowed) return false
    val index = firstOpenablePreviewIndex(model.segments)
    val link = model.segments.getOrNull(index) as? Segment.Link ?: return false
    return warm(link.url)
}

private val NOSTR_URI_REGEX = Regex("nostr:[a-z0-9]+", RegexOption.IGNORE_CASE)

/** Negative cache for NIP-19 bech32 URIs that fail to decode. Thread-safe. */
object Nip19FailureCache {
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private const val MAX_SIZE = 10_000 // ~400KB at 40-byte avg string length

    fun isKnownBad(uri: String): Boolean = failures.containsKey(uri)

    fun markBad(uri: String) {
        // Soft cap — remove one arbitrary entry instead of wiping the whole cache.
        // Known-bad strings persist across the session.
        if (failures.size >= MAX_SIZE) {
            val victim = failures.keys.firstOrNull()
            if (victim != null) failures.remove(victim)
        }
        failures[uri] = true
    }
}

/** Runs the visible-card stages; media probes may suspend for network responses. */
internal suspend fun hydrateVisibleCardWork(
    events: List<FeedRow>,
    viewportIds: Set<String> = emptySet(),
    engagementRows: List<FeedRow>? = null,
    hydrateMedia: suspend (List<FeedRow>) -> Unit,
    accumulateOwn: (List<FeedRow>) -> Unit,
    accumulatePublic: (List<FeedRow>) -> Unit,
) {
    val priorityRows = if (viewportIds.isEmpty()) events else events.filter { it.id in viewportIds }
    // A supplied empty engagement window deliberately accumulates nothing.
    val engagement = engagementRows ?: priorityRows
    accumulateOwn(engagement)
    accumulatePublic(engagement)
    hydrateMedia(priorityRows)
}

/**
 * Bounded card hydration for the viewport and immediate look-ahead.
 *
 * Handles:
 *  - Image dimensions needed for stable media layout
 *  - The signed-in user's reaction/repost state
 *  - Public engagement counts with age-based freshness
 *
 * Profiles and referenced events self-resolve in their card composables through
 * shared batched resolvers; duplicating them here previously amplified fetches.
 */
@Singleton
class CardHydrator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val memoryEventStore: MemoryEventStore,
    private val relayPool: RelayPool,
    private val userRepository: UserRepository,
    private val thumbnailCache: VideoThumbnailCache,
    private val imageDimensionCache: ImageDimensionCache,
    private val ogFetcher: OgFetcher,
    private val outboxResolver: OutboxRelayResolver,
    private val networkMonitor: NetworkMonitor,
    private val relayCapabilitiesStore: RelayCapabilitiesStore,
    private val mediaLoadingPolicy: MediaLoadingPolicy,
) {
    private val imageLoader by lazy { SingletonImageLoader.get(context) }
    private val hydrationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Reset cancels work, not the shared observer used by the next app session.
    private val backfillScope = CoroutineScope(
        hydrationScope.coroutineContext + SupervisorJob(hydrationScope.coroutineContext[Job]) + Dispatchers.IO,
    )

    // ── Per-phase hydrated-id memo ───────────────────────────────────────
    // hydrateVisibleCards re-fires on every viewport change (debounce 300ms).
    // During a slow scroll the warm zone overlaps the previous pass by 30+
    // events, so each phase repeats the same content regex scans, ref id
    // extraction, and relay fetch orchestration for events already done.
    // Track per-phase completion in bounded LRU sets and filter at entry.
    // Downstream caches (UserRepository, RelayPool eventFetchInFlight,
    // ImageDimensionCache) already dedup the actual fetches — these sets
    // skip the upstream orchestration cost only.
    private val mediaHydrated = LinkedHashSet<String>()
    private val hydratedLock = Any()

    private val imagePrefetched: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val imagePrefetchOrder = ConcurrentLinkedQueue<String>()
    private val imageDimensionWarmed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val imageDimensionWarmOrder = ConcurrentLinkedQueue<String>()
    private val ogWarmed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val ogWarmOrder = ConcurrentLinkedQueue<String>()
    private val ogWarmSemaphore = kotlinx.coroutines.sync.Semaphore(2)

    private fun filterAndMarkNovel(
        events: List<FeedRow>,
        set: LinkedHashSet<String>,
    ): List<FeedRow> {
        if (events.isEmpty()) return events
        return synchronized(hydratedLock) {
            val novel = events.filter { it.id !in set }
            for (e in novel) {
                if (set.add(e.id) && set.size > HYDRATED_CAP) {
                    val iter = set.iterator()
                    if (iter.hasNext()) { iter.next(); iter.remove() }
                }
            }
            novel
        }
    }

    /** Drop the per-phase memos. Called on logout / feed-switch teardown
     *  if the caller wants a clean slate. Safe to call concurrently with
     *  hydrate* — the lock guards both reads and writes. */
    fun resetHydratedMemo() {
        synchronized(hydratedLock) {
            mediaHydrated.clear()
        }
        imagePrefetched.clear()
        imagePrefetchOrder.clear()
        imageDimensionWarmed.clear()
        imageDimensionWarmOrder.clear()
        ogWarmed.clear()
        ogWarmOrder.clear()
        backfillScope.coroutineContext.cancelChildren()
        pendingBackfillTargets.clear()
        engagementFetches.clear()
        pendingEngagementTargets.clear()
    }

    // ── Engagement count fetch ─────────────────────────────────────────
    // Bounded batched queries, routed by the engagement outbox policy.
    // Events flow through EventProcessor → MES aggregates → statsFlow → card display.
    //
    // Freshness tiers gate re-fetch based on post age:
    //   <1h→2min, <6h→10min, <24h→1h, <7d→6h, ≥7d→fetch once.

    private val engagementFetches = EngagementFetchCoordinator(relayPool::fetchOneShotOutcomes)

    init {
        memoryEventStore.engagementEvicted = { ids ->
            engagementFetches.invalidateRetainedTargets(ids, memoryEventStore.ownPubkey)
        }
    }
    private val retryRevision = AtomicLong()

    /** One deadline signal shared by lifecycle-aware screen collectors; never a per-card fetch. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val engagementRetryRevision = networkMonitor.state
        .flatMapLatest { state ->
            if (state == NetworkState.OFFLINE) emptyFlow() else engagementFetches.retrySignals()
        }
        .map { retryRevision.incrementAndGet() }
        .stateIn(hydrationScope, SharingStarted.WhileSubscribed(), 0L)

    /** Pending engagement targets (id → target) awaiting debounced dispatch. */
    private val pendingEngagementTargets = ConcurrentHashMap<String, EngagementTarget>()

    /** Debounce job for engagement fetch — cancelled and relaunched on each accumulation. */
    private var engagementDebounceJob: Job? = null


    // ── Own-engagement backfill ─────────────────────────────────────────
    // Fetches the user's own kind-7/6 events targeting visible posts from
    // their write relays. Results flow through EventProcessor → MES →
    // actor indexes → _actionSignal → icons light up. Self-healing: once
    // backfilled, the snapshot persists the engagement for future starts.
    //
    // Non-blocking: hydrateVisibleCards accumulates novel IDs into a
    // pending buffer. A debounced coroutine (250ms) coalesces and dispatches
    // in the background. Both paths share attempt-owned, per-relay/filter
    // freshness; only real EOSE records a successful bounded query.

    /** Pending own-engagement targets (id → target) awaiting debounced dispatch. */
    private val pendingBackfillTargets = ConcurrentHashMap<String, EngagementTarget>()

    /** The debounce job — cancelled and relaunched on each new accumulation. */
    private var backfillDebounceJob: Job? = null

    /**
     * Independent media pipeline — no relay queries, no dependencies on ref resolution.
     *
     * Speculative media work is automatically disabled on cellular, metered, or
     * degraded networks. Visible components still load on demand.
     */
    fun warmUpcomingAssets(
        events: List<FeedRow>,
        cardWidthPx: Int,
        maxRows: Int = 12,
        maxImagePrefetches: Int = 4,
        maxOgFetches: Int = 2,
        maxVideoThumbnails: Int = 8,
        maxProfileFetches: Int = 16,
        fromFeed: Boolean = false,
        maxReferenceFetches: Int = 4,
        maxArticleFetches: Int = 2,
        quotedMediaPolicy: () -> QuotedMediaPolicy = { QuotedMediaPolicy() },
    ) {
        if (events.isEmpty() || cardWidthPx <= 0) return
        val budget = assetWarmBudget(
            maxRows = maxRows,
            maxImages = maxImagePrefetches,
            maxOg = maxOgFetches,
            maxVideoThumbnails = maxVideoThumbnails,
            maxProfiles = maxProfileFetches,
            maxReferences = maxReferenceFetches,
            maxArticles = maxArticleFetches,
            constrained = networkMonitor.currentConditions.isConstrained,
            networkDown = relayCapabilitiesStore.isNetworkDown,
        )
        if (budget.rows == 0) return

        var imagePrefetches = 0
        var ogFetches = 0
        var videoThumbnails = 0
        var referenceFetches = 0
        var articleFetches = 0
        val profileCandidates = linkedMapOf<String, List<String>>()
        val referenceCandidates = ArrayList<ReferenceCandidate>()
        val articleCandidates = ArrayList<ArticleCandidate>()
        val warmedCachedRefs = HashSet<String>()

        // Do not memoize at row granularity here. Per-asset bounded sets below
        // already dedupe real work, while row-level marking can starve assets:
        // a row may be marked "warmed" in a pass where another asset cap was
        // spent before its primary image or OG preview was attempted.
        for (row in events.take(budget.rows)) {
            val model = memoryEventStore.getOrParseEventModel(row.id) ?: row.toEventModel()
            collectProfileCandidates(row, model, profileCandidates)
            val referenceStart = referenceCandidates.size
            collectReferenceCandidates(model, row, referenceCandidates, articleCandidates)

            if (imagePrefetches < budget.images) {
                for (candidate in imageCandidates(model)) {
                    if (imagePrefetches >= budget.images) break
                    if (!candidate.dimensionsKnown) warmImageDimensions(candidate.url)
                    if (prefetchSizedImage(candidate.url, cardWidthPx, candidate.aspectRatio, preview = candidate.preview)) {
                        imagePrefetches++
                    }
                }
            }

            if (ogFetches < budget.og) {
                val countedAsFetch = warmOgCandidate(model, allowed = mediaLoadingPolicy.current.previews) { url ->
                    warmOgMetadata(url = url, cardWidthPx = cardWidthPx)
                }
                if (countedAsFetch) ogFetches++
            }

            videoThumbnails += warmVideoThumbnails(
                model = model,
                remaining = budget.videoThumbnails - videoThumbnails,
            )

            // If a referenced event is already cached, warm its nested assets now.
            // If not cached, collect it below for a bounded relay prefetch.
            if (budget.references > 0 && warmedCachedRefs.size < budget.references) {
                val newReferences = referenceCandidates.subList(referenceStart, referenceCandidates.size)
                for (ref in newReferences) {
                    if (warmedCachedRefs.size >= budget.references) break
                    if (!warmedCachedRefs.add(ref.eventId)) continue
                    val warmed = warmCachedReferenceAssets(
                        eventId = ref.eventId,
                        cardWidthPx = cardWidthPx,
                        remainingVideoThumbnails = budget.videoThumbnails - videoThumbnails,
                        remainingImagePrefetches = budget.images - imagePrefetches,
                        profileCandidates = profileCandidates,
                        mediaPolicy = referenceAssetPolicy(ref.quoted, quotedMediaPolicy),
                    )
                    videoThumbnails += warmed.videoThumbnails
                    imagePrefetches += warmed.imagePrefetches
                }
            }

            if (imagePrefetches >= budget.images &&
                ogFetches >= budget.og &&
                videoThumbnails >= budget.videoThumbnails &&
                profileCandidates.size >= budget.profiles &&
                referenceCandidates.size >= budget.references &&
                articleCandidates.size >= budget.articles
            ) break
        }

        if (profileCandidates.isNotEmpty() && budget.profiles > 0) {
            val batch = profileCandidates.entries.take(budget.profiles)
            val pubkeys = batch.map { it.key }
            val hintsByPubkey = batch.associate { it.key to it.value }
            backfillScope.launch {
                userRepository.fetchMissingProfiles(pubkeys, hintsByPubkey, fromFeed)
            }
        }

        if (budget.references > 0) {
            val missingRefs = mergeReferenceCandidates(referenceCandidates)
                .asSequence()
                .filter { memoryEventStore.getEventEntity(it.eventId) == null }
                .take(budget.references)
                .toList()
            if (missingRefs.isNotEmpty()) {
                backfillScope.launch { warmReferencedEvents(missingRefs, cardWidthPx, quotedMediaPolicy) }
            }
        }

        if (budget.articles > 0) {
            val missingArticles = articleCandidates
                .asSequence()
                .filter { memoryEventStore.articleRowByCoord(it.coord) == null }
                .distinctBy { it.coord }
                .take(budget.articles)
                .toList()
            for (article in missingArticles) {
                articleFetches++
                backfillScope.launch {
                    val targets = relayResolutionTargets(
                        seenRelays = article.hints,
                        fallbackRelays = memoryEventStore.lookupWriteRelaysFor(article.author),
                    )
                    if (targets.hints.isNotEmpty()) {
                        relayPool.fetchArticleByCoord(targets.hints, article.author, article.dTag)
                    }
                    if (memoryEventStore.articleRowByCoord(article.coord) == null &&
                        targets.fallback.isNotEmpty()
                    ) {
                        relayPool.fetchArticleByCoord(targets.fallback, article.author, article.dTag)
                    }
                    if (memoryEventStore.articleRowByCoord(article.coord) == null) {
                        val bridgeTargets = bridgeFallbackRelayTargets(targets.all)
                        if (bridgeTargets.isNotEmpty()) {
                            relayPool.fetchArticleByCoord(
                                bridgeTargets,
                                article.author,
                                article.dTag,
                            )
                        }
                    }
                }
                if (articleFetches >= budget.articles) break
            }
        }
    }

    private data class ReferenceCandidate(
        val eventId: String,
        val hints: List<String>,
        val authorPubkey: String?,
        val quoted: Boolean = false,
    )

    private data class ArticleCandidate(
        val coord: String,
        val author: String,
        val dTag: String,
        val hints: List<String>,
    )

    private data class WarmedReferenceAssets(
        val imagePrefetches: Int,
        val videoThumbnails: Int,
    )

    private fun warmVideoThumbnails(model: EventModel, remaining: Int, allowed: () -> Boolean = { true }): Int {
        if (remaining <= 0 || !allowed() || !mediaLoadingPolicy.current.images) return 0
        var warmed = 0
        for (video in model.media.videos.map { it.model }) {
            if (warmed >= remaining) break
            if (thumbnailCache.getCached(video.videoUrl) != null) continue
            warmed++
            backfillScope.launch { if (allowed() && mediaLoadingPolicy.current.images) thumbnailCache.warmThumbnail(video.videoUrl) }
        }
        return warmed
    }

    private fun collectProfileCandidates(
        row: FeedRow,
        model: EventModel,
        out: MutableMap<String, List<String>>,
    ) {
        val hints = rowRelayHints(row)
        fun add(pubkey: String) {
            if (pubkey.isBlank()) return
            out[pubkey] = boundedSeenRelayHints(
                seenRelays = out[pubkey].orEmpty() + hints,
            )
        }
        add(row.pubkey)
        add(model.pubkey)
        add(model.sourcePubkey)
        // Repost wrapper p-tags are assertions by the reposter, not verified
        // target identity. The verified embedded author is already model.pubkey;
        // a reference target contributes its author only after target fetch.
        if (model.repost == null) {
            extractPTagPubkeys(row.tags).forEach(::add)
        }
        for (segment in model.segments) {
            when (segment) {
                is Segment.MentionPubkey -> add(segment.pubkeyHex)
                is Segment.QuoteEvent -> segment.author?.let(::add)
                is Segment.QuoteAddress -> add(segment.author)
                else -> Unit
            }
        }
    }

    private fun collectReferenceCandidates(
        model: EventModel,
        row: FeedRow,
        refs: MutableList<ReferenceCandidate>,
        articles: MutableList<ArticleCandidate>,
    ) {
        val rowHints = rowRelayHints(row)
        if (row.kind == 1) {
            val parentId = row.replyToId ?: row.rootId
            if (!parentId.isNullOrBlank() && parentId != row.id) {
                refs.add(
                    ReferenceCandidate(
                        eventId = parentId,
                        hints = rowHints,
                        authorPubkey = null,
                    ),
                )
            }
        }
        model.repost?.targetId?.let { id ->
            refs.add(
                ReferenceCandidate(
                    eventId = id,
                    hints = boundedSeenRelayHints(
                        seenRelays = rowHints,
                        additionalRelays = listOfNotNull(
                            model.repost.relayHint,
                            model.repost.addressRelayHint,
                        ),
                    ),
                    authorPubkey = model.repost.targetAuthorHint,
                ),
            )
        }
        for (segment in model.segments) {
            when (segment) {
                is Segment.QuoteEvent -> refs.add(
                    ReferenceCandidate(
                        eventId = segment.eventId,
                        hints = boundedSeenRelayHints(
                            seenRelays = rowHints,
                            additionalRelays = segment.hints,
                        ),
                        authorPubkey = segment.author,
                        quoted = true,
                    ),
                )
                is Segment.QuoteAddress -> {
                    if (segment.kind == 30023) {
                        val coord = "30023:${segment.author}:${segment.dTag}"
                        articles.add(
                            ArticleCandidate(
                                coord = coord,
                                author = segment.author,
                                dTag = segment.dTag,
                                hints = boundedSeenRelayHints(
                                    seenRelays = rowHints,
                                    additionalRelays = segment.hints,
                                ),
                            ),
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    private fun warmCachedReferenceAssets(
        eventId: String,
        cardWidthPx: Int,
        remainingVideoThumbnails: Int,
        remainingImagePrefetches: Int,
        profileCandidates: MutableMap<String, List<String>>? = null,
        mediaPolicy: () -> QuotedMediaPolicy = { QuotedMediaPolicy() },
    ): WarmedReferenceAssets {
        val refEvent = memoryEventStore.getNostrEvent(eventId) ?: return WarmedReferenceAssets(0, 0)
        val refRow = memoryEventStore.synthesizeFeedRow(refEvent)
        val refModel = memoryEventStore.getOrParseEventModel(eventId)
            ?: refRow.toEventModel()
        profileCandidates?.let { collectProfileCandidates(refRow, refModel, it) }

        val videoThumbnails = warmVideoThumbnails(
            model = refModel,
            remaining = remainingVideoThumbnails,
            allowed = { mediaPolicy().videos },
        )

        var imagePrefetches = 0
        if (remainingImagePrefetches > 0) {
            for (candidate in imageCandidates(refModel, mediaPolicy())) {
                if (imagePrefetches >= remainingImagePrefetches) break
                val allowed = { mediaPolicy().allows(candidate.showType) }
                if (!allowed()) continue
                if (!candidate.dimensionsKnown) warmImageDimensions(candidate.url, allowed)
                if (prefetchSizedImage(candidate.url, cardWidthPx, candidate.aspectRatio, preview = candidate.preview)) {
                    imagePrefetches++
                }
            }
        }

        return WarmedReferenceAssets(
            imagePrefetches = imagePrefetches,
            videoThumbnails = videoThumbnails,
        )
    }

    private fun rowRelayHints(row: FeedRow): List<String> = feedRowRelayHints(
        primaryRelay = row.relayUrl,
        relaysSeen = row.relaysSeen +
            memoryEventStore.getNostrEvent(row.id)?.relaysSeen.orEmpty(),
        browseRelays = relayPool.activeFeedRelayHints(),
    )

    private fun mergeReferenceCandidates(
        refs: List<ReferenceCandidate>,
    ): List<ReferenceCandidate> {
        val merged = linkedMapOf<String, ReferenceCandidate>()
        for (ref in refs) {
            val existing = merged[ref.eventId]
            merged[ref.eventId] = if (existing == null) {
                ref
            } else {
                existing.copy(
                    hints = boundedSeenRelayHints(existing.hints + ref.hints),
                    authorPubkey = existing.authorPubkey ?: ref.authorPubkey,
                    quoted = existing.quoted && ref.quoted,
                )
            }
        }
        return merged.values.toList()
    }

    private suspend fun warmReferencedEvents(
        refs: List<ReferenceCandidate>,
        cardWidthPx: Int,
        quotedMediaPolicy: () -> QuotedMediaPolicy,
    ) {
        val noHintIds = mutableListOf<String>()
        val coalescedHintFetches = mutableListOf<Pair<String, List<String>>>()
        val awaitingIds = LinkedHashSet<String>()
        val refsById = refs.associateBy { it.eventId }
        val triedRelaysById = mutableMapOf<String, MutableSet<String>>()
        for (ref in refs) {
            if (memoryEventStore.getEventEntity(ref.eventId) != null) {
                warmCachedReferenceAssets(
                    eventId = ref.eventId,
                    cardWidthPx = cardWidthPx,
                    remainingVideoThumbnails = MAX_MEDIA_PER_CARD,
                    remainingImagePrefetches = MAX_MEDIA_PER_CARD,
                    mediaPolicy = referenceAssetPolicy(ref.quoted, quotedMediaPolicy),
                )
                continue
            }
            awaitingIds.add(ref.eventId)
            if (ref.hints.isNotEmpty()) {
                coalescedHintFetches += ref.eventId to ref.hints
                triedRelaysById.getOrPut(ref.eventId) { linkedSetOf() }.addAll(ref.hints)
            } else {
                noHintIds.add(ref.eventId)
            }
        }
        // Independent hinted references must enter the same 150ms window together. Awaiting
        // them serially here would turn the coalescer into one delayed REQ per reference.
        coroutineScope {
            val coalescedJobs = coalescedHintFetches.map { (eventId, hints) ->
                async { relayPool.fetchEventById(eventId, hints) }
            }
            coalescedJobs.awaitAll()
        }
        if (noHintIds.isNotEmpty()) relayPool.fetchEventsByIds(noHintIds.distinct())

        // Phase 2: only unresolved hinted references advance to the target author's
        // outbox. Remove relays already queried by the locality phase.
        val ownRelayBatches = linkedMapOf<List<String>, MutableList<String>>()
        for (eventId in coalescedHintFetches.map { it.first }) {
            if (memoryEventStore.getEventEntity(eventId) != null) continue
            val ref = refsById[eventId] ?: continue
            val ownRelays = ref.authorPubkey
                ?.let(memoryEventStore::lookupWriteRelaysFor)
                .orEmpty()
            val targets = relayResolutionTargets(
                seenRelays = ref.hints,
                fallbackRelays = ownRelays,
            ).fallback
            if (targets.isEmpty()) continue
            triedRelaysById.getOrPut(eventId) { linkedSetOf() }.addAll(targets)
            ownRelayBatches.getOrPut(normalizedRelayTargets(targets).sorted()) { mutableListOf() }
                .add(eventId)
        }
        coroutineScope {
            ownRelayBatches.map { (targets, eventIds) ->
                async {
                    relayPool.fetchEventsByIdsFromTargets(
                        eventIds = eventIds.distinct(),
                        targetRelayUrls = targets,
                        bypassDedup = true,
                    )
                }
            }.awaitAll()
        }

        // Phase 3: broaden only unresolved hinted references to the ordinary pool,
        // excluding locality/outbox relays already queried for each group.
        val globalFallbackBatches = linkedMapOf<List<String>, MutableList<String>>()
        for (eventId in coalescedHintFetches.map { it.first }) {
            if (memoryEventStore.getEventEntity(eventId) != null) continue
            val tried = normalizedRelayTargets(triedRelaysById[eventId].orEmpty()).sorted()
            globalFallbackBatches.getOrPut(tried) { mutableListOf() }.add(eventId)
        }
        coroutineScope {
            globalFallbackBatches.map { (tried, eventIds) ->
                async {
                    relayPool.fetchEventsByIdsWithHints(
                        eventIds = eventIds.distinct(),
                        relayHints = emptyList(),
                        bypassDedup = true,
                        excludedRelayUrls = tried,
                    )
                }
            }.awaitAll()
        }

        coroutineScope {
            for (eventId in awaitingIds) {
                launch {
                    val entity = memoryEventStore.getEventEntity(eventId)
                        ?: withTimeoutOrNull(5_000L) {
                            memoryEventStore.eventEntityFlow(eventId).filterNotNull().first()
                        }
                    if (entity != null) {
                        warmCachedReferenceAssets(
                            eventId = eventId,
                            cardWidthPx = cardWidthPx,
                            remainingVideoThumbnails = MAX_MEDIA_PER_CARD,
                            remainingImagePrefetches = MAX_MEDIA_PER_CARD,
                            mediaPolicy = referenceAssetPolicy(refsById[eventId]?.quoted == true, quotedMediaPolicy),
                        )
                    }
                }
            }
        }
    }

    private fun warmImageDimensions(url: String, allowed: () -> Boolean = { true }) {
        if (!allowed() || !mediaLoadingPolicy.current.images) return
        val key = url.substringBefore('#')
        if (!markBounded(key, imageDimensionWarmed, imageDimensionWarmOrder, PREFETCH_KEY_CAP)) return
        if (imageDimensionCache.getCached(url) != null) return
        backfillScope.launch {
            try {
                if (allowed() && mediaLoadingPolicy.current.images) imageDimensionCache.resolve(url)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * @return true if this call consumed one image-prefetch budget slot.
     */
    private fun prefetchSizedImage(url: String?, widthPx: Int, aspectRatio: Float, preview: Boolean = false): Boolean {
        val permissions = mediaLoadingPolicy.current
        if (if (preview) !permissions.previews else !permissions.images) return false
        val safeUrl = allowedImagePrefetchUrl(url) ?: return false
        val safeWidth = widthPx.coerceIn(1, MAX_PREFETCH_WIDTH_PX)
        val safeAspect = feedSafeAspect(aspectRatio)
        val heightPx = (safeWidth / safeAspect).toInt().coerceIn(100, 4000)
        val key = "${safeUrl.substringBefore('#')}@$safeWidth:$heightPx"
        if (!markBounded(key, imagePrefetched, imagePrefetchOrder, PREFETCH_KEY_CAP)) return false

        val request = ImageRequest.Builder(context)
            .data(safeUrl)
            .size(Size(Dimension.Pixels(safeWidth), Dimension.Pixels(heightPx)))
            .build()
        imageLoader.enqueue(request)
        return true
    }

    /**
     * @return true if this call started a new OG fetch, false for already-warmed
     * or already-cached URLs. Cached positive entries still get their image
     * opportunistically prefetched without consuming the OG network budget.
     */
    private fun warmOgMetadata(
        url: String,
        cardWidthPx: Int,
    ): Boolean {
        if (!mediaLoadingPolicy.current.previews) return false
        val key = url.substringBefore('#')
        val cached = ogFetcher.hasCached(url)
        val isNewWarm = markBounded(key, ogWarmed, ogWarmOrder, PREFETCH_KEY_CAP)
        if (!isNewWarm) return false

        backfillScope.launch {
            ogWarmSemaphore.acquire()
            try {
                if (!mediaLoadingPolicy.current.previews) return@launch
                val metadata = ogFetcher.fetch(url)
                val imageUrl = metadata?.imageUrl
                if (!imageUrl.isNullOrBlank()) prefetchSizedImage(imageUrl, cardWidthPx, 16f / 9f, preview = true)
            } finally {
                ogWarmSemaphore.release()
            }
        }
        return !cached && isNewWarm
    }

    private fun markBounded(
        key: String,
        set: MutableSet<String>,
        order: ConcurrentLinkedQueue<String>,
        maxEntries: Int,
    ): Boolean {
        if (!set.add(key)) return false
        order.add(key)
        while (set.size > maxEntries) {
            val oldest = order.poll() ?: break
            set.remove(oldest)
        }
        return true
    }

    suspend fun hydrateMedia(events: List<FeedRow>, mmrAllowed: Boolean = false, mmrCap: Int = 3) {
        if (events.isEmpty() || !mediaLoadingPolicy.current.images) return
        val novelEvents = filterAndMarkNovel(events, mediaHydrated)
        if (novelEvents.isEmpty()) return

        // Image dimensions (always — lightweight header-only BitmapFactory decode)
        val imageUrls = mutableListOf<String>()
        for (event in novelEvents) {
            if (event.kind == 30023) continue
            val model = memoryEventStore.getOrParseEventModel(event.id) ?: event.toEventModel()
            model.media.images.forEach { imageUrls.add(it.url) }
        }
        val uniqueImageUrls = imageUrls.distinct().filter { imageDimensionCache.getCached(it) == null }
        if (uniqueImageUrls.isNotEmpty() && mediaLoadingPolicy.current.images) {
            imageDimensionCache.resolveAll(uniqueImageUrls)
            Log.d(TAG, "Media: resolved ${uniqueImageUrls.size} image dims")
        }

        // Video thumbnails via bounded guarded MediaDataSource (REST-only, capped)
        if (mmrAllowed && mediaLoadingPolicy.current.images) {
            var thumbnailCount = 0
            for (event in novelEvents) {
                if (thumbnailCount >= mmrCap) break
                if (event.kind == 30023) continue
                val models = memoryEventStore.getVideoRenderModels(event.id).ifEmpty {
                    val parsed = memoryEventStore.getOrParseEventModel(event.id) ?: event.toEventModel()
                    parsed.media.videos.map { it.model }
                }
                for (model in models) {
                    if (thumbnailCount >= mmrCap) break
                    // A known poster or dimensions do not make the first frame
                    // ready for initial paint. Skip only if the bitmap itself is
                    // already cached.
                    if (thumbnailCache.getCached(model.videoUrl) != null) continue
                    try {
                        withContext(Dispatchers.IO) {
                            if (mediaLoadingPolicy.current.images) thumbnailCache.getThumbnail(model.videoUrl)
                        }
                        thumbnailCount++
                        Log.d(TAG, "Media: MMR thumbnail ${model.videoUrl.take(60)}")
                    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Media: MMR thumbnail failed: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * @param viewportIds Event IDs for engagement fetch (viewport + look-ahead).
     *   Computed by the caller from the correctly-ordered event list so that
     *   feedRowsByIds re-sort cannot misalign indices. The larger warm zone is
     *   retained in memory but intentionally does not trigger network hydration.
     * @param engagementRows Optional narrower reading window for public/own engagement.
     *   Does not narrow media work; an explicit empty list disables engagement work.
     */
    suspend fun hydrateVisibleCards(
        events: List<FeedRow>, viewportIds: Set<String> = emptySet(),
        engagementRows: List<FeedRow>? = null,
    ) {
        if (events.isEmpty()) return

        // Hydrate only the viewport plus its bounded look-ahead. The caller's
        // warm zone is intentionally much larger for event retention, but doing
        // image-header probes, model parsing, and engagement routing for that
        // entire zone spends radio/CPU on cards a fast fling may never display.
        // An empty viewport set is retained as a safe fallback for non-feed callers.
        // Profile + ref hydration removed — per-card self-fetch paths handle
        // these (AvatarImage 800ms autofetch for profiles, QuoteCard/EmptyRepostBody
        // produceState for refs). Warm-zone batch dispatch was the burst source
        // causing Choreographer frame skips (30-69 frames) on relay-heavy feeds.
        // hydrateMedia remains load-bearing for layout stability (image dims).
        // Keep video MMR on the visible composable path only. A settled-scroll
        // background extraction can race the player/poster path and was one of
        // the regressions behind dark video cards during fast scrolling.
        hydrateVisibleCardWork(
            events = events, viewportIds = viewportIds, engagementRows = engagementRows,
            hydrateMedia = { hydrateMedia(it, mmrAllowed = false) },
            accumulateOwn = ::accumulateOwnEngagement,
            accumulatePublic = ::accumulateEngagement,
        )
    }

    /**
     * Engagement-only entry point for surfaces that handle their own media/profile
     * hydration (e.g. profile screen). Accumulates viewport + look-ahead posts
     * for debounced per-post engagement fetch. Same dedup + freshness gating as
     * the feed path.
     *
     * @param rows   full post list for the surface.
     * @param first  index of the first visible item.
     * @param last   index of the last visible item.
     */
    fun hydrateEngagement(rows: List<FeedRow>, first: Int, last: Int) {
        val start = first.coerceAtLeast(0)
        val end = (last + 1 + ENGAGEMENT_LOOKAHEAD).coerceAtMost(rows.size)
        if (start >= end) return
        accumulateEngagement(rows.subList(start, end))
    }

    /** Engagement target ID: for kind-6 reposts use the original event (rootId),
     *  for everything else use the event's own ID. Matches FeedRow.engagementId. */
    private fun engagementIdFor(row: FeedRow): String =
        if (row.kind == 6 || row.kind == 16) row.rootId ?: row.id else row.id

    /**
     * Everything the engagement pipeline needs, captured from the rendered row
     * BEFORE dispatch loses context. Carries addressable article/video coordinates
     * so #a/#A engagement can be fetched alongside event-id engagement.
     */
    internal data class EngagementTarget(
        val id: String,
        val coord: String?,
        val authorPubkey: String?,
        val createdAt: Long,
        /** Candidate locations, including protocol hints as well as observed sources.
         *  Hints alone do not qualify for the active feed-relay exception. */
        val sourceRelays: List<String> = emptyList(),
        /** Actual target provenance only; protocol hints and repost wrapper origins are excluded. */
        val observedRelays: Set<String> = emptySet(),
    )

    private fun engagementTargetFor(row: FeedRow): EngagementTarget {
        // Prefer MES's cached parse (computeIfAbsent) over re-parsing the row — a
        // longform body is expensive and this runs per row per hydrate pass.
        val model = memoryEventStore.getOrParseEventModel(row.id) ?: row.toEventModel()
        val coord = when (model.effectiveKind) {
            30023 -> model.article?.dTag?.let { "30023:${model.pubkey}:$it" }
                ?: memoryEventStore.articleCoordForEvent(model.engagementId)
            34235, 34236 -> memoryEventStore.articleCoordForEvent(model.engagementId)
            else -> null
        }?.also { memoryEventStore.registerArticleCoord(model.engagementId, it) }
        val targetRelays = memoryEventStore.getNostrEvent(model.engagementId)?.relaysSeen.orEmpty()
        val observed = observedEngagementRelays(row.id, model.engagementId, row.relayUrl, targetRelays)
        val source = buildList {
            if (row.relayUrl.isNotBlank()) add(row.relayUrl)
            addAll(targetRelays)
            addAll(memoryEventStore.relayHintsForEvent(model.engagementId))
        }.mapNotNull { normalizeRelayUrl(it) }.distinct()
        return EngagementTarget(
            id = model.engagementId,
            coord = coord,
            authorPubkey = model.pubkey,
            createdAt = model.createdAt,
            sourceRelays = source,
            observedRelays = observed,
        )
    }

    /**
     * Filter novel IDs and add to pending buffer. Launches a debounced
     * background dispatch — each call resets the 250ms timer so rapid
     * viewport changes coalesce into a single REQ.
     */
    internal fun accumulateOwnEngagement(rows: List<FeedRow>) {
        val ownPk = memoryEventStore.ownPubkey ?: return
        if (rows.isEmpty()) return

        var added = false
        for (row in rows) {
            // Fast reject before engagementTargetFor() parses/caches the full
            // EventModel. Overlapping viewport passes mostly hit this path.
            val quickId = engagementIdFor(row)
            if (memoryEventStore.isOwnEngaged(quickId)) continue
            if (pendingBackfillTargets.containsKey(quickId)) continue
            if (row.kind == 1 &&
                !engagementFetches.needsFetch(quickId, row.createdAt, hasCoordinate = false, ownPubkey = ownPk)
            ) continue

            val t = engagementTargetFor(row)
            if (memoryEventStore.isOwnEngaged(t.id)) continue
            if (pendingBackfillTargets.containsKey(t.id) || !engagementFetches.needsFetch(t, ownPk)) continue
            pendingBackfillTargets[t.id] = t
            added = true
        }
        if (!added) return

        // Cancel only the pending debounce delay — an in-flight dispatch
        // (separate coroutine) keeps running undisturbed.
        backfillDebounceJob?.cancel()
        backfillDebounceJob = backfillScope.launch {
            delay(250)
            // Dispatch in a separate coroutine so future accumulations
            // cancel only the delay, not the REQ round-trip.
            backfillScope.launch { dispatchOwnEngagement(ownPk) }
        }
    }

    /**
     * Dispatch the accumulated pending IDs as a single batched REQ to write relays.
     * Each relay/filter is checked only after real EOSE; failures remain retryable.
     */
    private suspend fun dispatchOwnEngagement(ownPk: String) {
        // Drain pending buffer
        val targets = prioritizeEngagementTargets(pendingBackfillTargets.values.toList(), memoryEventStore.displayPriorities())
        targets.forEach { pendingBackfillTargets.remove(it.id, it) }
        if (targets.isEmpty()) return
        val batch = targets.map { it.id }

        val writeRelays = memoryEventStore.writeRelaysFor(ownPk)
        val targetUrls = writeRelays.ifEmpty { relayPool.connectedRelayUrls() }
        engagementFetches.fetch(targets, targetUrls.map { it to batch }, ownPk)
    }

    // ── Engagement count fetch ─────────────────────────────────────────

    /**
     * Filter visible posts by freshness tier and accumulate for debounced dispatch.
     * Each call resets the 250ms timer so rapid viewport changes coalesce.
     */
    internal fun accumulateEngagement(events: List<FeedRow>) {
        if (events.isEmpty()) return
        var added = false
        for (row in events) {
            // Most feed rows are ordinary kind-1 notes, whose engagement target
            // is known without parsing. Reject fresh/in-flight rows before the
            // more expensive EventModel + relay-hint derivation. Reposts and
            // articles still take the full path because they may need #a/#A.
            val quickId = engagementIdFor(row)
            if (pendingEngagementTargets.containsKey(quickId)) continue
            if (row.kind == 1 &&
                !engagementFetches.needsFetch(quickId, row.createdAt, hasCoordinate = false)
            ) continue

            val t = engagementTargetFor(row)
            if (pendingEngagementTargets.containsKey(t.id) || !engagementFetches.needsFetch(t)) continue
            pendingEngagementTargets[t.id] = t
            added = true
        }
        if (!added) return

        engagementDebounceJob?.cancel()
        engagementDebounceJob = backfillScope.launch {
            delay(250)
            backfillScope.launch { dispatchEngagement() }
        }
    }

    /**
     * Dispatch per-post engagement REQs via outbox-routed relay resolution.
     *
     * Query budgets remain batched; a relay's limit is not per-post completeness.
     *
     * Relay targeting: post author's NIP-65 read/inbox relays (up to 4), write
     * relays for compatibility (up to 4), and own read relays (up to 2).
     * Existing source/hint coverage and the shared relay cap still apply; an
     * eligible inbox is not a guarantee of dispatch under that cap. This read
     * route does not change publication or zap receipt tags. GLOBAL fallback
     * remains available when neither kind-10002 is known.
     * The coordinator records real EOSE per relay and requested filter scope.
     */
    private suspend fun dispatchEngagement() {
        val priorities = memoryEventStore.displayPriorities()
        val targets = prioritizeEngagementTargets(pendingEngagementTargets.values.toList(), priorities)
        targets.forEach { pendingEngagementTargets.remove(it.id, it) }
        if (targets.isEmpty()) return
        val batch = targets.map { it.id }
        val targetById = targets.associateBy { it.id }
        // Resolve own read relays + blocked relays once per batch.
        val ownPk = memoryEventStore.ownPubkey
        val ownReadRelays = ownPk?.let(memoryEventStore::readRelaysFor).orEmpty()
        val blockedRelays = ownPk
            ?.let { memoryEventStore.getBlockedRelayUrls(it).toSet() }
            ?: emptySet()

        // 1. Resolve each post's outbox relays from the carried author pubkey
        //    (NOT getEventEntity — a boosted/embedded article's target may be absent
        //    from eventsById, which would drop it to the global fallback).
        val idToRelays: Map<String, List<String>> = batch.associateWith { engId ->
            val target = targetById[engId]
            val authorPubkey = target?.authorPubkey
            val base = if (authorPubkey != null) {
                outboxResolver.resolveEngagementRelays(
                    authorPubkey = authorPubkey,
                    ownReadRelays = ownReadRelays,
                    blockedRelays = blockedRelays,
                )
            } else {
                ownReadRelays.ifEmpty { GLOBAL_RELAY_URLS }
            }
            // Merge the event's own source/seen relays — covers old articles whose
            // engagement isn't on the author's current write relays.
            engagementRelayTargets(base + target?.sourceRelays.orEmpty(),
                target?.observedRelays.orEmpty(), relayPool.activeSingleRelayFeedUrl)
        }

        // 2. Invert → one chunked REQ per relay (coverage-ranked, capped).
        val relayBatches = prioritizeEngagementBatches(
            coalesceByRelay(idToRelays, MAX_ENGAGEMENT_RELAYS, ENGAGEMENT_BATCH_CHUNK), priorities,
        )
        engagementFetches.fetch(targets, relayBatches)

        Log.d(TAG, "Engagement: ${batch.size} posts → ${relayBatches.size} REQ(s) across " +
            "${relayBatches.map { it.first }.distinct().size} relay(s)")
    }

}

/**
 * Build the one-shot REQ JSON for own-engagement backfill. Package-private for testing.
 *
 * Emits OR'd filters: the #e filter (reactions/reposts by event id) plus, when any
 * articles are visible, author-scoped #a/#A filters for kind-7 — own likes on a
 * long-form target the article COORDINATE, not its event id, so without these
 * hasReacted never lights for articles.
 */
internal fun buildOwnEngagementReq(
    subId: String,
    ownPk: String,
    eventIds: List<String>,
    coords: List<String> = emptyList(),
): String =
    buildJsonArray {
        add(JsonPrimitive("REQ"))
        add(JsonPrimitive(subId))
        add(buildJsonObject {
            put("authors", buildJsonArray { add(JsonPrimitive(ownPk)) })
            put("kinds", buildJsonArray {
                add(JsonPrimitive(7))
                add(JsonPrimitive(6))
                add(JsonPrimitive(16)) // own kind-16 generic reposts light up "reposted" state
            })
            put("#e", buildJsonArray { eventIds.forEach { add(JsonPrimitive(it)) } })
        })
        if (coords.isNotEmpty()) {
            add(buildJsonObject {
                put("authors", buildJsonArray { add(JsonPrimitive(ownPk)) })
                put("kinds", buildJsonArray { add(JsonPrimitive(7)) })
                put("#a", buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
            })
            add(buildJsonObject {
                put("authors", buildJsonArray { add(JsonPrimitive(ownPk)) })
                put("kinds", buildJsonArray { add(JsonPrimitive(7)) })
                put("#A", buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
            })
        }
    }.toString()

/** Number of posts BEYOND the viewport to prefetch engagement for.
 *  Covers roughly one screenful of scroll — by the time a post becomes visible,
 *  its reaction/zap counts are already in MES.  Bounded by the debounce
 *  and freshness tiers, while avoiding relay fan-out for cards skipped by
 *  a fast fling. */
const val ENGAGEMENT_LOOKAHEAD = 6

/**
 * Freshness interval in seconds based on post age. Returns how long to wait
 * before re-fetching engagement for a post of the given age.
 *
 * | Post age   | Re-fetch after |
 * |------------|----------------|
 * | < 1 hour   | 2 minutes      |
 * | < 6 hours  | 10 minutes     |
 * | < 24 hours | 1 hour         |
 * | < 7 days   | 6 hours        |
 * | ≥ 7 days   | never (once)   |
 */
internal fun engagementFreshnessInterval(postAgeSec: Long): Long = when {
    postAgeSec < 3_600L       -> 120L          // <1h → 2min
    postAgeSec < 21_600L      -> 600L          // <6h → 10min
    postAgeSec < 86_400L      -> 3_600L        // <24h → 1h
    postAgeSec < 604_800L     -> 21_600L       // <7d → 6h
    else                      -> Long.MAX_VALUE // ≥7d → fetch once
}

private const val MAX_ENGAGEMENT_RELAYS = 12
// ProfilePipeline shares the viewport chunk size. Direct historical allowances
// total at most 500 per relay batch, with half reserved for per-target replies.
// Coordinate filters have separate allowances; no query certifies complete counts.
internal const val ENGAGEMENT_BATCH_CHUNK = 5
private const val ENGAGEMENT_BATCH_LIMIT = 500
private const val ENGAGEMENT_DIRECT_SHARE = ENGAGEMENT_BATCH_LIMIT / 2

/**
 * Invert a per-item → relays map into a minimal set of per-relay REQ batches.
 * Uses greedy set-cover first (each selected relay covers the most still-uncovered
 * posts), then fills remaining slots by total coverage for redundancy. If a hard
 * cap would leave a post with zero queried relays, the result soft-overflows by
 * the minimum number of relays needed to retain complete item coverage.
 *
 * @return (relayUrl, idsChunk) pairs — one REQ per element. Order: high-coverage first.
 */
internal fun coalesceByRelay(
    itemToRelays: Map<String, List<String>>,
    maxRelays: Int,
    chunkSize: Int,
): List<Pair<String, List<String>>> {
    if (itemToRelays.isEmpty()) return emptyList()
    val relayToIds = HashMap<String, MutableList<String>>()
    for ((id, relays) in itemToRelays) {
        for (r in relays.distinct()) relayToIds.getOrPut(r) { mutableListOf() }.add(id)
    }

    val selected = LinkedHashSet<String>()
    val uncovered = itemToRelays.keys.toMutableSet()

    // Coverage phase: prefer relays that add the most new posts.
    while (selected.size < maxRelays && uncovered.isNotEmpty()) {
        val best = relayToIds.entries
            .asSequence()
            .filter { it.key !in selected }
            .map { entry -> Triple(entry.key, entry.value.count { it in uncovered }, entry.value.size) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }
                .thenByDescending { it.third }
                .thenBy { it.first })
            .firstOrNull()
            ?: break
        selected.add(best.first)
        uncovered.removeAll(relayToIds[best.first].orEmpty().toSet())
    }

    // Redundancy phase: spend unused budget on the broadest remaining relays.
    relayToIds.entries
        .asSequence()
        .filter { it.key !in selected }
        .sortedWith(compareByDescending<Map.Entry<String, MutableList<String>>> { it.value.size }
            .thenBy { it.key })
        .take((maxRelays - selected.size).coerceAtLeast(0))
        .forEach { selected.add(it.key) }

    // Coverage is non-negotiable: add one preferred relay for any item a very
    // small cap could not cover. This is bounded by the item count.
    if (uncovered.isNotEmpty()) {
        for (id in uncovered.toList()) {
            val fallback = itemToRelays[id].orEmpty().firstOrNull() ?: continue
            selected.add(fallback)
            uncovered.removeAll(relayToIds[fallback].orEmpty().toSet())
        }
    }

    return selected.flatMap { relay ->
        relayToIds[relay].orEmpty().chunked(chunkSize).map { relay to it }
    }
}

/**
 * Reserve half the direct historical allowance for replies, shared evenly across
 * targets, and half for other engagement, also shared per target. A busy target
 * cannot consume either allowance belonging to its neighbour. Overlapping #e tags can still match one event
 * in several filters; these limits are not a promise of exhaustive/distinct counts.
 * Coordinate filters retain their separate allowances; #A also finds NIP-22 comments.
 */
internal fun buildBatchedEngagementReq(
    subId: String,
    eventIds: List<String>,
    coords: List<String> = emptyList(),
): String {
    val targets = eventIds.distinct()
    require(targets.size <= ENGAGEMENT_BATCH_CHUNK) { "Engagement targets must be chunked before dispatch" }
    return buildJsonArray {
        add(JsonPrimitive("REQ"))
        add(JsonPrimitive(subId))
        for (target in targets) {
            add(buildJsonObject {
                put("kinds", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(1111)) })
                put("#e", buildJsonArray { add(JsonPrimitive(target)) })
                put("limit", JsonPrimitive(ENGAGEMENT_DIRECT_SHARE / targets.size))
            })
        }
        // Keep coordinate-only requests non-matching in their direct branch.
        for (ids in targets.map { listOf(it) }.ifEmpty { listOf(emptyList()) }) {
            add(buildJsonObject {
                put("kinds", buildJsonArray {
                    add(JsonPrimitive(6))
                    add(JsonPrimitive(16))
                    add(JsonPrimitive(7))
                    add(JsonPrimitive(9735))
                })
                put("#e", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                put("limit", JsonPrimitive(ENGAGEMENT_DIRECT_SHARE / targets.size.coerceAtLeast(1)))
            })
        }
        if (coords.isNotEmpty()) {
            add(buildJsonObject {
                put("kinds", buildJsonArray { add(JsonPrimitive(7)); add(JsonPrimitive(9735)) })
                put("#a", buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
                put("limit", JsonPrimitive(ENGAGEMENT_BATCH_LIMIT))
            })
            add(buildJsonObject {
                put("kinds", buildJsonArray {
                    add(JsonPrimitive(7))
                    add(JsonPrimitive(9735))
                    add(JsonPrimitive(1111))
                })
                put("#A", buildJsonArray { coords.forEach { add(JsonPrimitive(it)) } })
                put("limit", JsonPrimitive(ENGAGEMENT_BATCH_LIMIT))
            })
        }
    }.toString()
}

/** Extract the relay hint (index 2) from the first "e" tag in a repost's tags. */
fun extractRepostTargetRelay(tags: List<List<String>>): String? =
    tags.firstOrNull { it.getOrNull(0) == "e" }
        ?.getOrNull(2)
        ?.takeIf { it.isNotBlank() }

fun extractRepostTargetRelay(tagsJson: String): String? {
    return try {
        val parsed = NostrJson.parseToJsonElement(tagsJson).jsonArray
        val eTag = parsed.firstOrNull { it.jsonArray.getOrNull(0)?.jsonPrimitive?.content == "e" }
        eTag?.jsonArray?.getOrNull(2)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }
}

/** Extract the repost target event ID from the first "e" tag. */
fun extractRepostTargetId(tags: List<List<String>>): String? =
    tags.firstOrNull { it.getOrNull(0) == "e" }?.getOrNull(1)

fun extractRepostTargetId(tagsJson: String): String? {
    return try {
        val parsed = NostrJson.parseToJsonElement(tagsJson).jsonArray
        val eTag = parsed.firstOrNull { it.jsonArray.getOrNull(0)?.jsonPrimitive?.content == "e" }
        val result = eTag?.jsonArray?.getOrNull(1)?.jsonPrimitive?.content
        if (result == null) {
            Log.d("CardHydrator", "extractRepostTargetId: no e-tag found in ${parsed.size} tags, input=${tagsJson.take(200)}")
        }
        result
    } catch (e: Exception) {
        Log.w("CardHydrator", "extractRepostTargetId parse failed: ${e.message}, input=${tagsJson.take(200)}")
        null
    }
}

/** Extract quoted event IDs from nostr:nevent1.../nostr:note1... URIs in content. */
fun extractQuotedEventIds(content: String): List<String> {
    if (!content.contains("nostr:")) return emptyList()
    return NOSTR_URI_REGEX.findAll(content).mapNotNull { match ->
        if (Nip19FailureCache.isKnownBad(match.value)) return@mapNotNull null
        runCatching {
            when (val entity = Nip19Parser.uriToRoute(match.value)?.entity) {
                is NEvent -> entity.hex
                is NNote -> entity.hex
                else -> null
            }
        }.onFailure { Nip19FailureCache.markBad(match.value) }.getOrNull()
    }.toList()
}

/** Extract all p-tag pubkeys, retaining source order and duplicates. */
fun extractPTagPubkeys(tags: List<List<String>>): List<String> =
    tags.asSequence()
        .filter { it.getOrNull(0) == "p" }
        .mapNotNull { it.getOrNull(1) }
        .toList()

fun extractPTagPubkeys(tagsJson: String): List<String> {
    return try {
        NostrJson.parseToJsonElement(tagsJson).jsonArray
            .filter { it.jsonArray.getOrNull(0)?.jsonPrimitive?.content == "p" }
            .mapNotNull { it.jsonArray.getOrNull(1)?.jsonPrimitive?.content }
    } catch (_: Exception) { emptyList() }
}

/** Stable ordering over a captured viewport: visible, nearby, then older queued work. */
internal fun prioritizeEngagementTargets(
    targets: List<CardHydrator.EngagementTarget>, priorities: Map<String, Int>,
): List<CardHydrator.EngagementTarget> = targets.sortedBy { priorities[it.id] ?: 2 }

internal fun prioritizeEngagementBatches(
    batches: List<Pair<String, List<String>>>, priorities: Map<String, Int>,
): List<Pair<String, List<String>>> = batches.sortedBy { (_, ids) ->
    ids.minOfOrNull { priorities[it] ?: 2 } ?: 2
}

/** A wrapper's origin does not establish where its referenced target was observed. */
internal fun observedEngagementRelays(
    rowId: String, targetId: String, rowRelay: String, targetRelays: Collection<String>,
): Set<String> = normalizedRelayTargets(
    targetRelays + if (rowId == targetId) listOf(rowRelay) else emptyList(),
).toSet()

/** Exclude unrelated targets before batching so one source target cannot opt in its neighbours. */
internal fun engagementRelayTargets(
    candidates: List<String>, observedRelays: Set<String>, activeFeedRelay: String?,
): List<String> {
    val active = activeFeedRelay?.let(::normalizeRelayUrl)
    return normalizedRelayTargets(candidates).filter { relay -> relay != active || relay in observedRelays }
}

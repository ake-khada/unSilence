package com.unsilence.app.data.memory

import android.util.Log
// FeedRow, EventEntity, UserEntity are in the same package (data.memory.Models)
import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.data.network.MAX_NIP05_RELAY_URL_LENGTH
import com.unsilence.app.data.network.normalizeNip05RelayHint
import com.unsilence.app.data.network.NIP05_CACHE_CAP
import com.unsilence.app.data.network.NIP05_CACHE_RECORD_MAX_BYTES
import com.unsilence.app.data.network.Nip05VerificationCacheEntry
import com.unsilence.app.data.network.Nip05VerificationCacheKey
import com.unsilence.app.data.network.Nip05VerificationStatus
import com.unsilence.app.data.network.boundedNip05RelayHints
import com.unsilence.app.data.network.isValidAt
import com.unsilence.app.data.network.nip05VerificationCacheKey
import com.unsilence.app.data.relay.NostrJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.relay.NostrFilter
import com.unsilence.app.data.relay.PROFILE_NOTE_REPLY_EVENT_KIND_SET
import com.unsilence.app.data.relay.withParsedRepostMetadata
import com.unsilence.app.data.relay.TimelineRef
import com.unsilence.app.data.relay.TimelineService
import com.unsilence.app.data.relay.boundedSeenRelayHints
import com.unsilence.app.data.relay.boundedIdentitySearchCandidates
import com.unsilence.app.data.relay.deriveProfileRelayCount
import com.unsilence.app.data.relay.normalizeMonitoredRelayUrl
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.data.relay.normalizeRelayUrl
import com.unsilence.app.data.relay.parseNip22Threading
import com.unsilence.app.data.relay.parseNip51RelayTags
import com.unsilence.app.data.relay.parseNip65RelayTags
import com.unsilence.app.data.relay.profileMissingPicture
import com.unsilence.app.data.relay.profileDerivedBridgeOutbox
import com.unsilence.app.data.relay.shouldAcceptProfileRelayEvent
import com.unsilence.app.data.relay.wotProviderDescriptorFromTags
import com.unsilence.app.data.zap.AuthenticatedZapReceipt
import com.unsilence.app.data.zap.OwnZapServiceAuthority
import com.unsilence.app.data.zap.ZapReceiptDecision
import com.unsilence.app.data.zap.ZapReceiptRejection
import com.unsilence.app.data.zap.authenticateZapReceipt
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip04Dm.crypto.Nip04
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** V2 (TSV) header — kept for one-shot migration read of pre-V3 snapshots. */
private const val SNAPSHOT_VERSION = "SNAPSHOT_V2"

/** V3 binary snapshot magic — first 4 bytes of every V3 file. */
internal val SNAPSHOT_BINARY_MAGIC = byteArrayOf(0x55, 0x53, 0x4E, 0x53) // "USNS"
/** V13: event records carry a redundant tagsJson wire slot. V19 writes that
 *  slot empty and discards its legacy contents on restore; parsed tags are the
 *  sole in-memory representation.
 *  V14: a length-prefixed owner pubkey is stamped immediately after the 32-byte
 *  header. Restore rejects a snapshot whose owner differs from the current
 *  ownPubkey (foreign-account bleed guard). ≤V13 have no owner field and are
 *  trusted as legacy, restamped to V14 on next save. */
/** V15 appends the own-anon-zap pubkey set (private-zap self-recognition).
 *  V16 appends bounded device-authoritative NIP-11 relay identities.
 *  V17 retains the owner's raw kind-3 inside the FOLLOWS section.
 *  V18 appends the unacknowledged own kind-10000 mutation journal.
 *  V19 appends the bounded NIP-05 verification cache.
 *  V20 adds per-relay confirmed coverage and unresolved ranges to timelines. */
private const val SNAPSHOT_BINARY_VERSION = 20
/** Max retained own outgoing private-zap anon pubkeys (bounded, insertion-order eviction). */
private const val OWN_ANON_ZAP_CAP = 500
private const val ZAP_AUTH_RECORDED_IDS_MAX = 8_192
private const val ZAP_AUTH_RECORDED_IDS_TRIM = 2_048
private const val RELAY_IDENTITY_CAP = 3_000
private const val PENDING_MUTE_OWNER_CAP = 4
private const val PENDING_MUTE_CHANGE_CAP = 100_000
/** Thrown by restoreSnapshotBinary when a V14+ snapshot's stamped owner pubkey
 *  differs from the current session's ownPubkey — a foreign-account snapshot must
 *  not bleed into this user's MES. Thrown before any MES insertion, so the store
 *  stays empty; SnapshotScheduler catches this, deletes the file, and starts fresh. */
class SnapshotOwnerMismatchException(
    val snapshotOwner: String,
    val currentOwner: String,
) : IOException(
    "Snapshot owner ${snapshotOwner.take(8)}… != current ${currentOwner.take(8)}…",
)

/** Max engaged event IDs persisted per action type (react/repost/zap). */
private const val PERSISTED_ENGAGED_CAP = 10_000
private const val SNAPSHOT_HEADER_SIZE = 32 // bytes
/** Defensive cap on per-string length read from snapshot (1 MB). */
private const val MAX_SNAPSHOT_STR_LEN = 1024 * 1024

private const val PENDING_RELAYS_CAP = 1_000
private const val PENDING_RELAYS_TRIM = 200
/** Disk warm-cache limits are deliberately lower than the in-memory kind caps. */
internal const val PERSISTED_CONTENT_EVENT_CAP = 5_000
/** Owner profile-timeline content is anchored ahead of the shared warm-cache band. */
internal const val PERSISTED_OWN_CONTENT_CAP = 750
internal const val PERSISTED_NON_CONTENT_LRU_CAP = 1_000
internal const val PERSISTED_FOLLOWS_LRU_CAP = 500
internal const val PERSISTED_FOLLOWS_PAYLOAD_BYTE_CAP = 3 * 1024 * 1024
internal const val FOLLOWS_ACCESS_INDEX_CAP = 1_000
internal const val FOLLOWS_ACCESS_INDEX_TRIM = 200

/** Atomic view of the materialized kind-3 state used by safe local mutations. */
internal data class FollowsSnapshot(
    val follows: Set<String>,
    val createdAt: Long?,
    val retainedContactList: NostrEvent? = null,
)

private const val FEED_ROW_CACHE_CAP = 2000
private const val ACTOR_INDEX_CAP = 1_000
private const val ACTOR_TARGETS_CAP = 500
private const val PROFILE_CAP = 2_000
/** Defensive cap on matching candidates materialized for the final trust-aware ranking pass. */
private const val SEARCH_PROFILE_MATCH_CAP = 5_000
private const val PROFILE_ANCHOR_RECENT_EVENTS = 500
/** Backoff after a profile trim pass evicts nothing. When everything over
 *  [PROFILE_CAP] is anchored (typical mid-restore: every restored profile's
 *  author has events in idsByPubkey), candidates stay empty until anchors or
 *  access patterns change — re-scanning per kind-0 insert is a quadratic
 *  livelock (7.5min cold restore on a 37MB snapshot, validated on device). */
private const val PROFILE_TRIM_NOOP_BACKOFF_MS = 60_000L
internal const val MAX_FUTURE_DRIFT_SECONDS = 60L
private const val EVICTION_SAFETY_SWEEP_INTERVAL = 5_000
internal const val WOT_ASSERTION_CAP = 5_000
private const val WOT_ASSERTION_TRIM = 500
internal const val DELETION_TOMBSTONE_CAP = 5_000
internal const val DELETION_TOMBSTONE_TRIM = 500
internal const val MAX_DELETION_TARGETS = 100
internal const val MAX_DELETION_COORDINATE_CHARS = 1_024
internal const val OWN_DELETION_HISTORY_CAP = 500
internal const val OWN_DELETION_HISTORY_TRIM = 50
internal const val OWN_DELETION_MAX_CHARS = 16 * 1024
internal const val OWN_DELETION_MAX_TAG_FIELDS = 512
private val CONTENT_KINDS = setOf(
    1, 6, 7, 1018, 1068, 9734, 9735, 16, 20, 21, 22, 34235, 34236, 30023, 1111, 9802,
)
private val OWN_PROFILE_CONTENT_KINDS = PROFILE_NOTE_REPLY_EVENT_KIND_SET + 30023

private val NOTIFICATION_KINDS = setOf(1, 6, 7, 1018, 9735, 16, 1111)
// Kind-5 keeps only tombstones plus a separate, bounded owner history for snapshots.
private val DERIVED_ONLY_KINDS = setOf(5, 30166, 30382)
// Some clients use kind-1111 comments on ordinary notes too; threads and counts share this gate.
private val COUNTED_NIP22_PARENT_KINDS = setOf(1, 21, 22, 1068, 34235, 34236, 1111)

/** Live-memory caps. Snapshot persistence has separate, lower bounds. */
internal val CONTENT_EVENT_KIND_CAPS = mapOf(
    1 to 5_000,      // notes (roots + replies combined)
    6 to 1_000,      // reposts
    16 to 1_000,     // generic reposts (NIP-18)
    7 to 1_000,      // reactions (reconstructible)
    1018 to 1_000,   // poll responses (reconstructible)
    20 to 500,       // pictures
    21 to 500,       // videos
    22 to 500,       // short-form videos
    34235 to 500,    // addressable videos
    34236 to 500,    // addressable short-form videos
    9734 to 250,     // zap requests (reconstructible)
    9735 to 250,     // zap receipts (reconstructible)
    30023 to 500,    // articles
    9802 to 250,     // highlights
)

/** Policy labels for requested-last selection, covered retirement and eviction metrics. */
internal enum class ContentEvictionTier(val number: Int) {
    REQUESTED_REFERENCE(0),
    FOLLOWED_AUTHOR(1),
    TIMELINE_REFERENCED(2),
    ORDINARY(3),
}

internal data class ContentEvictionCandidate(
    val entry: EventEntry,
    val tier: ContentEvictionTier,
    val lastTouchedAt: Long,
)

internal data class ContentAdmissionVictim(
    val eventId: String,
    val tier: ContentEvictionTier,
)

/**
 * Bounded access-order index used to choose one victim before a novel content
 * event is fully indexed. Followed, timeline and ordinary content share one
 * queue per kind; requested references are last resort. Reclassification within
 * a queue preserves recency. Anchors and queue membership are checked lazily.
 */
internal class ContentAdmissionIndex(private val lock: Any = Any()) {
    private class KindQueues {
        val tierById = HashMap<String, ContentEvictionTier>()
        val requested = java.util.LinkedHashMap<String, Unit>(16, 0.75f, true)
        val shared = java.util.LinkedHashMap<String, Unit>(16, 0.75f, true)

        fun queue(tier: ContentEvictionTier): java.util.LinkedHashMap<String, Unit> =
            when (tier) {
                ContentEvictionTier.REQUESTED_REFERENCE -> requested
                else -> shared
            }

        fun track(eventId: String, tier: ContentEvictionTier) {
            val previous = tierById.put(eventId, tier)
            val nextQueue = queue(tier)
            if (previous != null) {
                val previousQueue = queue(previous)
                if (previousQueue === nextQueue) return
                previousQueue.remove(eventId)
            }
            nextQueue[eventId] = Unit
        }

        fun remove(eventId: String) {
            tierById.remove(eventId)?.let { queue(it).remove(eventId) }
        }
    }

    private val queuesByKind = HashMap<Int, KindQueues>()

    fun track(eventId: String, kind: Int, tier: ContentEvictionTier?) {
        synchronized(lock) {
            val queues = queuesByKind[kind]
            if (tier == null) {
                queues?.remove(eventId)
                return
            }
            (queues ?: KindQueues().also { queuesByKind[kind] = it }).track(eventId, tier)
        }
    }

    fun touch(eventId: String, kind: Int) {
        synchronized(lock) {
            val queues = queuesByKind[kind] ?: return
            val tier = queues.tierById[eventId] ?: return
            // Access-order LinkedHashMap.get relinks without allocating a node.
            queues.queue(tier)[eventId]
        }
    }

    fun remove(eventId: String, kind: Int) {
        synchronized(lock) { queuesByKind[kind]?.remove(eventId) }
    }

    fun clear() {
        synchronized(lock) { queuesByKind.clear() }
    }

    fun size(kind: Int): Int = synchronized(lock) {
        queuesByKind[kind]?.tierById?.size ?: 0
    }

    /**
     * Reserve the next victim and remove it from the index. [classify] returns
     * null for missing or anchored events. Moving between requested and shared
     * queues restarts selection; label changes within shared preserve order.
     */
    fun pollVictim(
        kind: Int,
        cap: Int,
        isProtected: (String) -> Boolean = { false },
        onSkippedProtected: (String, ContentEvictionTier) -> Unit = { _, _ -> },
        classify: (String) -> ContentEvictionTier?,
    ): ContentAdmissionVictim? {
        require(cap >= 0)
        synchronized(lock) {
            val queues = queuesByKind[kind] ?: return null
            while (queues.tierById.size > cap) {
                var reclassified = false
                for (tier in EVICTION_ORDER) {
                    val queue = queues.queue(tier)
                    // Protected entries count against the cap. Revalidate their
                    // classification before reporting covered-retirement blockers.
                    val eventId = queue.keys.firstOrNull { id ->
                        val currentTier = classify(id)
                        if (currentTier == null || queues.queue(currentTier) !== queue) true
                        else if (isProtected(id)) {
                            onSkippedProtected(id, currentTier)
                            false
                        } else true
                    } ?: continue
                    val currentTier = classify(eventId)
                    when {
                        currentTier == null -> {
                            queues.remove(eventId)
                            reclassified = true
                        }
                        queues.queue(currentTier) !== queue -> {
                            queues.track(eventId, currentTier)
                            reclassified = true
                        }
                        else -> {
                            queues.remove(eventId)
                            return ContentAdmissionVictim(eventId, currentTier)
                        }
                    }
                    break
                }
                if (!reclassified) return null
            }
            return null
        }
    }

    private companion object {
        val EVICTION_ORDER = listOf(
            ContentEvictionTier.ORDINARY,
            ContentEvictionTier.REQUESTED_REFERENCE,
        )
    }
}

/**
 * Chooses the excess entries to evict. All mutable inputs must be snapshots.
 * Candidate fields are materialized before sorting so the comparator never
 * reads a concurrently-mutated map (which can violate TimSort's contract).
 */
internal fun selectContentEvictionCandidates(
    entries: List<EventEntry>,
    cap: Int,
    authorsByEventId: Map<String, String>,
    followedPubkeys: Set<String>,
    timelineReferencedIds: Set<String>,
    lastTouchedAt: Map<String, Long>,
    requestedIds: Set<String> = emptySet(),
    displayedIds: Set<String> = emptySet(),
): List<ContentEvictionCandidate> {
    require(cap >= 0)
    val excess = entries.size - cap
    if (excess <= 0) return emptyList()

    val materialized = entries.filter { it.id !in displayedIds }.map { entry ->
        val author = authorsByEventId[entry.id]
        val tier = when {
            entry.id in requestedIds -> ContentEvictionTier.REQUESTED_REFERENCE
            author != null && author in followedPubkeys -> ContentEvictionTier.FOLLOWED_AUTHOR
            entry.id in timelineReferencedIds -> ContentEvictionTier.TIMELINE_REFERENCED
            else -> ContentEvictionTier.ORDINARY
        }
        ContentEvictionCandidate(
            entry = entry,
            tier = tier,
            lastTouchedAt = lastTouchedAt[entry.id] ?: 0L,
        )
    }

    // Shared recency order, then active requests; ID is a stable final key.
    return materialized
        .sortedWith(
            compareBy<ContentEvictionCandidate> { it.tier == ContentEvictionTier.REQUESTED_REFERENCE }
                .thenBy { it.lastTouchedAt }
                .thenBy { it.entry.id },
        )
        .take(excess)
}

internal data class SnapshotEventSelection(
    val nonContentEvents: List<NostrEvent>,
    val contentEvents: List<NostrEvent>,
    val nonContentCandidateCount: Int,
    val contentCandidateCount: Int,
    val anchoredNonContentCount: Int,
    val ownProfileContentCandidateCount: Int,
    val anchoredOwnProfileContentCount: Int,
)

internal fun selectSnapshotEventsForPersistence(
    events: Collection<NostrEvent>,
    ownPubkey: String?,
    followedPubkeys: Set<String>,
    lastTouchedAt: Map<String, Long>,
    contentCap: Int = PERSISTED_CONTENT_EVENT_CAP,
    ownContentCap: Int = PERSISTED_OWN_CONTENT_CAP,
    nonContentLruCap: Int = PERSISTED_NON_CONTENT_LRU_CAP,
): SnapshotEventSelection {
    require(contentCap >= 0)
    require(ownContentCap >= 0)
    require(nonContentLruCap >= 0)

    val anchoredPubkeys = HashSet<String>(followedPubkeys.size + 1).apply {
        addAll(followedPubkeys)
        ownPubkey?.let(::add)
    }
    val ownProfileContentCandidates = ArrayList<NostrEvent>()
    val sharedContentCandidates = ArrayList<NostrEvent>()
    val anchoredNonContent = ArrayList<NostrEvent>()
    val lruNonContent = ArrayList<NostrEvent>()

    for (event in events) {
        when {
            event.kind == 3 -> Unit // Persisted in the dedicated follows section.
            event.kind in OWN_PROFILE_CONTENT_KINDS && event.pubkey == ownPubkey ->
                ownProfileContentCandidates.add(event)
            event.kind in CONTENT_KINDS -> sharedContentCandidates.add(event)
            event.pubkey in anchoredPubkeys -> anchoredNonContent.add(event)
            else -> lruNonContent.add(event)
        }
    }

    val newestFirst = compareByDescending<NostrEvent> { it.createdAt }.thenBy { it.id }
    ownProfileContentCandidates.sortWith(newestFirst)
    sharedContentCandidates.sortWith(newestFirst)
    anchoredNonContent.sortWith(newestFirst)

    // Profile-timeline content has an independent owner anchor so old posts
    // cannot be displaced by feed traffic or the owner's own high-volume
    // reactions/zap requests. The anchor still counts against the total
    // content budget, and owner profile overflow is deliberately excluded
    // from the shared band so [ownContentCap] remains a real upper bound.
    val anchoredOwnProfileContent =
        ownProfileContentCandidates.take(minOf(ownContentCap, contentCap))
    val sharedContentBudget = (contentCap - anchoredOwnProfileContent.size).coerceAtLeast(0)

    // Snapshot mutable touch values before sorting. Reading the live CHM from a
    // comparator can violate TimSort's ordering contract while hydration updates it.
    val touchSnapshot = HashMap<String, Long>(lruNonContent.size)
    for (event in lruNonContent) {
        touchSnapshot[event.id] = lastTouchedAt[event.id] ?: event.firstSeenAt
    }
    lruNonContent.sortWith(
        compareByDescending<NostrEvent> { touchSnapshot[it.id] ?: it.firstSeenAt }
            .thenByDescending { it.createdAt }
            .thenBy { it.id },
    )

    return SnapshotEventSelection(
        nonContentEvents = anchoredNonContent + lruNonContent.take(nonContentLruCap),
        contentEvents = anchoredOwnProfileContent + sharedContentCandidates.take(sharedContentBudget),
        nonContentCandidateCount = anchoredNonContent.size + lruNonContent.size,
        contentCandidateCount = ownProfileContentCandidates.size + sharedContentCandidates.size,
        anchoredNonContentCount = anchoredNonContent.size,
        ownProfileContentCandidateCount = ownProfileContentCandidates.size,
        anchoredOwnProfileContentCount = anchoredOwnProfileContent.size,
    )
}

internal data class SnapshotFollowsEntry(
    val pubkey: String,
    val followedPubkeys: Set<String>,
    val createdAt: Long,
)

internal data class SnapshotFollowsSelection(
    val entries: List<SnapshotFollowsEntry>,
    val candidateCount: Int,
    val anchoredCount: Int,
)

internal fun selectSnapshotFollowsForPersistence(
    followsByPubkey: Map<String, Set<String>>,
    followsCreatedAt: Map<String, Long>,
    followsAccessedAt: Map<String, Long>,
    ownPubkey: String?,
    followedPubkeys: Set<String>,
    lruCap: Int = PERSISTED_FOLLOWS_LRU_CAP,
    payloadByteCap: Int = PERSISTED_FOLLOWS_PAYLOAD_BYTE_CAP,
): SnapshotFollowsSelection {
    require(lruCap >= 0)
    require(payloadByteCap >= 0)
    val anchored = ArrayList<SnapshotFollowsEntry>()
    val lru = ArrayList<SnapshotFollowsEntry>()
    for ((pubkey, follows) in followsByPubkey) {
        val entry = SnapshotFollowsEntry(
            pubkey = pubkey,
            followedPubkeys = follows,
            createdAt = followsCreatedAt[pubkey] ?: 0L,
        )
        if (pubkey == ownPubkey) anchored.add(entry) else lru.add(entry)
    }
    anchored.sortBy { it.pubkey }

    val accessSnapshot = HashMap<String, Long>(lru.size)
    for (entry in lru) {
        accessSnapshot[entry.pubkey] =
            followsAccessedAt[entry.pubkey] ?: (entry.createdAt * 1_000L)
    }
    lru.sortWith(
        compareByDescending<SnapshotFollowsEntry> { it.pubkey in followedPubkeys }
            .thenByDescending {
            accessSnapshot[it.pubkey] ?: (it.createdAt * 1_000L)
        }.thenByDescending { it.createdAt }
            .thenBy { it.pubkey },
    )
    var selectedPayloadBytes = 0
    val selectedLru = ArrayList<SnapshotFollowsEntry>(minOf(lruCap, lru.size))
    for (entry in lru) {
        if (selectedLru.size >= lruCap) break
        val entryBytes = snapshotFollowsEntryBinarySize(entry)
        if (entryBytes > payloadByteCap - selectedPayloadBytes) continue
        selectedLru.add(entry)
        selectedPayloadBytes += entryBytes
    }
    return SnapshotFollowsSelection(
        entries = anchored + selectedLru,
        candidateCount = followsByPubkey.size,
        anchoredCount = anchored.size,
    )
}

internal fun snapshotFollowsEntryBinarySize(entry: SnapshotFollowsEntry): Int {
    var bytes = Int.SIZE_BYTES + entry.pubkey.toByteArray(Charsets.UTF_8).size +
        Long.SIZE_BYTES + Int.SIZE_BYTES
    for (followedPubkey in entry.followedPubkeys) {
        bytes += Int.SIZE_BYTES + followedPubkey.toByteArray(Charsets.UTF_8).size
    }
    return bytes
}

internal fun selectFollowsAccessKeysToPrune(
    accessTimes: Map<String, Long>,
    livePubkeys: Set<String>,
    ownPubkey: String?,
    cap: Int = FOLLOWS_ACCESS_INDEX_CAP,
    trim: Int = FOLLOWS_ACCESS_INDEX_TRIM,
): Set<String> {
    require(cap > 0)
    require(trim in 1..cap)

    val stale = accessTimes.keys.filterTo(mutableSetOf()) { it !in livePubkeys }
    val liveCount = accessTimes.size - stale.size
    val overflow = (liveCount - (cap - trim)).coerceAtLeast(0)
    if (overflow == 0) return stale

    accessTimes.entries.asSequence()
        .filter { (pubkey, _) -> pubkey in livePubkeys && pubkey != ownPubkey }
        .sortedWith(compareBy<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        .take(overflow)
        .mapTo(stale) { it.key }
    return stale
}

internal data class SnapshotSectionSizes(
    val headerBytes: Int,
    val followsBytes: Int,
    val eventsBytes: Int,
    val aggregatesBytes: Int,
    val relayHealthBytes: Int,
    val timelinesBytes: Int,
    val tailBytes: Int,
    val totalBytes: Int,
    val eventCount: Int,
    val nonContentEventCount: Int,
    val nonContentCandidateCount: Int,
    val anchoredNonContentCount: Int,
    val contentEventCount: Int,
    val contentCandidateCount: Int,
    val anchoredOwnProfileContentCount: Int,
    val ownProfileContentCandidateCount: Int,
    val followsEntryCount: Int,
    val followsCandidateCount: Int,
    val anchoredFollowsCount: Int,
)

@Singleton
class MemoryEventStore @Inject constructor(
    private val keyProvider: MuteKeyProvider,
    private val timelineServiceProvider: javax.inject.Provider<TimelineService>,
) : com.unsilence.app.data.relay.RelayMetadataSource {

    companion object {
        const val FOLLOWER_COUNT_TTL_SECONDS = 86_400L
    }

    // ─── Primary store ──────────────────────────────────────────────────────
    private val eventsById = ConcurrentHashMap<String, NostrEvent>()

    // ─── Indexes (X-plus, maintained on insert) ─────────────────────────────
    private val idsByKind = ConcurrentHashMap<Int, MutableSet<String>>()
    private val idsByPubkey = ConcurrentHashMap<String, MutableSet<String>>()
    private val idsByReplyTarget = ConcurrentHashMap<String, MutableSet<String>>()
    /** Addressable coordinate ⇄ content event id. The article-era names are retained
     *  to avoid a risky migration; maps are kind-agnostic and also cover NIP-71 video. */
    private val articleIdByCoord = ConcurrentHashMap<String, String>()
    private val articleCoordById = ConcurrentHashMap<String, String>()
    /** Addressable content coordinate → ids of NIP-22 kind-1111 comments rooted by `A`. */
    private val commentIdsByCoord = ConcurrentHashMap<String, MutableSet<String>>()
    private val recentByCreatedAt = ConcurrentSkipListSet<EventEntry>(
        compareByDescending<EventEntry> { it.createdAt }.thenBy { it.id },
    )

    // ─── Relay hints index (populated on insert from e-tag hints + provenance) ──
    /** Per-event-ID set of relay URLs where the event might be found.
     *  Populated from (1) the source relay that delivered an event referencing
     *  this ID via an e-tag, and (2) explicit NIP-10/NIP-18 relay hints in
     *  e-tag position [2]. Read via [relayHintsForEvent]. */
    private val relayHintsForEvent = ConcurrentHashMap<String, MutableSet<String>>()

    /** Immutable snapshot of relay hints for [eventId], or empty. */
    fun relayHintsForEvent(eventId: String): Set<String> =
        relayHintsForEvent[eventId]?.toSet() ?: emptySet()

    /** Index e-tag relay hints + provenance for an event's referenced targets. */
    private fun indexRelayHints(event: NostrEvent) {
        val sourceRelay = event.relaysSeen.firstOrNull() ?: event.relayUrl
        if (sourceRelay.isBlank()) return
        for (tag in event.tags) {
            if (tag.size < 2 || tag[0] != "e") continue
            val targetId = tag[1]
            if (targetId.isBlank()) continue
            val hints = relayHintsForEvent.computeIfAbsent(targetId) { ConcurrentHashMap.newKeySet() }
            hints += sourceRelay
            val explicit = tag.getOrNull(2)
                ?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
                ?.let { normalizeRelayUrl(it) }
            if (explicit != null) hints += explicit
        }
    }

    // ─── LRU touch tracking (eviction priority) ──────────────────────────
    /**
     * Last-access timestamp per event id (epoch ms).
     * Updated on insert, snapshot restore, warm-zone hydration, and lookupEvent.
     * Eviction sorts candidates ascending by this value — least-recently-touched first.
     */
    private val lastTouchedAt = ConcurrentHashMap<String, Long>()
    private val contentPolicyLock = Any()
    private val contentAdmissionIndex = ContentAdmissionIndex(contentPolicyLock)
    private val displayWindows = DisplayWindowRetention(contentPolicyLock)
    private val requestedEvents = RequestedEventRetention()

    /** One surface's visible rows and resolved engagement targets, with IDs only. */
    inner class DisplayWindow internal constructor() : AutoCloseable {
        private val lease = displayWindows.acquire()

        fun update(
            rows: List<Pair<String, String>>,
            visibleRowIds: Set<String>,
        ) = synchronized(contentPolicyLock) {
            val selected = rows.asSequence()
                .take(DISPLAY_WINDOW_ROW_LIMIT).toList()
            val ids = selected.flatMap { listOf(it.first, it.second) }.toSet()
            val visibleIds = selected.filter { it.first in visibleRowIds }
                .flatMap { listOf(it.first, it.second) }.toSet()
            if (lease.update(ids, visibleIds)) {
                markTouched(visibleIds.filter { eventsById.containsKey(it) })
            }
        }

        override fun close() = lease.close()

        fun setActive(active: Boolean) = lease.setActive(active)

        /** Restore a retired soft window and activate it in one eviction transaction. */
        fun activate(rows: List<Pair<String, String>>, visibleRowIds: Set<String>) = synchronized(contentPolicyLock) {
            // Only restore bodies still held: deletion/account cleanup is authoritative,
            // and an already reclaimed body is recovered by the existing fetch path.
            val retained = rows.filter { eventsById.containsKey(it.first) }.map { (id, target) ->
                id to target.takeIf { eventsById.containsKey(it) }.orEmpty().ifEmpty { id }
            }
            update(retained, visibleRowIds)
            lease.setActive(true)
        }
    }

    fun openDisplayWindow(): DisplayWindow = DisplayWindow()

    internal fun displayPriorities(): Map<String, Int> = displayWindows.priorities()

    /** One existing hydration coordinator; IDs only, no retained eviction journal. */
    @Volatile internal var engagementEvicted: ((Set<String>) -> Unit)? = null

    private fun displayProtection(event: NostrEvent): ReadingProtection {
        var priority = displayWindows.priority(event.id)
        val target = when (event.kind) {
            6, 16 -> repostTargetId(event)
            7 -> reactionTargetId(event)
            9735 -> authenticatedZapReceiptsById[event.id]?.targetId
            else -> null
        }
        if (target != null) {
            displayWindows.priority(articleIdByCoord[target] ?: target)?.let {
                priority = minOf(priority ?: it, it)
            }
        }
        return when (priority) {
            0, 1 -> ReadingProtection.WINDOW
            2 -> ReadingProtection.COVERED
            else -> ReadingProtection.NONE
        }
    }

    /** Derived for a single decision, never stored in the admission queues. */
    private enum class ReadingProtection { WINDOW, VISIBLE_REPLY, REQUESTED, NEARBY_REPLY, COVERED, NONE }

    private fun readingTargetProtection(target: String): ReadingProtection {
        val id = articleIdByCoord[target] ?: target
        val display = when (displayWindows.priority(id)) {
            0 -> ReadingProtection.VISIBLE_REPLY
            1 -> ReadingProtection.NEARBY_REPLY
            2 -> ReadingProtection.COVERED
            else -> ReadingProtection.NONE
        }
        return if (requestedEvents.contains(id)) minOf(display, ReadingProtection.REQUESTED) else display
    }

    private fun readingProtection(
        event: NostrEvent,
        ancestors: Set<String>? = null,
        resolvedTargets: MutableMap<String, ReadingProtection>? = null,
    ): ReadingProtection {
        var result = displayProtection(event)
        if (result == ReadingProtection.WINDOW || !isConversationReply(event)) return result
        if (ancestors != null) {
            // The incoming reply's ancestry was already resolved for invalidation.
            for (target in ancestors) {
                if (target != event.id) result = minOf(result, readingTargetProtection(target))
                if (result == ReadingProtection.VISIBLE_REPLY) break
            }
        } else {
            forEachReplyIndexTarget(event) {
                result = minOf(result, resolveReadingTarget(it, resolvedTargets))
            }
            articleCommentCoordinate(event)?.let {
                result = minOf(result, resolveReadingTarget(it, resolvedTargets))
            }
        }
        return result
    }

    private fun resolveReadingTarget(
        target: String,
        resolvedTargets: MutableMap<String, ReadingProtection>?,
    ): ReadingProtection {
        resolvedTargets?.get(target)?.let { return it }
        var result = readingTargetProtection(target)
        val parent = eventsById[articleIdByCoord[target] ?: target]
        if (result != ReadingProtection.VISIBLE_REPLY && parent != null && isConversationReply(parent)) {
            val ancestors = conversationInvalidationTargets(parent) { id ->
                id != parent.id && resolvedTargets?.containsKey(id) == true
            }
            for (id in ancestors) {
                result = minOf(result, readingTargetProtection(id), resolvedTargets?.get(id) ?: ReadingProtection.NONE)
                if (result == ReadingProtection.VISIBLE_REPLY) break
            }
        }
        // Only cache this fully resolved target, never assign its result to
        // every visited ancestor: unrelated branches need their own answer.
        resolvedTargets?.put(target, result)
        return result
    }

    /** Caller owns the lease until lookup completes/cancels or its thread hides.
     * At most 32 distinct targets receive priority; kind caps are unchanged. */
    fun retainRequestedEvent(eventId: String?): AutoCloseable {
        val lease = synchronized(contentPolicyLock) { requestedEvents.acquire(eventId) }
        if (eventId == null) return lease
        reclassifyRequestedEvent(eventId)
        return AutoCloseable {
            synchronized(contentPolicyLock) { lease.close() }
            // Downgrades must be eager: a stale highest-priority queue entry
            // might otherwise never be examined while lower tiers keep arriving.
            reclassifyRequestedEvent(eventId)
        }
    }

    private fun reclassifyRequestedEvent(id: String) {
        val kind = eventsById[id]?.kind ?: return
        val lock = contentMutationLocks[kind] ?: return
        synchronized(lock) {
            val event = eventsById[id] ?: return
            contentAdmissionIndex.track(id, kind, contentAdmissionTier(event))
        }
    }
    /**
     * Admission and secondary indexing form one mutation transaction. Hot and
     * cold EventProcessor drainers run concurrently; without a per-kind lock,
     * one drainer can reserve another drainer's just-tracked event before that
     * event has reached its secondary indexes, leaving orphan index entries.
     */
    private val contentMutationLocks = CONTENT_EVENT_KIND_CAPS.keys.associateWith { Any() }

    // ─── Derived aggregates (incrementally maintained) ──────────────────────
    private val repostCounts = ConcurrentHashMap<String, Int>()
    private val statsUpdatedAt = ConcurrentHashMap<String, Long>()

    /** The sole receipt sidecar consumed by totals, drawers, and notifications. */
    private val authenticatedZapReceiptsById = ConcurrentHashMap<String, AuthenticatedZapReceipt>()
    @Volatile private var ownZapServiceAuthority: OwnZapServiceAuthority =
        OwnZapServiceAuthority.Unavailable
    private val zapAuthRecordedIds = ConcurrentHashMap.newKeySet<String>()
    private val zapAuthFinalized = AtomicLong(0)
    private val zapAuthGate2Rejected = AtomicLong(0)

    // ─── Engagement contributor indexes (per-target breakdowns for drawer) ──
    private val repostPubkeysByTarget = ConcurrentHashMap<String, MutableSet<String>>()
    private val reactionsByTarget = ConcurrentHashMap<String, MutableSet<ReactionInfo>>()
    private val zapDetailsByTarget = ConcurrentHashMap<String, MutableList<ZapDetail>>()

    // Anon pubkeys of OUR OWN outgoing private zaps. A private zap to another
    // user is anon-signed, so its kind-9735 receipt carries the anon pubkey, not
    // ours; we record it here so handleZapReceipt can promote that receipt's
    // sender → own (sender-local only; never published). Bounded, insertion-order
    // eviction, persisted (V15) since the optimistic drawer row also persists and
    // the receipt can arrive in a later session. Matched entries remain bounded so
    // self-recognition is stable when an authenticated receipt is restored later.
    private val ownAnonZapPubkeys = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private fun addOwnAnonZap(anon: String) {
        synchronized(ownAnonZapPubkeys) {
            ownAnonZapPubkeys.add(anon)
            while (ownAnonZapPubkeys.size > OWN_ANON_ZAP_CAP) {
                ownAnonZapPubkeys.remove(ownAnonZapPubkeys.iterator().next())
            }
        }
    }

    private fun isOwnAnonZap(anon: String): Boolean =
        synchronized(ownAnonZapPubkeys) { anon in ownAnonZapPubkeys }

    // ─── Notification recipient index (M4) ────────────────────────────────

    private data class NotifEntry(val createdAt: Long, val eventId: String)
        : Comparable<NotifEntry> {
        override fun compareTo(other: NotifEntry): Int {
            val c = other.createdAt.compareTo(createdAt)
            return if (c != 0) c else eventId.compareTo(other.eventId)
        }
    }

    /**
     * Per-recipient sorted notification index. Populated at insert time
     * (insertCore + insertFromSnapshot, both via indexNotificationRecipients)
     * for any kind-1/6/7/9735 event carrying p-tags. Iteration is in
     * createdAt-DESC order; sort tiebreak by eventId for stability.
     */
    private val notifIdsByRecipient =
        ConcurrentHashMap<String, ConcurrentSkipListSet<NotifEntry>>()

    /**
     * Per-recipient notification version signal. Drives notificationsFlow
     * without bumping when irrelevant events arrive.
     */
    private val notificationSignalByRecipient =
        ConcurrentHashMap<String, MutableStateFlow<Long>>()

    private fun notificationSignalFor(recipient: String): MutableStateFlow<Long> =
        notificationSignalByRecipient.computeIfAbsent(recipient) {
            MutableStateFlow(0L)
        }

    private fun bumpNotificationSignal(recipient: String) {
        notificationSignalFor(recipient).value = System.nanoTime()
    }

    private fun pollIdForResponse(event: NostrEvent): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)

    private fun notificationRecipients(event: NostrEvent): Set<String> {
        if (event.kind == 1018) {
            val pollId = pollIdForResponse(event) ?: return emptySet()
            val poll = eventsById[pollId]?.takeIf { it.kind == 1068 } ?: return emptySet()
            val optionIds = poll.tags.asSequence()
                .filter { it.size >= 2 && it[0] == "option" }
                .map { it[1] }
                .toSet()
            val hasValidChoice = event.tags.any {
                it.size >= 2 && it[0] == "response" && it[1] in optionIds
            }
            if (!hasValidChoice) return emptySet()
            return setOf(poll.pubkey)
        }
        return event.tags.asSequence()
            .filter { it.size >= 2 && it[0] == "p" && it[1].length == 64 }
            .map { it[1] }
            .toSet()
    }

    /** Index notification recipients and bump only the affected recipient flows. */
    private fun indexNotificationRecipients(
        event: NostrEvent,
        backfillPollResponses: Boolean = true,
    ) {
        if (event.kind == 9735 && !authenticatedZapReceiptsById.containsKey(event.id)) return
        // Responses can arrive before their poll. Once the poll lands, backfill
        // those response indexes so e-tag-only vote notifications are not lost.
        if (event.kind == 1068 && backfillPollResponses) {
            for (responseId in idsByKind[1018].orEmpty()) {
                val response = eventsById[responseId] ?: continue
                if (pollIdForResponse(response) == event.id) indexNotificationRecipients(response)
            }
            return
        }
        if (event.kind !in NOTIFICATION_KINDS) return
        for (recipient in notificationRecipients(event)) {
            notifIdsByRecipient
                .computeIfAbsent(recipient) { ConcurrentSkipListSet() }
                .add(NotifEntry(event.createdAt, event.id))
            bumpNotificationSignal(recipient)
        }
    }

    /**
     * Remove [event] from any recipient indexes it currently appears in.
     * Called during eviction.
     */
    private fun deindexNotificationRecipients(event: NostrEvent) {
        if (event.kind !in NOTIFICATION_KINDS) return
        val entry = NotifEntry(event.createdAt, event.id)
        for (recipient in notificationRecipients(event)) {
            val set = notifIdsByRecipient[recipient] ?: continue
            if (set.remove(entry)) bumpNotificationSignal(recipient)
        }
    }

    /**
     * Rebuild [notifIdsByRecipient] from [eventsById]. Called once at the
     * end of snapshot restore. Idempotent.
     */
    fun rebuildNotificationIndex() {
        notifIdsByRecipient.clear()
        for ((_, event) in eventsById) {
            if (event.kind !in NOTIFICATION_KINDS) continue
            if (event.kind == 9735 && !authenticatedZapReceiptsById.containsKey(event.id)) continue
            for (recipient in notificationRecipients(event)) {
                notifIdsByRecipient
                    .computeIfAbsent(recipient) { ConcurrentSkipListSet() }
                    .add(NotifEntry(event.createdAt, event.id))
            }
        }
        for (recipient in notifIdsByRecipient.keys) {
            bumpNotificationSignal(recipient)
        }
    }

    // ─── NIP-57 private zap decrypt sidecar ─────────────────────────────────
    /**
     * Decrypted and inner-signature-verified NIP-57 private zaps, keyed by
     * kind-9735 event id. Populated after async decrypt + authentication.
     */
    private val verifiedPrivateZapsById = ConcurrentHashMap<String, VerifiedPrivateZap>()
    private val privateZapPendingSignal = MutableStateFlow(0L)

    /**
     * Derivable pending work. A dedicated replaying generation gives late collectors
     * the current set without rescanning receipts on unrelated engagement updates.
     */
    val pendingPrivateZapDecrypts: Flow<Set<PendingPrivateZapDecrypt>>
        get() = privateZapPendingSignal
            .map { pendingPrivateZapDecryptsSnapshot() }
            .distinctUntilChanged()

    // ─── Actor-side action indexes (Tier 4: "what have I done?") ───────────
    // Key: actor pubkey → Set<target event ID>
    private val reactedTargetsByActor = ConcurrentHashMap<String, MutableSet<String>>()
    private val repostedTargetsByActor = ConcurrentHashMap<String, MutableSet<String>>()
    private val zappedTargetsByActor = ConcurrentHashMap<String, MutableSet<String>>()
    private data class ActorTargetKey(val actor: String, val target: String)
    private val reactionEventIdsByActorTarget = ConcurrentHashMap<ActorTargetKey, MutableSet<String>>()
    private val repostEventIdsByActorTarget = ConcurrentHashMap<ActorTargetKey, MutableSet<String>>()
    private val actorAccessedAt = ConcurrentHashMap<String, Long>()

    private data class DeletionTombstone(val pubkey: String, val createdAt: Long)
    // Reuse the existing strings instead of concatenating a lookup key per note.
    // This derived index is not serialized; snapshots retain signed deletions.
    private data class EventTombstoneKey(val id: String, val pubkey: String)
    // Event targets may be unknown: isolate each deletion signer's claim until
    // the target arrives, so a non-author cannot overwrite the author's tombstone.
    // Timeline rows can outlive their MES payload, including when a deletion arrives later.
    private val feedPolicyChanges = AtomicLong()
    internal val feedPolicyRevision: Long get() = feedPolicyChanges.get()

    private val deletedEventTombstones = ConcurrentHashMap<EventTombstoneKey, DeletionTombstone>()
    // Address coordinates already contain the author, checked before insertion.
    private val deletedAddressableTombstones = ConcurrentHashMap<String, DeletionTombstone>()
    private val ownDeletionHistory = ConcurrentHashMap<String, NostrEvent>()

    /** Set by AppBootstrapper after login — used as anchor for LRU eviction. */
    @Volatile var ownPubkey: String? = null
        set(value) {
            synchronized(ownDeletionHistory) {
                if (field == value) return
                ownDeletionHistory.clear()
                synchronized(wotProviderLock) {
                    clearWotAssertionsLocked()
                    wotQueryRelay = activeWotProviderRelay
                    field = value
                }
            }
            _wotSignal.value = System.nanoTime()
            privateZapPendingSignal.update { it + 1L }
            _muteListSignal.value = System.nanoTime()
        }

    /** Currently viewed profile — single-slot anchor for content eviction.
     *  Set by UserProfileViewModel on loadProfile(), cleared on onCleared(). */
    @Volatile var viewedPubkey: String? = null
        set(value) {
            val previous = field
            if (previous == value) return
            field = value
            reconcileAdmissionForAuthors(previous, value)
        }

    /** Ref IDs anchored by the OWN profile pipeline — quoted notes, repost targets,
     *  thread parents of own-authored events. OWN-scope only (populated at cold-start,
     *  rebuilt from MES own-notes on every app startup). Flat set, no LRU, no per-profile
     *  partitioning. Cleared on logout via [clear]. */
    val profileAnchoredIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private data class EvictionAnchorSnapshot(
        val own: Long = 0,
        val mentioned: Long = 0,
        val viewed: Long = 0,
        val profileRefs: Long = 0,
        val liveTimelineRefs: Long = 0,
    )

    // Interval eviction work is reset by the 60-second release probe.
    private val evictionPasses = AtomicLong(0)
    private val evictionEvicted = AtomicLong(0)
    private val evictionTier1 = AtomicLong(0)
    private val evictionRequested = AtomicLong(0)
    private val evictionTier2 = AtomicLong(0)
    private val evictionTier3 = AtomicLong(0)
    private val evictionAdmissionReplaced = AtomicLong(0)
    private val evictionAdmissionRejected = AtomicLong(0)
    private val evictionByKind = ConcurrentHashMap<Int, AtomicLong>()
    private val evictionAdmissionRejectedByKind = ConcurrentHashMap<Int, AtomicLong>()
    // Anchors are unique counts from one complete pass, not cumulative visits.
    @Volatile private var lastEvictionAnchors = EvictionAnchorSnapshot()

    // ─── Profile + relay routing (kind-derived state) ───────────────────────
    private val profilesByPubkey = ConcurrentHashMap<String, NostrEvent>()
    /** Local cache freshness — when each profile was last updated in MemoryEventStore (epoch ms).
     *  NOT the kind-0 event's original createdAt. Used by ProfileResolver. */
    private val profileUpdatedAt = ConcurrentHashMap<String, Long>()
    // ─── Cached profile fields (populated on profile insert, read during toFeedRow) ──
    private val profileFieldsCache = ConcurrentHashMap<String, Map<String, String?>>()
    private val profileAccessedAt = ConcurrentHashMap<String, Long>()
    private val nip05VerificationCache =
        ConcurrentHashMap<Nip05VerificationCacheKey, Nip05VerificationCacheEntry>()
    private val nip05VerificationSignal = MutableStateFlow(0L)
    // ─── FeedRow cache (per-author / per-event keys) ───────────────────────
    // Cache hit requires the row's author profile timestamp AND the row's
    // own stats timestamp to be unchanged. Profile/stats updates for OTHER
    // pubkeys/events leave this row's cache valid — only the affected rows
    // recompute. Replaces the old global-signal-version key that invalidated
    // every cached row whenever any profile/stat changed anywhere.
    private data class CachedFeedRow(
        val row: FeedRow,
        val authorProfileTs: Long,
        val statsTs: Long,
    )
    private val feedRowCache = ConcurrentHashMap<String, CachedFeedRow>()
    private val feedRowAccessedAt = ConcurrentHashMap<String, Long>()

    /** Get cached profile fields for a pubkey. Returns empty map if no profile stored. */
    private fun cachedProfileFields(pubkey: String): Map<String, String?> {
        profileAccessedAt[pubkey] = System.nanoTime()
        return profileFieldsCache[pubkey]
            ?: profilesByPubkey[pubkey]?.content?.let { content ->
                parseProfileJson(content).also { profileFieldsCache[pubkey] = it }
            }
            ?: emptyMap()
    }

    private val followsByPubkey = ConcurrentHashMap<String, Set<String>>()
    private val followsCreatedAt = ConcurrentHashMap<String, Long>()
    /**
     * Full NIP-02 payload for the signed-in user's latest kind-3 only. Other
     * users remain derived-only so contact-list hydration stays memory-bounded.
     */
    @Volatile private var ownContactListEvent: NostrEvent? = null
    /** Epoch-ms recency for bounding non-anchored contact lists on disk.
     *  Independently LRU-bounded so the side index cannot outgrow its purpose. */
    private val followsAccessedAt = ConcurrentHashMap<String, Long>()
    private val relayListsByPubkey = ConcurrentHashMap<String, RelayList>()
    /** Lookup-only bootstrap outboxes derived from accepted profile metadata.
     *  Kept separate from kind-10002 so feed subscription resolution never sees them. */
    private val profileDerivedLookupRelaysByPubkey = ConcurrentHashMap<String, List<String>>()
    private val muteListsByPubkey = ConcurrentHashMap<String, MuteList>()
    /** Serializes own kind-10000 insertion, local intent mutation, and publish CAS. */
    private val muteStateLock = Any()
    /** Accepted/raw event identity per owner; materialized mute state may include pending intent. */
    private val latestMuteEventIdByPubkey = ConcurrentHashMap<String, String>()
    /** Durable local intent, cleared only after at least one relay accepts its signed event. */
    private val pendingMutePublishesByPubkey = ConcurrentHashMap<String, PendingMutePublish>()

    /** Callback fired for every accepted own kind-10000 (including empty content).
     *  AppBootstrapper verifies/decrypts the exact event before reopening publishing. */
    @Volatile internal var ownMuteListEventCallback: ((NostrEvent) -> Unit)? = null

    /** Checks if an event was self-published by MuteListRepository.
     *  Wired by AppBootstrapper to avoid re-processing our own echoes. */
    @Volatile internal var isSelfPublishedCheck: ((String) -> Boolean) = { false }

    // ─── Blossom servers (kind 10063 / NIP-B7) ─────────────────────────────────
    // Key: pubkey → ordered list of server URLs (replaceable event, last-write-wins)
    private val blossomServersByPubkey = ConcurrentHashMap<String, List<String>>()


    // ─── NIP-85 user-level WoT assertions (kind 30382) ───────────────────────
    @Volatile internal var wotCacheRevision = 0L
        private set
    private val wotBySubject = ConcurrentHashMap<String, WotAssertionEntity>()
    private val wotQueriedSubjects = ConcurrentHashMap.newKeySet<String>()
    private val wotAccessedAt = ConcurrentHashMap<String, Long>()
    private val wotProviderLock = Any()
    @Volatile private var activeWotProviderPubkey: String = DEFAULT_WOT_PROVIDER_PUBKEY
    @Volatile private var activeWotProviderRelay: String = DEFAULT_WOT_RELAY
    @Volatile var allowWotRelayDiscovery: Boolean = true
        private set
    @Volatile var wotQueryRelay: String = DEFAULT_WOT_RELAY
        private set
    @Volatile private var ownWotProviderRegistry: WotProviderDescriptor? = null
    @Volatile private var ownWotProviderEncryptedContent: String? = null
    @Volatile private var ownWotProviderEncryptedUpdatedAt: Long = 0L

    // ─── Relay monitors (kind 30166 / NIP-66) ─────────────────────────────────
    private val relayMonitorsByUrl = ConcurrentHashMap<String, RelayMonitorEntity>()
    // Device-fetched NIP-11 identity is authoritative and intentionally separate from monitors.
    private val relayIdentitiesByUrl = ConcurrentHashMap<String, RelayIdentityEntity>()

    // ─── Custom emoji (NIP-30) ───────────────────────────────────────────────
    // Kind-30030 emoji sets, keyed by (authorPubkey, setName) coordinate
    private val emojiSetsByCoordinate = ConcurrentHashMap<Pair<String, String>, EmojiSetEntity>()
    // Kind-10030 user emoji lists, keyed by pubkey
    private val userEmojiListByPubkey = ConcurrentHashMap<String, UserEmojiListEntity>()
    // Replaceable dedup: "$pubkey:$kind:$dTag" → createdAt
    private val emojiKindCreatedAt = ConcurrentHashMap<String, Long>()

    // ─── A.5.1 T5a: Relay config state (kinds 10002/10006/10007/10012) ──────
    private val blockedRelaysByPubkey = ConcurrentHashMap<String, List<String>>()
    private val searchRelaysByPubkey = ConcurrentHashMap<String, List<String>>()
    private val favoritesByPubkey = ConcurrentHashMap<String, List<FavoriteEntry>>()
    private val readWriteRelayConfigsByPubkey = ConcurrentHashMap<String, List<RelayConfig>>()
    /** Tracks createdAt of the latest accepted replaceable event per pubkey+kind.
     *  Key: "$pubkey:$kind". Used for replaceable dedup without scanning eventsById. */
    private val relayKindCreatedAt = ConcurrentHashMap<String, Long>()
    /** NIP-01 tie identity for materialized kind-10002/10006/10007 revisions. */
    private val profileRelayEventIds = HashMap<String, String>()
    private val profileRelayStateLock = Any()

    // ─── Follower count cache (NIP-45 COUNT results) ─────────────────────────
    // Key: pubkey → (count, updatedAtSeconds)
    private val followerCountCache = ConcurrentHashMap<String, Pair<Long, Long>>()

    // ─── A.5.1 T5b: Relay sets (kind 30002 materialized) ──────────────────
    // Key: "$ownerPubkey:$dTag" → RelaySet
    private val relaySetsByCoordinate = ConcurrentHashMap<String, RelaySet>()
    /** Tombstones for deleted relay sets. Key: "$ownerPubkey:$dTag" → deletedAtCreatedAt.
     *  Blocks re-materialization from older events. Cleared by a newer upsert. */
    private val deletedRelaySetTombstones = ConcurrentHashMap<String, Long>()

    // ─── Parameterized replaceable events (kind 30002 etc.) ─────────────────
    // Key: "$pubkey:$kind:$dTag" → event ID of the latest version
    private val replaceableByCoordinate = ConcurrentHashMap<String, String>()

    // ─── Media metadata sidecar cache (populated at insert time) ─────────
    // Key: event ID → pre-computed video render models from imeta tags.
    // Read-only after insert — zero cost during feedFlow scans.
    private val videoRenderModelsByEventId = ConcurrentHashMap<String, List<com.unsilence.app.data.model.VideoRenderModel>>()

    fun getVideoRenderModels(eventId: String): List<com.unsilence.app.data.model.VideoRenderModel> =
        videoRenderModelsByEventId[eventId] ?: emptyList()

    fun putVideoRenderModels(eventId: String, models: List<com.unsilence.app.data.model.VideoRenderModel>) {
        // Admission can reject or concurrently evict a content event before
        // the relay drainer finishes deriving its sidecars. Never retain an
        // orphan sidecar for a payload the store does not own.
        if (models.isEmpty()) return
        eventsById.computeIfPresent(eventId) { _, retained ->
            videoRenderModelsByEventId[eventId] = models
            retained
        }
    }

    // Image aspect ratios from imeta, keyed by event ID → (url → aspect ratio)
    private val imetaImageDimsByEventId = ConcurrentHashMap<String, Map<String, Float>>()

    fun getImetaImageDims(eventId: String): Map<String, Float> =
        imetaImageDimsByEventId[eventId] ?: emptyMap()

    fun putImetaImageDims(eventId: String, dims: Map<String, Float>) {
        if (dims.isEmpty()) return
        eventsById.computeIfPresent(eventId) { _, retained ->
            imetaImageDimsByEventId[eventId] = dims
            retained
        }
    }

    // ─── EventModel sidecar cache (populated at insert time by ContentParser) ─
    // Key: event ID → pre-parsed EventModel for direct UI consumption.
    // Read-only after insert — zero parsing cost during render.
    // NOT serialized to snapshot — reparsed on restore.
    private val eventModelsByEventId = ConcurrentHashMap<String, com.unsilence.app.data.model.EventModel>()

    fun getEventModel(eventId: String): com.unsilence.app.data.model.EventModel? = eventModelsByEventId[eventId]

    /**
     * Lazy parse: returns cached EventModel or parses on first access via computeIfAbsent.
     * Thread-safe — ConcurrentHashMap guarantees at-most-once parse per event ID.
     * Cache-first: survives eviction if model was already parsed.
     */
    fun getOrParseEventModel(eventId: String): com.unsilence.app.data.model.EventModel? {
        eventModelsByEventId[eventId]?.let {
            putVideoRenderModels(eventId, it.media.videos.map { video -> video.model })
            return it
        }
        val event = eventsById[eventId] ?: return null
        return eventModelsByEventId.computeIfAbsent(eventId) {
            val model = com.unsilence.app.data.model.ContentParser.parse(
                id = event.id,
                pubkey = event.pubkey,
                kind = event.kind,
                content = event.content,
                tags = event.tags,
                createdAt = event.createdAt,
                relayUrl = event.relayUrl,
                replyToId = event.replyToId,
                rootId = event.rootId,
                hasContentWarning = event.hasContentWarning,
                contentWarningReason = event.contentWarningReason,
                preparsedRepost = event.repostInfo,
            )
            putVideoRenderModels(eventId, model.media.videos.map { video -> video.model })
            model
        }
    }

    fun putEventModel(eventId: String, model: com.unsilence.app.data.model.EventModel) {
        eventModelsByEventId[eventId] = model
        putVideoRenderModels(eventId, model.media.videos.map { video -> video.model })
    }

    // ─── Reactive signals ───────────────────────────────────────────────────
    private val _feedSignal = MutableStateFlow(0L)
    private val _profileSignal = MutableStateFlow(0L)
    private val _statsSignal = MutableStateFlow(0L)
    private val _followsSignal = MutableStateFlow(0L)
    private val _actionSignal = MutableStateFlow(0L)

    /** Bumps when feed-relevant content (kinds 1/6/30023) is inserted. Consumers re-query to pick up new events. */
    val feedSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _feedSignal

    /** Bumps when any kind-0 (profile metadata) is inserted. Consumers re-render to pick up new names/avatars. */
    val profileSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _profileSignal

    /** Bumps when actor-side indexes (own reactions, reposts) change. Consumers re-render reaction state. */
    val actionSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _actionSignal

    /** Bumps when any materialized kind-3 contact list changes. */
    val followsSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _followsSignal

    /** Bumps when engagement aggregates (kinds 7/9734/9735) change. Consumers re-render counts. */
    val statsSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _statsSignal
    val wotSignalFlow: kotlinx.coroutines.flow.StateFlow<Long> get() = _wotSignal

    /** Targeted invalidation for per-event-id stats observation. */
    sealed class StatsInvalidation {
        data class Targeted(val ids: Set<String>) : StatsInvalidation()
        data object Broadcast : StatsInvalidation()
    }

    private val _statsInvalidations = MutableSharedFlow<StatsInvalidation>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    internal val statsInvalidations: kotlinx.coroutines.flow.SharedFlow<StatsInvalidation> get() = _statsInvalidations

    private val _muteListSignal = MutableStateFlow(0L)
    private val _relayConfigSignal = MutableStateFlow(0L)
    internal val relayConfigSignalFlow: StateFlow<Long> get() = _relayConfigSignal
    private val _relaySetSignal = MutableStateFlow(0L)
    private val _wotSignal = MutableStateFlow(0L)
    private val _relayMonitorSignal = MutableStateFlow(0L)
    private val _relayIdentitySignal = MutableStateFlow(0L)
    private val _emojiSetSignal = MutableStateFlow(0L)
    private val _snapshotRestoredSignal = MutableStateFlow(0L)
    val snapshotRestoredFlow: StateFlow<Long> = _snapshotRestoredSignal

    /**
     * Emits the target event ID when a kind-9735 zap receipt arrives whose
     * embedded kind-9734 zap request was authored by [ownPubkey].
     * NoteActionsViewModel uses this to clear the optimistic sats overlay
     * only when our own receipt lands — not on someone else's zap.
     */
    private val _ownZapReceived = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val ownZapReceivedFlow: Flow<String> get() = _ownZapReceived

    // ─── Eviction bookkeeping ─────────────────────────────────────────────
    private val insertsSinceLastEviction = java.util.concurrent.atomic.AtomicInteger(0)
    // Gated maintenance counters (mirror evictionTickAfterInsert): run the
    // size/sort trim check every Nth call instead of on every hot-path call.
    private val actorIndexAddsSinceTrimCheck = java.util.concurrent.atomic.AtomicInteger(0)
    private val feedRowPutsSinceTrimCheck = java.util.concurrent.atomic.AtomicInteger(0)

    // ─── Signal-bump coalescing ───────────────────────────────────────────
    // Kind handlers (handleRelayList, handleRelayMonitor,
    // ...) each bump their own signal. During a cold-start burst (244
    // kind-10002, 1000+ kind-30166) per-event bumps drive downstream Flow
    // re-emits — each allocating a fresh HashMap snapshot — and trigger
    // 6-8s Daveys via GC pressure.
    //
    // InsertDirty defers those bumps. When non-null, handlers set the flag
    // and the batch caller flushes once at end. When null (snapshot restore
    // and a few legacy paths), handlers self-bump as before.
    internal class InsertDirty {
        var feed = false
        var profile = false
        var stats = false
        var follows = false
        var action = false
        var relayConfig = false
        var wot = false
        var relayMonitor = false
        var relaySet = false
        var emojiSet = false
        var admissionRejected = 0
        val invalidatedStatsIds: MutableSet<String> = mutableSetOf()
    }

    private fun flushDirty(d: InsertDirty) {
        val now = System.nanoTime()
        if (d.feed) _feedSignal.value = now
        if (d.profile) _profileSignal.value = now
        if (d.stats) _statsSignal.value = now
        if (d.follows) _followsSignal.value = now
        if (d.action) _actionSignal.value = now
        if (d.relayConfig) _relayConfigSignal.value = now
        if (d.wot) _wotSignal.value = now
        if (d.relayMonitor) _relayMonitorSignal.value = now
        if (d.relaySet) _relaySetSignal.value = now
        if (d.emojiSet) _emojiSetSignal.value = now
        if (d.invalidatedStatsIds.isNotEmpty()) {
            _statsInvalidations.tryEmit(
                StatsInvalidation.Targeted(d.invalidatedStatsIds.toSet())
            )
        }
    }

    private fun reconcileAdmissionForAuthors(vararg pubkeys: String?) {
        for (pubkey in pubkeys.filterNotNull().distinct()) {
            val eventIds = idsByPubkey[pubkey]?.toList().orEmpty()
            for (eventId in eventIds) {
                val event = eventsById[eventId] ?: continue
                if (event.kind !in CONTENT_EVENT_KIND_CAPS) continue
                contentAdmissionIndex.track(
                    eventId = event.id,
                    kind = event.kind,
                    tier = contentAdmissionTier(event),
                )
            }
        }
    }

    private fun contentAdmissionTier(event: NostrEvent): ContentEvictionTier? {
        if (event.kind !in CONTENT_EVENT_KIND_CAPS) return null
        val owner = ownPubkey
        if (owner != null) {
            if (event.pubkey == owner) return null
            val mentionsOwner = if (event.kind == 9735) {
                authenticatedZapReceiptsById.containsKey(event.id) &&
                    owner in notificationRecipients(event)
            } else if (event.kind in NOTIFICATION_KINDS) {
                owner in notificationRecipients(event)
            } else {
                event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == owner }
            }
            if (mentionsOwner) return null
        }
        if (event.pubkey == viewedPubkey) return null
        if (event.id in profileAnchoredIds) return null
        val followed = owner?.let { followsByPubkey[it] }.orEmpty()
        return when {
            requestedEvents.contains(event.id) -> ContentEvictionTier.REQUESTED_REFERENCE
            event.pubkey in followed -> ContentEvictionTier.FOLLOWED_AUTHOR
            timelineServiceProvider.get().isLiveReferenced(event.id) ->
                ContentEvictionTier.TIMELINE_REFERENCED
            else -> ContentEvictionTier.ORDINARY
        }
    }

    private fun currentContentAdmissionTier(eventId: String): ContentEvictionTier? =
        eventsById[eventId]?.let(::contentAdmissionTier)

    /**
     * Reserve space before the event reaches secondary indexes and handlers.
     * If the novel event itself is the lowest-priority LRU victim, reject it at
     * the door; otherwise remove the reserved existing victim first.
     */
    private fun admitNovelContent(
        event: NostrEvent,
        dirty: InsertDirty,
        ancestors: Set<String>?,
    ): Boolean {
        val cap = CONTENT_EVENT_KIND_CAPS[event.kind] ?: return true
        contentAdmissionIndex.track(event.id, event.kind, contentAdmissionTier(event))
        val invalidatedTargets = mutableSetOf<String>()
        val removedIds = mutableSetOf<String>()

        var coveredRetirements = 0
        while (contentAdmissionIndex.size(event.kind) > cap) {
            var displacingForReading = false
            var victim = synchronized(contentPolicyLock) {
                var selected: ContentAdmissionVictim?
                do {
                    // Cache only within this decision; retirement changes priorities.
                    val resolvedTargets = HashMap<String, ReadingProtection>()
                    var skippedCovered = false
                    val incomingTier = contentAdmissionTier(event)
                    fun protection(id: String): ReadingProtection = eventsById[id]?.let {
                        readingProtection(it, ancestors.takeIf { id == event.id }, resolvedTargets)
                    } ?: ReadingProtection.NONE
                    val recordCoveredPredecessor = { id: String, tier: ContentEvictionTier ->
                        if (id != event.id && incomingTier != null && tier.number >= incomingTier.number &&
                            protection(id) == ReadingProtection.COVERED) {
                            skippedCovered = true
                        }
                    }
                    selected = contentAdmissionIndex.pollVictim(
                        kind = event.kind, cap = cap,
                        isProtected = { protection(it) != ReadingProtection.NONE },
                        onSkippedProtected = recordCoveredPredecessor,
                        classify = ::currentContentAdmissionTier,
                    )
                    displacingForReading = false
                    if (selected == null && contentAdmissionIndex.size(event.kind) > cap) {
                        // Materialized rows and equal/stronger reading bodies stay put.
                        val incoming = readingProtection(event, ancestors)
                        if (incoming != ReadingProtection.NONE) {
                            selected = contentAdmissionIndex.pollVictim(
                                kind = event.kind, cap = cap,
                                isProtected = { protection(it) <= incoming },
                                onSkippedProtected = recordCoveredPredecessor,
                                classify = ::currentContentAdmissionTier,
                            )
                            displacingForReading = selected != null
                        }
                    }
                    val rejected = selected?.eventId == event.id ||
                        (selected == null && contentAdmissionIndex.size(event.kind) > cap)
                    if (!rejected || !skippedCovered || coveredRetirements >= COVERED_WINDOW_LIMIT ||
                        !displayWindows.retireOldestCovered()) break
                    // Release only soft ownership, then use the same recency decision.
                    // Restore the newcomer if polling had reserved it for rejection.
                    coveredRetirements++
                    contentAdmissionIndex.track(event.id, event.kind, contentAdmissionTier(event))
                } while (true)
                selected
            }
            if (victim == null) {
                if (contentAdmissionIndex.size(event.kind) <= cap) break
                // All existing capacity is protected: reject this attempted insert.
                contentAdmissionIndex.remove(event.id, event.kind)
                victim = ContentAdmissionVictim(event.id, ContentEvictionTier.ORDINARY)
            }
            if (victim.eventId == event.id) {
                eventsById.remove(event.id, event)
                dirty.admissionRejected++
                recordAdmissionRejected(event.kind)
                publishEvictionInvalidations(invalidatedTargets, removedIds, dirty)
                return false
            }
            val removed = removeContentEventForEviction(
                eventId = victim.eventId,
                invalidatedReplyTargets = invalidatedTargets,
                incoming = event.takeIf { displacingForReading },
                incomingAncestors = ancestors,
            ) ?: continue
            removedIds += removed.id
            markKindDirty(removed.kind, dirty)
            recordAdmissionReplacement(victim.tier, removed.kind)
        }

        publishEvictionInvalidations(invalidatedTargets, removedIds, dirty)
        return true
    }

    // ─── Relay provenance (called by EventProcessor for seenIds duplicates) ──

    // Buffer for relay URLs that arrive via addRelaySeen before the event
    // is flushed from EventProcessor's channel into eventsById. Applied
    // during insert() when the event finally arrives.
    private val pendingRelays = ConcurrentHashMap<String, MutableSet<String>>()

    internal val pendingRelayCount: Int get() = pendingRelays.size

    fun addRelaySeen(eventId: String, relayUrl: String) {
        val event = eventsById[eventId]
        if (event != null) {
            if (event.relaysSeen.add(relayUrl)) {
                feedRowCache.remove(eventId)
            }
        } else {
            // Event not yet flushed from channel — buffer for insert()
            pendingRelays.getOrPut(eventId) { ConcurrentHashMap.newKeySet() }.add(relayUrl)
            trimPendingRelaysIfNeeded()
        }
    }

    internal fun trimPendingRelaysIfNeeded() {
        if (pendingRelays.size <= PENDING_RELAYS_CAP) return
        repeat(PENDING_RELAYS_TRIM) {
            val key = pendingRelays.keys.firstOrNull() ?: return
            pendingRelays.remove(key)
        }
    }

    // ─── Insert (called by EventProcessor flushBatch / flushControlBatch via insertBatch) ──────

    /**
     * Insert a single event with coalesced end-of-call signal bumps and
     * eviction check. Used for direct-path inserts (control-plane kinds
     * from EventProcessor). For batched inserts from channel drainers,
     * use [insertBatch].
     */
    fun insert(event: NostrEvent): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        if (event.createdAt > nowSec + MAX_FUTURE_DRIFT_SECONDS) return false

        val dirty = InsertDirty()
        val inserted = insertCore(event, dirty)
        if (inserted) {
            markKindDirty(event.kind, dirty)
        }
        evictionTickAfterInsert((if (inserted) 1 else 0) + dirty.admissionRejected)
        flushDirty(dirty)
        return inserted
    }

    /**
     * Insert a batch of events with coalesced signal bumps.
     * Instead of N signal bumps for N events, bumps each dirty signal type
     * exactly once at the end. Returns the number of novel events inserted.
     *
     * Kind handlers (handleRelayList, handleRelayMonitor,
     * ...) populate the same [InsertDirty] accumulator instead of bumping
     * directly, so a 1000-event control-plane burst produces one bump per
     * affected signal — not 1000.
     */
    fun insertBatch(events: List<NostrEvent>): Int {
        if (events.isEmpty()) return 0
        val nowSec = System.currentTimeMillis() / 1000L
        val dirty = InsertDirty()
        var inserted = 0

        for (event in events) {
            if (event.createdAt > nowSec + MAX_FUTURE_DRIFT_SECONDS) continue
            if (!insertCore(event, dirty)) continue
            inserted++
            markKindDirty(event.kind, dirty)
        }

        flushDirty(dirty)
        evictionTickAfterInsert(inserted + dirty.admissionRejected)
        return inserted
    }

    /**
     * WoT chunk insert path: coalesces assertion insertion and EOSE-only queried
     * marking into one dirty flush, so a fetched chunk produces at most one
     * _wotSignal bump while preserving Pending vs Absent.
     */
    fun insertWotAssertionChunk(
        providerPubkey: String,
        events: List<NostrEvent>,
        queriedSubjects: Collection<String>,
        queryStartedAt: Long = System.currentTimeMillis(),
        queryOwner: String? = ownPubkey,
        queryRelay: String = wotQueryRelay,
    ): Int {
        val chunkProvider = normalizeHexPubkey(providerPubkey) ?: return 0
        if (events.isEmpty() && queriedSubjects.isEmpty()) return 0
        val nowSec = System.currentTimeMillis() / 1000L
        val dirty = InsertDirty()
        var inserted = 0

        synchronized(wotProviderLock) {
            if (chunkProvider != activeWotProviderPubkey || queryOwner != ownPubkey || queryRelay != wotQueryRelay) return 0
            val returnedSubjects = HashSet<String>()

            for (event in events) {
                if (event.createdAt > nowSec + MAX_FUTURE_DRIFT_SECONDS || event.kind != 30382 ||
                    event.pubkey != chunkProvider) continue
                val subject = normalizeHexPubkey(event.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1))
                    ?: continue
                returnedSubjects.add(subject)
                val current = wotBySubject[subject]
                if (current != null && current.eventId == event.id) {
                    val confirmed = System.currentTimeMillis()
                    if (confirmed > current.confirmedAt) {
                        wotBySubject[subject] = current.copy(confirmedAt = confirmed)
                        wotCacheRevision++
                        dirty.wot = true
                    }
                    continue
                }
                if (!insertCore(event, dirty)) continue
                inserted++
                markKindDirty(event.kind, dirty)
            }

            var queriedChanged = false
            for (subject in queriedSubjects.mapNotNull { normalizeHexPubkey(it) }) {
                wotAccessedAt[subject] = System.nanoTime()
                if (wotQueriedSubjects.add(subject)) queriedChanged = true
                // Only a completed query can withdraw the cached result. Preserve a newer live arrival.
                val previous = wotBySubject[subject]
                if (subject !in returnedSubjects && previous != null && previous.confirmedAt < queryStartedAt) {
                    wotBySubject.remove(subject)
                    wotCacheRevision++
                    queriedChanged = true
                }
            }
            if (queriedChanged) {
                trimWotAssertionsIfNeeded()
                dirty.wot = true
            }
        }

        flushDirty(dirty)
        evictionTickAfterInsert(inserted + dirty.admissionRejected)
        return inserted
    }

    /** Map a kind to its corresponding feed/profile/stats/follows/action dirty flags. */
    private fun markKindDirty(kind: Int, d: InsertDirty) {
        when (kind) {
            0 -> d.profile = true
            3 -> d.follows = true
            1, 6, 16, 20, 21, 22, 34235, 34236, 1068, 30023, 1111, 9802 -> d.feed = true
            7, 9734, 9735 -> d.stats = true
        }
        if (kind == 7 || kind == 6 || kind == 16 || kind == 1018 || kind == 9734) d.action = true
    }

    /**
     * Core insert logic shared by [insert] and [insertBatch].
     * Handles dedup, indexing, and kind handlers. Does NOT bump signals or
     * check eviction — callers are responsible for those.
     *
     * [dirty] is the accumulator for deferred signal bumps. Kind handlers
     * that would normally bump _relayConfigSignal /
     * _relayMonitorSignal / _relaySetSignal set the corresponding flag
     * here instead. The caller (insert / insertBatch) flushes once at end.
     */
    private fun insertCore(event: NostrEvent, dirty: InsertDirty): Boolean {
        // One storage-boundary invariant for every source (relay, snapshot,
        // optimistic local insert): repost protocol JSON is parsed and any
        // embedded event is verified before indexes or UI projections see it.
        val normalizedEvent = event.withParsedRepostMetadata()
        contentMutationLocks[normalizedEvent.kind]?.let { lock ->
            return synchronized(lock) { insertCoreUnlocked(normalizedEvent, dirty) }
        }
        return if (normalizedEvent.kind == 10000) {
            synchronized(muteStateLock) { insertCoreUnlocked(normalizedEvent, dirty) }
        } else {
            insertCoreUnlocked(normalizedEvent, dirty)
        }
    }

    /** Caller holds [muteStateLock] for kind-10000 so publish snapshots cannot
     * observe the raw event index before its materialized mute state is ready. */
    private fun insertCoreUnlocked(event: NostrEvent, dirty: InsertDirty): Boolean {
        // Retired relay reputation must not enter raw indexes, even if unsolicited.
        if (event.kind == 30385) return false
        if (event.kind in DERIVED_ONLY_KINDS) {
            return insertDerivedOnly(event, dirty)
        }
        if (isDeletedByTombstone(event)) return false

        // 1. Dedup: putIfAbsent returns null if novel
        val existing = eventsById.putIfAbsent(event.id, event)
        if (existing != null) {
            // Duplicate — just record the relay
            if (existing.relaysSeen.addAll(event.relaysSeen)) {
                feedRowCache.remove(event.id)
            }
            if (event.kind == 10040 && ownWotProviderRegistry == null) {
                handleWotProviderRegistry(existing, dirty)
            }
            return false
        }

        // Apply any relay URLs that arrived via addRelaySeen before this insert
        pendingRelays.remove(event.id)?.let { pending ->
            event.relaysSeen.addAll(pending)
        }

        // Authenticate receipts before admission or secondary indexing. A final
        // rejection has no future value and must not become an owner-mention
        // anchor (an attacker could otherwise retain unlimited forged receipts).
        // Authority-pending own receipts remain in the bounded kind-9735 bucket
        // so the coordinator can reconcile them after its one LNURL lookup.
        val zapDecision = if (event.kind == 9735) {
            authenticateZapReceipt(event, ownPubkey, ownZapServiceAuthority)
        } else null
        if (zapDecision is ZapReceiptDecision.Rejected) {
            recordZapAuthDecision(event.id, zapDecision)
            eventsById.remove(event.id, event)
            return false
        }

        // Resolve once before admission, then reuse for count invalidation.
        // No ownership graph or descendant priority survives this insert.
        val conversationTargets = if (isConversationReply(event)) conversationInvalidationTargets(event) else null
        if (!admitNovelContent(event, dirty, conversationTargets)) return false

        // 2. Update indexes
        idsByKind.getOrPut(event.kind) { ConcurrentHashMap.newKeySet() }.add(event.id)
        idsByPubkey.getOrPut(event.pubkey) { ConcurrentHashMap.newKeySet() }.add(event.id)
        recentByCreatedAt.add(EventEntry(event.id, event.createdAt))
        lastTouchedAt[event.id] = System.currentTimeMillis()

        forEachReplyIndexTarget(event) { targetId ->
            idsByReplyTarget.getOrPut(targetId) { ConcurrentHashMap.newKeySet() }.add(event.id)
        }

        // 2a. Addressable content coordinate ⇄ event id. Superseded revisions are
        // retained in v1, matching the standing article limitation. Our own actions
        // still e-tag video event ids; publishing a-tags is a separate follow-up.
        if (event.kind == 30023 || event.kind == 34235 || event.kind == 34236) {
            val d = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
            registerArticleCoord(event.id, "${event.kind}:${event.pubkey}:$d")
        }
        // Article comment index (kind-1/1111 referencing an article by a/A coord).
        indexArticleComment(event, dirty)

        // 2b. Index relay hints from e-tags (provenance + explicit NIP-10/18 hints)
        indexRelayHints(event)

        // 2c. A zap receipt reaches any aggregate or notification index only
        // after all applicable NIP-57 trust gates have accepted it.
        val indexForNotifications = if (event.kind == 9735) {
            handleZapReceipt(event, dirty, decision = zapDecision)
        } else {
            true
        }
        if (indexForNotifications) indexNotificationRecipients(event)

        // 3. Update derived aggregates based on kind
        when (event.kind) {
            0 -> handleProfile(event)
            1, 1111 -> invalidateConversationMembership(event, dirty, conversationTargets)
            3 -> handleFollows(event, dirty)
            6, 16 -> handleRepost(event, dirty)
            7 -> handleReaction(event, dirty)
            9734 -> handleZapRequest(event)
            10000 -> handleMuteList(event)
            10002 -> handleRelayList(event, dirty)
            10006 -> handleBlocked(event, dirty)
            10007 -> handleSearchRelays(event, dirty)
            10012 -> handleFavorites(event, dirty)
            10040 -> handleWotProviderRegistry(event, dirty)
            10063 -> handleBlossomServers(event)
            30002 -> {
                handleParameterizedReplaceable(event)
                handleRelaySetMaterialized(event, dirty)
            }
            10030 -> handleUserEmojiList(event, dirty)
            30030 -> handleEmojiSet(event, dirty)
            30166 -> handleRelayMonitor(event, dirty)
        }

        return true
    }

    private fun insertDerivedOnly(event: NostrEvent, dirty: InsertDirty): Boolean {
        pendingRelays.remove(event.id)
        return when (event.kind) {
            5 -> {
                if (event.pubkey == ownPubkey) {
                    synchronized(ownDeletionHistory) {
                        retainOwnDeletion(event)
                        handleDeletion(event, dirty)
                    }
                } else {
                    handleDeletion(event, dirty)
                }
                true
            }
            30166 -> handleRelayMonitor(event, dirty)
            30382 -> handleWotAssertion(event, dirty)
            else -> false
        }
    }

    private fun evictionTickAfterInsert(count: Int = 1) {
        if (count <= 0) return
        if (insertsSinceLastEviction.addAndGet(count) >= EVICTION_SAFETY_SWEEP_INTERVAL) {
            insertsSinceLastEviction.set(0)
            evictOldContentEvents()
        }
    }

    // ─── Kind handlers ──────────────────────────────────────────────────────

    private fun handleProfile(event: NostrEvent) {
        val incomingFields = parseProfileJson(event.content)
        profilesByPubkey.compute(event.pubkey) { _, existing ->
            if (existing == null || event.createdAt >= existing.createdAt) {
                markProfileUpdated(event.pubkey)
                profileFieldsCache[event.pubkey] = incomingFields.withIdentityFallback(profileFieldsCache[event.pubkey])
                event
            } else {
                fillMissingProfileIdentity(event.pubkey, incomingFields)
                existing
            }
        }
        retainNip05VerificationForCurrentProfile(
            event.pubkey,
            profileFieldsCache[event.pubkey]?.get("nip05"),
        )
        val derivedLookupRelays = profileDerivedBridgeOutbox(
            profileFieldsCache[event.pubkey]?.get("nip05"),
        )
        if (derivedLookupRelays.isEmpty()) {
            profileDerivedLookupRelaysByPubkey.remove(event.pubkey)
        } else {
            profileDerivedLookupRelaysByPubkey[event.pubkey] = derivedLookupRelays
        }
        trimProfilesIfNeeded()
    }

    private fun fillMissingProfileIdentity(pubkey: String, candidateFields: Map<String, String?>) {
        val currentFields = cachedProfileFields(pubkey)
        val mergedFields = currentFields.withIdentityFallback(candidateFields)
        if (mergedFields == currentFields) return
        markProfileUpdated(pubkey)
        profileFieldsCache[pubkey] = mergedFields
    }

    private fun markProfileUpdated(pubkey: String) {
        val now = System.currentTimeMillis()
        profileUpdatedAt.compute(pubkey) { _, previous ->
            if (previous == null || now > previous) now else previous + 1
        }
        profileAccessedAt[pubkey] = System.nanoTime()
    }

    /**
     * Evict oldest-accessed profiles when over [PROFILE_CAP].
     * Anchors (never evicted): own pubkey, followed pubkeys, authors of recent events.
     * Cascades to profileUpdatedAt, profileFieldsCache, relayListsByPubkey.
     */
    @Volatile private var profileTrimBackoffUntilMs = 0L

    private fun trimProfilesIfNeeded() {
        if (profilesByPubkey.size <= PROFILE_CAP) return
        if (System.currentTimeMillis() < profileTrimBackoffUntilMs) return

        // Build anchor set: own + followed + recent event authors
        val anchor = ownPubkey
        val anchors = buildSet {
            anchor?.let { add(it) }
            anchor?.let { followsByPubkey[it]?.let { follows -> addAll(follows) } }
            // Pubkeys from the most recent N content events
            var count = 0
            for (entry in recentByCreatedAt) {
                if (count >= PROFILE_ANCHOR_RECENT_EVENTS) break
                eventsById[entry.id]?.let { add(it.pubkey) }
                count++
            }
        }

        // Snapshot profileAccessedAt values before sorting — same TimSort
        // contract bug as evictOldContentEvents. profileAccessedAt is mutated
        // concurrently by handleProfile and cachedProfileFields. See CLAUDE.md
        // rule #24.
        // Also anchor pubkeys that have events in MES — don't evict a profile
        // if its author's content is still stored (evict-then-refetch is wasted work).
        val candidateKeys = profileAccessedAt.keys.filter { it !in anchors && !idsByPubkey.containsKey(it) }
        val accessSnapshot = HashMap<String, Long>(candidateKeys.size)
        for (k in candidateKeys) accessSnapshot[k] = profileAccessedAt[k] ?: 0L
        val candidates = candidateKeys.sortedBy { accessSnapshot[it] ?: 0L }

        var removed = 0
        for (pubkey in candidates) {
            if (profilesByPubkey.size <= PROFILE_CAP * 4 / 5) break
            profilesByPubkey.remove(pubkey)
            profileUpdatedAt.remove(pubkey)
            profileFieldsCache.remove(pubkey)
            profileAccessedAt.remove(pubkey)
            relayListsByPubkey.remove(pubkey)
            profileDerivedLookupRelaysByPubkey.remove(pubkey)
            removed++
        }
        if (removed > 0) {
            Log.d("MES", "Profiles trimmed $removed entries, remaining=${profilesByPubkey.size}")
        } else {
            // Everything over cap is anchored — nothing can change until
            // anchors/access patterns do. Back off instead of re-scanning
            // on every subsequent kind-0 insert.
            profileTrimBackoffUntilMs = System.currentTimeMillis() + PROFILE_TRIM_NOOP_BACKOFF_MS
        }
    }

    private fun handleFollows(event: NostrEvent, dirty: InsertDirty? = null) {
        val pubkeys = event.tags
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1] }
            .toSet()
        updateFollowsInternal(
            pubkey = event.pubkey,
            followedPubkeys = pubkeys,
            createdAt = event.createdAt,
            dirty = dirty,
            retainedEvent = event,
        )
    }

    private fun handleRepost(event: NostrEvent, dirty: InsertDirty) {
        val targetId = repostTargetId(event) ?: return
        synchronized(contentPolicyLock) {
            // Target eviction uses this lock too. Publish the exact backing ID
            // before the summary; deletion may have won while this insert waited.
            if (!eventsById.containsKey(event.id) || isDeletedByTombstone(event)) return
            addActionEventId(repostEventIdsByActorTarget, event.pubkey, targetId, event.id)
            addToActorIndex(repostedTargetsByActor, event.pubkey, targetId)
            repostPubkeysByTarget.computeIfAbsent(targetId) { ConcurrentHashMap.newKeySet() }.add(event.pubkey)
            updateRepostCount(targetId)
            statsUpdatedAt[targetId] = System.currentTimeMillis()
            invalidateStatsForTarget(targetId, dirty)
        }
    }

    /** Repost projections count distinct actors, including after raw reinsertion. */
    private fun updateRepostCount(targetId: String) {
        val count = repostPubkeysByTarget[targetId]?.size ?: 0
        if (count == 0) {
            repostPubkeysByTarget.remove(targetId)
            repostCounts.remove(targetId)
        } else {
            repostCounts[targetId] = count
        }
    }

    private fun hasRetainedRepostTarget(targetId: String): Boolean =
        eventsById.containsKey(targetId) || articleIdByCoord[targetId]?.let(eventsById::containsKey) == true

    private fun hasRetainedRepost(targetId: String, actor: String): Boolean =
        repostEventIdsByActorTarget[actionKey(actor, targetId)].orEmpty().any { id ->
            eventsById[id]?.let { raw ->
                (raw.kind == 6 || raw.kind == 16) && raw.pubkey == actor &&
                    repostTargetId(raw) == targetId && !isDeletedByTombstone(raw)
            } == true
        }

    /** Caller holds contentPolicyLock. Sticky summaries require a retained target;
     * otherwise only exact retained contributors justify keeping them. */
    private fun pruneRepostsForMissingTarget(targetId: String, invalidatedTargets: MutableSet<String>) {
        if (hasRetainedRepostTarget(targetId)) return
        val contributors = repostPubkeysByTarget[targetId]
        val before = contributors?.size ?: repostCounts[targetId] ?: 0
        contributors?.removeAll { actor -> !hasRetainedRepost(targetId, actor) }
        updateRepostCount(targetId)
        if (before != (repostCounts[targetId] ?: 0)) invalidatedTargets.add(targetId)
    }

    /** Exact author/event ownership remains in the existing index after raw eviction. */
    private fun removeRepostContribution(actor: String, targetId: String, eventId: String, dirty: InsertDirty) {
        removeActionEventId(repostEventIdsByActorTarget, actor, targetId, eventId)
        val hasMore = if (hasRetainedRepostTarget(targetId)) {
            // Preserve other non-deleted sticky contributors while the target remains.
            repostEventIdsByActorTarget[actionKey(actor, targetId)]?.isNotEmpty() == true
        } else {
            hasRetainedRepost(targetId, actor)
        }
        if (!hasMore) {
            repostPubkeysByTarget[targetId]?.remove(actor)
            removeFromActorIndex(repostedTargetsByActor, actor, targetId)
        }
        updateRepostCount(targetId)
        invalidateStatsForTarget(targetId, dirty)
        dirty.action = true
    }

    /**
     * Parses a kind-7 reaction content string into [ReactionContent].
     * If content is `:shortcode:` and the event has a matching `["emoji", shortcode, url]` tag,
     * returns [ReactionContent.Custom]. No regex needed — handles any characters in shortcode
     * (spaces, hyphens, dots, etc.).
     */
    private fun parseReactionContent(content: String, tags: List<List<String>>): ReactionContent {
        if (content.length >= 3 && content.startsWith(':') && content.endsWith(':')) {
            val shortcode = content.substring(1, content.length - 1)
            val url = tags.firstOrNull { tag ->
                tag.size >= 3 && tag[0] == "emoji" && tag[1] == shortcode
            }?.get(2)
            if (url != null) return ReactionContent.Custom(shortcode, url)
        }
        return ReactionContent.Standard(content)
    }

    private fun handleReaction(event: NostrEvent, dirty: InsertDirty) {
        // Last e-tag is the target; for a reaction to an addressable event (e.g. a
        // long-form article) there may be no e-tag — fall back to the a/A coordinate
        // so article likes are counted (reactionCount merges the coord key).
        val targetId = reactionTargetId(event) ?: return
        synchronized(contentPolicyLock) {
            // Share deletion/eviction ownership with the contributor index. A
            // deletion may have won while this insertion waited for the lock.
            if (!eventsById.containsKey(event.id) || isDeletedByTombstone(event)) return
            val reactionContent = parseReactionContent(event.content.ifBlank { "+" }, event.tags)
            // NIP-25 "-" is a downvote — don't index as a displayable reaction.
            if (reactionContent != ReactionContent.Standard("-")) {
                addActionEventId(reactionEventIdsByActorTarget, event.pubkey, targetId, event.id)
                addToActorIndex(reactedTargetsByActor, event.pubkey, targetId)
                reactionsByTarget
                    .computeIfAbsent(targetId) { ConcurrentHashMap.newKeySet() }
                    .add(ReactionInfo(event.pubkey, reactionContent))
            }
            statsUpdatedAt[targetId] = System.currentTimeMillis()
            invalidateStatsForTarget(targetId, dirty)
        }
    }

    /** Caller holds contentPolicyLock. Missing sibling payloads do not prove
     * which emoji they contributed, so retain ambiguous summaries until the
     * last exact contributor is deleted or all remaining content is known. */
    private fun removeReactionContribution(actor: String, target: String, eventId: String, dirty: InsertDirty) {
        removeActionEventId(reactionEventIdsByActorTarget, actor, target, eventId)
        val remainingIds = reactionEventIdsByActorTarget[actionKey(actor, target)].orEmpty()
        val remaining = remainingIds.mapNotNull(eventsById::get)
        if (remaining.size == remainingIds.size) {
            val contents = remaining.filter { it.kind == 7 && it.pubkey == actor && reactionTargetId(it) == target }
                .mapTo(HashSet()) { parseReactionContent(it.content.ifBlank { "+" }, it.tags) }
            reactionsByTarget[target]?.let { summaries ->
                summaries.removeAll { it.pubkey == actor && it.content !in contents }
                if (summaries.isEmpty()) reactionsByTarget.remove(target, summaries)
            }
        }
        if (remainingIds.isEmpty()) removeFromActorIndex(reactedTargetsByActor, actor, target)
        invalidateStatsForTarget(target, dirty)
        dirty.action = true
    }

    /** A single request may affect at most [MAX_DELETION_TARGETS] event/address references. */
    private fun handleDeletion(event: NostrEvent, dirty: InsertDirty) {
        var processedTargets = 0
        for (tag in event.tags) {
            if (processedTargets >= MAX_DELETION_TARGETS) break
            if (tag.size < 2 || (tag[0] != "e" && tag[0] != "a")) continue
            processedTargets++
            when (tag[0]) {
                "e" -> deleteReferencedEvent(
                    eventId = tag[1],
                    deletionPubkey = event.pubkey,
                    deletionCreatedAt = event.createdAt,
                    dirty = dirty,
                )
                "a" -> deleteReferencedAddressable(
                    coordinate = tag[1],
                    deletionPubkey = event.pubkey,
                    deletionCreatedAt = event.createdAt,
                    dirty = dirty,
                )
            }
        }
    }

    /**
     * Caller holds ownDeletionHistory. Keep bounded signed history in the existing snapshot
     * event section. Remote requests never enter raw-event or relay-hint indexes.
     * Oversized own payloads still apply their bounded targets, but are not retained;
     * never truncate signed fields and leave a now-invalid id/signature on the result.
     */
    private fun retainOwnDeletion(event: NostrEvent) {
        if (event.pubkey != ownPubkey || ownDeletionHistory.containsKey(event.id)) return
        var charsLeft = OWN_DELETION_MAX_CHARS - event.content.length -
            event.id.length - event.pubkey.length - event.sig.length
        if (charsLeft < 0) return
        // Count lists and fields too: many empty strings must not evade the text bound.
        var fieldsLeft = OWN_DELETION_MAX_TAG_FIELDS
        for (tag in event.tags) {
            if (--fieldsLeft < 0) return
            for (field in tag) {
                if (--fieldsLeft < 0) return
                charsLeft -= field.length
                if (charsLeft < 0) return
            }
        }
        ownDeletionHistory[event.id] = event.copy(
            tags = event.tags.map { it.toList() },
            relayUrl = "",
            relaysSeen = ConcurrentHashMap.newKeySet(),
        )
        if (ownDeletionHistory.size <= OWN_DELETION_HISTORY_CAP) return
        val oldest = ownDeletionHistory.values.sortedBy { it.createdAt }.take(OWN_DELETION_HISTORY_TRIM)
        for (request in oldest) ownDeletionHistory.remove(request.id, request)
    }

    /**
     * Rebuilds [reactionsByTarget] from raw kind-7 events in [eventsById].
     * Called after snapshot restore so [parseReactionContent] reclassifies reactions
     * that were persisted with the old narrower regex.
     */
    private fun reindexReactionsFromEvents() {
        reactionsByTarget.clear()
        val kind7Ids = idsByKind[7] ?: return
        if (kind7Ids.isEmpty()) return
        var customCount = 0
        var standardCount = 0
        var dislikeCount = 0
        var noETagCount = 0
        for (id in kind7Ids) {
            val event = eventsById[id] ?: continue
            val targetId = (event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }
                ?: event.tags.lastOrNull { it.size >= 2 && (it[0] == "a" || it[0] == "A") })
                ?.get(1) ?: run { noETagCount++; continue }
            val contentStr = event.content.ifBlank { "+" }
            val reactionContent = parseReactionContent(contentStr, event.tags)
            // NIP-25 "-" is a downvote — don't index as a displayable reaction
            if (reactionContent == ReactionContent.Standard("-")) { dislikeCount++; continue }
            if (reactionContent is ReactionContent.Custom) customCount++ else standardCount++
            reactionsByTarget
                .computeIfAbsent(targetId) { ConcurrentHashMap.newKeySet() }
                .add(ReactionInfo(event.pubkey, reactionContent))
        }
        Log.d("MES", "Reindexed ${kind7Ids.size} kind-7 reactions (custom=$customCount, standard=$standardCount, dislikes=$dislikeCount, noETag=$noETagCount)")
    }

    private fun rebuildActionEventIndexesFromEvents() {
        reactionEventIdsByActorTarget.clear()
        repostEventIdsByActorTarget.clear()
        for (event in eventsById.values) {
            when (event.kind) {
                7 -> {
                    val targetId = reactionTargetId(event) ?: continue
                    val reactionContent = parseReactionContent(event.content.ifBlank { "+" }, event.tags)
                    if (reactionContent != ReactionContent.Standard("-")) {
                        addActionEventId(reactionEventIdsByActorTarget, event.pubkey, targetId, event.id)
                    }
                }
                6, 16 -> {
                    val targetId = repostTargetId(event) ?: continue
                    addActionEventId(repostEventIdsByActorTarget, event.pubkey, targetId, event.id)
                }
            }
        }
    }

    private fun reactionTargetId(event: NostrEvent): String? =
        (event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }
            ?: event.tags.lastOrNull { it.size >= 2 && (it[0] == "a" || it[0] == "A") })
            ?.get(1)

    private fun repostTargetId(event: NostrEvent): String? =
        event.rootId
            ?: event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.getOrNull(1)
            ?: event.tags.firstOrNull { it.size >= 2 && it[0] == "a" }?.getOrNull(1)

    private fun actionKey(actorPubkey: String, targetId: String) =
        ActorTargetKey(actorPubkey, targetId)

    private fun addActionEventId(
        index: ConcurrentHashMap<ActorTargetKey, MutableSet<String>>,
        actorPubkey: String,
        targetId: String,
        eventId: String,
    ) {
        index.getOrPut(actionKey(actorPubkey, targetId)) { ConcurrentHashMap.newKeySet() }.add(eventId)
    }

    private fun removeActionEventId(
        index: ConcurrentHashMap<ActorTargetKey, MutableSet<String>>,
        actorPubkey: String,
        targetId: String,
        eventId: String,
    ) {
        val key = actionKey(actorPubkey, targetId)
        val set = index[key] ?: return
        set.remove(eventId)
        if (set.isEmpty()) index.remove(key)
    }

    private fun removeFromActorIndex(
        index: ConcurrentHashMap<String, MutableSet<String>>,
        actorPubkey: String,
        targetId: String,
    ) {
        val targets = index[actorPubkey] ?: return
        targets.remove(targetId)
        if (targets.isEmpty()) index.remove(actorPubkey)
        actorAccessedAt[actorPubkey] = System.nanoTime()
    }

    private fun addressableCoordinate(event: NostrEvent): String? {
        if (event.kind !in 10000..39999) return null
        val dTag = if (event.kind in 30000..39999) {
            event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.getOrNull(1).orEmpty()
        } else {
            ""
        }
        return "${event.kind}:${event.pubkey}:$dTag"
    }

    private fun isDeletedByTombstone(event: NostrEvent): Boolean {
        // No need to allocate lookup keys on every candidate when an index is
        // empty. Keep live lookups (not cached verdicts) once deletions arrive.
        if (deletedEventTombstones.isNotEmpty()) {
            val eventTombstone = deletedEventTombstones[EventTombstoneKey(event.id, event.pubkey)]
            if (eventTombstone != null && eventTombstone.pubkey == event.pubkey) return true
        }
        if (deletedAddressableTombstones.isEmpty()) return false
        val coord = addressableCoordinate(event) ?: return false
        val addressableTombstone = deletedAddressableTombstones[coord]
        return addressableTombstone != null &&
            addressableTombstone.pubkey == event.pubkey &&
            event.createdAt <= addressableTombstone.createdAt
    }

    fun isDeleted(event: NostrEvent): Boolean = isDeletedByTombstone(event)

    /** Known author-qualified ID deletion, also usable after a reply payload is gone. */
    internal fun isDeletedById(eventId: String, author: String): Boolean =
        deletedEventTombstones.isNotEmpty() && deletedEventTombstones.containsKey(EventTombstoneKey(eventId, author))

    /**
     * Best-effort suppression, bounded per map. Eviction may let a re-fetched event
     * reappear until its deletion is received again; that is preferable to exhausting
     * the heap. Remote tombstones are session-local; bounded own deletion history
     * rebuilds the user's tombstones during snapshot restore.
     *
     * Serialize insert-and-trim so concurrent writers cannot bypass the cap. Reads
     * remain lock-free, and the oldest-first scan runs only once per trim batch.
     */
    private fun <K : Any> recordDeletionTombstone(
        tombstones: ConcurrentHashMap<K, DeletionTombstone>,
        key: K,
        pubkey: String,
        createdAt: Long,
    ) = synchronized(tombstones) {
        val existing = tombstones[key]
        val changed = existing == null || existing.createdAt < createdAt
        // Replaying an older deletion must not weaken a newer address cutoff.
        if (changed) {
            tombstones[key] = DeletionTombstone(pubkey, createdAt)
        }
        trimDeletionTombstonesIfNeeded(tombstones)
        if (changed) feedPolicyChanges.incrementAndGet()
        changed
    }

    private fun <K : Any> trimDeletionTombstonesIfNeeded(tombstones: ConcurrentHashMap<K, DeletionTombstone>) {
        if (tombstones.size <= DELETION_TOMBSTONE_CAP) return
        val oldest = tombstones.entries.sortedBy { it.value.createdAt }.take(DELETION_TOMBSTONE_TRIM)
        for (entry in oldest) tombstones.remove(entry.key, entry.value)
    }

    private fun deleteReferencedAddressable(
        coordinate: String,
        deletionPubkey: String,
        deletionCreatedAt: Long,
        dirty: InsertDirty,
    ) {
        if (coordinate.length > MAX_DELETION_COORDINATE_CHARS) return
        val parts = coordinate.split(":", limit = 3)
        if (parts.size < 3 || parts[1] != deletionPubkey) return
        if (recordDeletionTombstone(deletedAddressableTombstones, coordinate, deletionPubkey, deletionCreatedAt)) {
            // A visible reference can outlive its cached store payload.
            dirty.feed = true
        }

        val storedKey = "${parts[1]}:${parts[0]}:${parts[2]}"
        val storedId = replaceableByCoordinate[storedKey] ?: articleIdByCoord[coordinate] ?: return
        val stored = eventsById[storedId] ?: return
        if (stored.createdAt > deletionCreatedAt) return
        deleteReferencedEvent(storedId, deletionPubkey, deletionCreatedAt, dirty)
    }

    private fun deleteReferencedEvent(
        eventId: String,
        deletionPubkey: String,
        deletionCreatedAt: Long,
        dirty: InsertDirty,
    ) {
        // Wire event ids are 64-character hashes; never retain arbitrary-size tag text.
        if (eventId.length > 64 || eventId.isBlank()) return
        val existing = eventsById[eventId]
        if (existing == null) {
            if (recordDeletionTombstone(deletedEventTombstones, EventTombstoneKey(eventId, deletionPubkey), deletionPubkey, deletionCreatedAt)) {
                dirty.feed = true
            }
            synchronized(contentPolicyLock) {
                // Only missing-payload deletions need this lookup. The smaller
                // actor target summary can be trimmed, so it is not complete proof.
                // Reuse exact ownership in the action index rather than add a journal.
                for ((key, ids) in repostEventIdsByActorTarget) {
                    if (key.actor == deletionPubkey && eventId in ids) {
                        removeRepostContribution(key.actor, key.target, eventId, dirty)
                    }
                }
                for ((key, ids) in reactionEventIdsByActorTarget) {
                    if (key.actor == deletionPubkey && eventId in ids) {
                        removeReactionContribution(key.actor, key.target, eventId, dirty)
                    }
                }
            }
            return
        }
        if (existing.kind == 5 || existing.pubkey != deletionPubkey) return
        recordDeletionTombstone(deletedEventTombstones, EventTombstoneKey(eventId, deletionPubkey), deletionPubkey, deletionCreatedAt)
        if (existing.kind == 6 || existing.kind == 16 || existing.kind == 7) {
            synchronized(contentPolicyLock) { deleteStoredEvent(existing, dirty) }
        } else {
            deleteStoredEvent(existing, dirty)
        }
    }

    private fun deleteStoredEvent(event: NostrEvent, dirty: InsertDirty) {
        deindexDerivedForDeletion(event, dirty)
        if (event.kind == 9735) {
            zapAuthRecordedIds.remove(event.id)
        }
        removeFromIndexes(event)
        lastTouchedAt.remove(event.id)
        displayWindows.forget(event.id)
        feedRowCache.remove(event.id)
        feedRowAccessedAt.remove(event.id)
        videoRenderModelsByEventId.remove(event.id)
        imetaImageDimsByEventId.remove(event.id)
        eventModelsByEventId.remove(event.id)
        forEachReplyIndexTarget(event) { targetId ->
            removeReplyIndexEntry(targetId, event.id)
        }
        if (event.kind == 30023 || event.kind == 34235 || event.kind == 34236) {
            addressableCoordinate(event)?.let { coord ->
                articleIdByCoord.remove(coord)
                articleCoordById.remove(event.id)
                commentIdsByCoord[coord]?.forEach { commentId ->
                    feedRowCache.remove(commentId)
                }
            }
        }
        deindexArticleComment(event, dirty)
        if (event.kind in setOf(1, 6, 16, 20, 21, 22, 34235, 34236, 1068, 30023, 1111, 9802)) {
            dirty.feed = true
        }
    }

    private fun deindexArticleComment(event: NostrEvent, dirty: InsertDirty) {
        if (event.kind != 1 && event.kind != 1111) return
        for (tag in event.tags) {
            if (tag.size < 2 || (tag[0] != "a" && tag[0] != "A")) continue
            val ids = commentIdsByCoord[tag[1]] ?: continue
            if (ids.remove(event.id)) {
                if (ids.isEmpty()) commentIdsByCoord.remove(tag[1])
                statsUpdatedAt[tag[1]] = System.currentTimeMillis()
                invalidateStatsForTarget(tag[1], dirty)
                dirty.stats = true
            }
        }
    }

    private fun deindexDerivedForDeletion(event: NostrEvent, dirty: InsertDirty) {
        when (event.kind) {
            1, 1111 -> {
                invalidateConversationMembership(event, dirty)
                dirty.stats = true
            }
            6, 16 -> {
                val targetId = repostTargetId(event) ?: return
                removeRepostContribution(event.pubkey, targetId, event.id, dirty)
            }
            7 -> {
                val targetId = reactionTargetId(event) ?: return
                val reactionContent = parseReactionContent(event.content.ifBlank { "+" }, event.tags)
                if (reactionContent != ReactionContent.Standard("-")) {
                    removeReactionContribution(event.pubkey, targetId, event.id, dirty)
                }
            }
            9734 -> {
                val targetId = event.rootId ?: return
                removeFromActorIndex(zappedTargetsByActor, event.pubkey, targetId)
                dirty.action = true
            }
            9735 -> removeAuthenticatedZapReceipt(event, dirty)
        }
    }

    /**
     * Capture BEFORE removing any event/index links. Follow both parent and explicit
     * root edges, plus existing coordinate-root membership, so legacy descendants
     * notify article cards too. No new uppercase-E interpretation belongs here.
     * Cycles are harmless; work is bounded by the membership limit plus its root.
     */
    private fun conversationInvalidationTargets(
        event: NostrEvent,
        stopAt: ((String) -> Boolean)? = null,
    ): Set<String> {
        if (event.kind != 1 && event.kind != 1111) return emptySet()
        val visited = HashSet<String>()
        val targets = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(event.id)
        while (queue.isNotEmpty() && visited.size <= CONVERSATION_MEMBER_LIMIT) {
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            targets.add(id)
            articleCoordById[id]?.let(targets::add)
            if (stopAt?.invoke(id) == true) continue
            val current = if (id == event.id) event else eventsById[id] ?: continue
            if (!isConversationReply(current)) continue
            forEachReplyIndexTarget(current) { queue.add(it) }
            articleCommentCoordinate(current)?.let { coord ->
                targets.add(coord)
                articleIdByCoord[coord]?.let(queue::add)
            }
        }
        return targets
    }

    private fun invalidateConversationMembership(
        event: NostrEvent,
        dirty: InsertDirty,
        targets: Set<String>? = null,
    ) {
        val now = System.currentTimeMillis()
        for (id in targets ?: conversationInvalidationTargets(event)) {
            // Storing a root is not evidence that its engagement was refreshed.
            if (id != event.id) statsUpdatedAt[id] = now
            dirty.invalidatedStatsIds.add(id)
        }
    }

    private fun decrementCounter(index: ConcurrentHashMap<String, Int>, key: String) {
        index.computeIfPresent(key) { _, value ->
            val next = value - 1
            if (next > 0) next else null
        }
    }

    private fun handleZapRequest(event: NostrEvent) {
        val targetId = event.rootId ?: return
        // Actor-side index: track what this pubkey has zapped (kind 9734, NOT 9735)
        addToActorIndex(zappedTargetsByActor, event.pubkey, targetId)
    }

    private fun addToActorIndex(
        index: ConcurrentHashMap<String, MutableSet<String>>,
        actorPubkey: String,
        targetId: String,
    ) {
        val targets = index.getOrPut(actorPubkey) { ConcurrentHashMap.newKeySet() }
        // Inner cap: skip add if this actor already has too many targets
        if (targets.size < ACTOR_TARGETS_CAP) {
            targets.add(targetId)
        }
        actorAccessedAt[actorPubkey] = System.nanoTime()
        // Gated: three CHM .size reads (plus a sort when trimming) on every
        // add is wasteful — check every 64th add. Worst-case overshoot past
        // ACTOR_INDEX_CAP between checks is 64 actors.
        if (actorIndexAddsSinceTrimCheck.incrementAndGet() >= 64) {
            actorIndexAddsSinceTrimCheck.set(0)
            trimActorIndexesIfNeeded()
        }
    }

    private fun trimActorIndexesIfNeeded() {
        // Use max of the three as the trigger — they share the same actor keyspace
        val totalActors = maxOf(
            reactedTargetsByActor.size,
            repostedTargetsByActor.size,
            zappedTargetsByActor.size,
        )
        if (totalActors <= ACTOR_INDEX_CAP) return

        val anchor = ownPubkey
        val candidates = actorAccessedAt.entries
            .filter { it.key != anchor }
            .sortedBy { it.value }

        var removed = 0
        for (entry in candidates) {
            if (maxOf(
                    reactedTargetsByActor.size,
                    repostedTargetsByActor.size,
                    zappedTargetsByActor.size,
                ) <= ACTOR_INDEX_CAP * 4 / 5
            ) break
            val pubkey = entry.key
            reactedTargetsByActor.remove(pubkey)
            repostedTargetsByActor.remove(pubkey)
            zappedTargetsByActor.remove(pubkey)
            actorAccessedAt.remove(pubkey)
            removed++
        }
        if (removed > 0) {
            Log.d("MES", "Actor indexes trimmed $removed actors")
        }
    }

    /** Returns true only when this receipt is safe to expose to notification indexes. */
    private fun handleZapReceipt(
        event: NostrEvent,
        dirty: InsertDirty,
        decision: ZapReceiptDecision? = null,
    ): Boolean {
        return when (val resolved = decision ?: authenticateZapReceipt(event, ownPubkey, ownZapServiceAuthority)) {
            ZapReceiptDecision.PendingOwnAuthority -> false
            is ZapReceiptDecision.Rejected -> {
                recordZapAuthDecision(event.id, resolved)
                false
            }
            is ZapReceiptDecision.Accepted -> {
                recordZapAuthDecision(event.id, resolved)
                materializeAuthenticatedZapReceipt(
                    resolved.receipt,
                    dirty,
                )
                true
            }
        }
    }

    /**
     * Called by the lifecycle coordinator after resolving the signed-in user's
     * LNURL metadata. Pending receipts are retained as raw events and reconciled
     * under the same kind lock as EventProcessor insertion.
     */
    internal fun updateOwnZapServiceAuthority(
        ownerPubkey: String,
        authority: OwnZapServiceAuthority,
    ) {
        if (ownPubkey != ownerPubkey) return
        ownZapServiceAuthority = authority
        // A transport failure is absence of fresh evidence, not evidence that a
        // receipt previously authenticated with this session's trusted key became
        // forged. Keep materialized rows stable and leave novel own receipts pending.
        if (authority == OwnZapServiceAuthority.Unavailable) return
        val dirty = InsertDirty()
        val lock = contentMutationLocks.getValue(9735)
        synchronized(lock) {
            val receiptIds = idsByKind[9735]?.toList().orEmpty()
            for (id in receiptIds) {
                val event = eventsById[id] ?: continue
                if (event.tags.singleOrNull { it.getOrNull(0) == "p" }?.getOrNull(1) != ownerPubkey) continue
                if (reconcileStoredZapReceipt(event, dirty)) {
                    indexNotificationRecipients(event)
                }
            }
        }
        flushDirty(dirty)
    }

    /** Revalidate a retained/persisted receipt against current own-zapper authority. */
    private fun reconcileStoredZapReceipt(
        event: NostrEvent,
        dirty: InsertDirty,
    ): Boolean {
        return when (val decision = authenticateZapReceipt(event, ownPubkey, ownZapServiceAuthority)) {
            ZapReceiptDecision.PendingOwnAuthority -> false
            is ZapReceiptDecision.Rejected -> {
                recordZapAuthDecision(event.id, decision)
                // A final rejection must not remain as a p-tag owner anchor.
                removeContentEventForEvictionUnlocked(event.id, dirty.invalidatedStatsIds)
                false
            }
            is ZapReceiptDecision.Accepted -> {
                removeAuthenticatedZapReceipt(event, dirty)
                handleZapReceipt(
                    event = event,
                    dirty = dirty,
                    decision = decision,
                )
            }
        }
    }

    private fun materializeAuthenticatedZapReceipt(
        receipt: AuthenticatedZapReceipt,
        dirty: InsertDirty,
    ) {
        val own = ownPubkey
        val previous = authenticatedZapReceiptsById.put(receipt.receiptId, receipt)
        eventsById[receipt.receiptId]?.let { event ->
            contentAdmissionIndex.track(event.id, event.kind, contentAdmissionTier(event))
        }
        val targetId = receipt.targetId
        var attribution = receipt.attribution

        // Sender-local override for our own outgoing private zap. The signed
        // outer request stays anonymous to every other client. Retaining the
        // locally-generated anon key mapping keeps this stable after restart.
        val signer = receipt.requestSignerPubkey
        if (attribution == ZapAttribution.IntentionallyAnonymous && own != null && signer != null && isOwnAnonZap(signer)) {
            attribution = ZapAttribution.Identified(own, null)
        }

        if (previous?.targetId != null && previous.targetId != targetId) {
            removeZapDetailRow(previous.targetId, receipt.receiptId)
            invalidateZapAggregate(previous.targetId, dirty)
        }
        if (targetId != null) {
            val list = zapDetailsByTarget.computeIfAbsent(targetId) {
                java.util.Collections.synchronizedList(mutableListOf())
            }
            synchronized(list) {
                val detail = ZapDetail(attribution, receipt.sats, receipt.receiptId)
                val index = list.indexOfFirst { it.eventId == receipt.receiptId }
                if (index >= 0) list[index] = detail else list.add(detail)
            }
            invalidateZapAggregate(targetId, dirty)

            val effectiveSender = (attribution as? ZapAttribution.Identified)?.pubkey
            if (own != null && effectiveSender == own) {
                _ownZapReceived.tryEmit(targetId)
                if (':' in targetId) articleIdByCoord[targetId]?.let { _ownZapReceived.tryEmit(it) }
            }
        }

        if (receipt.privateEnvelope != null || previous?.privateEnvelope != null) {
            privateZapPendingSignal.update { it + 1L }
        }
    }

    private fun removeAuthenticatedZapReceipt(event: NostrEvent, dirty: InsertDirty) {
        val previous = authenticatedZapReceiptsById.remove(event.id)
        eventsById[event.id]?.let { retained ->
            contentAdmissionIndex.track(retained.id, retained.kind, contentAdmissionTier(retained))
        }
        val removedVerified = verifiedPrivateZapsById.remove(event.id)
        if (previous?.privateEnvelope != null || removedVerified != null) {
            privateZapPendingSignal.update { it + 1L }
        }
        val targetId = previous?.targetId ?: event.tags
            .firstOrNull { it.size >= 2 && (it[0] == "e" || it[0] == "a") }
            ?.getOrNull(1)
        if (targetId != null && removeZapDetailRow(targetId, event.id)) {
            invalidateZapAggregate(targetId, dirty)
        }
        deindexNotificationRecipients(event)
    }

    private fun removeZapDetailRow(targetId: String, receiptId: String): Boolean {
        val list = zapDetailsByTarget[targetId] ?: return false
        val removed = synchronized(list) { list.removeAll { it.eventId == receiptId } }
        if (removed && synchronized(list) { list.isEmpty() }) zapDetailsByTarget.remove(targetId, list)
        return removed
    }

    private fun invalidateZapAggregate(targetId: String, dirty: InsertDirty) {
        statsUpdatedAt[targetId] = System.currentTimeMillis()
        invalidateStatsForTarget(targetId, dirty)
    }

    private fun recordZapAuthDecision(eventId: String, decision: ZapReceiptDecision) {
        if (decision == ZapReceiptDecision.PendingOwnAuthority || !zapAuthRecordedIds.add(eventId)) return
        trimZapAuthRecordedIdsIfNeeded()
        val finalized = zapAuthFinalized.incrementAndGet()
        val requestFailure = when (decision) {
            is ZapReceiptDecision.Accepted -> decision.receipt.attributionFailure
            is ZapReceiptDecision.Rejected -> decision.requestFailure
            ZapReceiptDecision.PendingOwnAuthority -> null
        }
        if (requestFailure != null) zapAuthGate2Rejected.incrementAndGet()
        val rejected = zapAuthGate2Rejected.get()
        val client = when (decision) {
            is ZapReceiptDecision.Accepted -> decision.receipt.selfClaimedClient
            is ZapReceiptDecision.Rejected -> decision.selfClaimedClient
            ZapReceiptDecision.PendingOwnAuthority -> null
        }
        val outcome = when (decision) {
            is ZapReceiptDecision.Accepted -> if (requestFailure == null) "accepted" else "unverified"
            is ZapReceiptDecision.Rejected -> "rejected:${decision.reason}"
            ZapReceiptDecision.PendingOwnAuthority -> "pending"
        }
        val gate2 = when {
            requestFailure != null -> requestFailure.toString()
            decision is ZapReceiptDecision.Accepted -> "verified"
            decision is ZapReceiptDecision.Rejected &&
                (decision.reason == ZapReceiptRejection.INVALID_REQUEST_AMOUNT ||
                    decision.reason == ZapReceiptRejection.AMOUNT_MISMATCH) -> "verified"
            else -> "not_evaluated"
        }
        // Release-visible but bounded: a hostile relay controls event volume and
        // must not be able to turn rejection telemetry into an unbounded log-I/O
        // path. The cumulative counters preserve the measurable rejection rate.
        if (finalized <= 5L || finalized % 25L == 0L ||
            (requestFailure != null && rejected <= 5L)
        ) {
            Log.w(
                "ZapAuth",
                "ZAP-AUTH finalized=$finalized gate2Rejected=$rejected outcome=$outcome " +
                    "gate2=$gate2 claimedClient=${client ?: "unknown"}",
            )
        }
    }

    internal data class ZapAuthStats(val finalized: Long, val gate2Rejected: Long)
    internal fun zapAuthStatsForTest() = ZapAuthStats(zapAuthFinalized.get(), zapAuthGate2Rejected.get())

    private fun trimZapAuthRecordedIdsIfNeeded() {
        if (zapAuthRecordedIds.size <= ZAP_AUTH_RECORDED_IDS_MAX) return
        val iterator = zapAuthRecordedIds.iterator()
        var removed = 0
        while (iterator.hasNext() && removed < ZAP_AUTH_RECORDED_IDS_TRIM) {
            iterator.next()
            iterator.remove()
            removed++
        }
    }

    private fun handleMuteList(event: NostrEvent) {
        // Newest-known kind-10000 createdAt per pubkey (replaceable dedup index,
        // shared with the other replaceable handlers). Read the prior value for
        // the guard below, then merge this event's createdAt for every
        // non-local-echo event, mirroring the eventsById scan this replaces.
        val dedupKey = "${event.pubkey}:10000"
        val isOwn = event.pubkey == ownPubkey

        // An echo is not the transaction's commit point: only an explicit relay
        // OK is. Do not advance the authoritative base here, otherwise an echo
        // could hide a concurrent event from the commit-time CAS below.
        if (isOwn && isSelfPublishedCheck(event.id)) {
            return
        }

        val newestKnown = relayKindCreatedAt[dedupKey]
        relayKindCreatedAt.merge(dedupKey, event.createdAt) { a, b -> maxOf(a, b) }

        // Replaceable event guard: skip if a newer kind-10000 for this pubkey
        // already exists in MES. Prevents older relay echoes from clobbering
        // the newest mute list (especially the async Amber decrypt callback).
        // Strictly-older only: an event equal in createdAt to the newest known
        // (including this event re-processing itself) passes, matching the
        // old eventsById scan's `it.id != event.id && it.createdAt > ...`.
        val newerExists = newestKnown != null && event.createdAt < newestKnown
        if (newerExists) return

        // Parse public tags from this event
        val pubkeys = mutableSetOf<String>()
        val hashtags = mutableSetOf<String>()
        val words = mutableSetOf<String>()
        val eventIds = mutableSetOf<String>()
        for (tag in event.tags) {
            if (tag.size < 2) continue
            when (tag[0]) {
                "p" -> pubkeys.add(tag[1])
                "t" -> hashtags.add(tag[1].lowercase())
                "word" -> words.add(tag[1].lowercase())
                "e" -> eventIds.add(tag[1])
            }
        }

        // For nsec mode ONLY: decrypt inline (Amber needs async decrypt via callback)
        var inlinePrivPubkeys: Set<String>? = null
        var inlinePrivHashtags: Set<String>? = null
        var inlinePrivWords: Set<String>? = null
        var inlinePrivEventIds: Set<String>? = null
        if (isOwn && event.content.isEmpty()) {
            // Empty content is an authoritative empty private half, not a
            // temporary decrypt failure. Carrying the previous private fields
            // here would resurrect mutes another client deliberately cleared
            // the next time unSilence republishes the list.
            inlinePrivPubkeys = emptySet()
            inlinePrivHashtags = emptySet()
            inlinePrivWords = emptySet()
            inlinePrivEventIds = emptySet()
        } else if (isOwn && !keyProvider.isAmberMode) {
            val decryptedTags = decryptMuteContent(event.content, event.pubkey)
            if (decryptedTags != null) {
                val pp = mutableSetOf<String>()
                val ph = mutableSetOf<String>()
                val pw = mutableSetOf<String>()
                val pe = mutableSetOf<String>()
                for (tag in decryptedTags) {
                    if (tag.size < 2) continue
                    when (tag[0]) {
                        "p" -> pp.add(tag[1])
                        "t" -> ph.add(tag[1].lowercase())
                        "word" -> pw.add(tag[1].lowercase())
                        "e" -> pe.add(tag[1])
                    }
                }
                inlinePrivPubkeys = pp
                inlinePrivHashtags = ph
                inlinePrivWords = pw
                inlinePrivEventIds = pe
                Log.i("MES", "MuteList: decrypted ${pp.size}p ${ph.size}t ${pw.size}word ${pe.size}e private entries")
            }
        }

        val authoritative = MuteList(
            pubkeys = pubkeys,
            hashtags = hashtags,
            words = words,
            eventIds = eventIds,
            privatePubkeys = inlinePrivPubkeys ?: muteListsByPubkey[event.pubkey]?.privatePubkeys ?: emptySet(),
            privateHashtags = inlinePrivHashtags ?: muteListsByPubkey[event.pubkey]?.privateHashtags ?: emptySet(),
            privateWords = inlinePrivWords ?: muteListsByPubkey[event.pubkey]?.privateWords ?: emptySet(),
            privateEventIds = inlinePrivEventIds ?: muteListsByPubkey[event.pubkey]?.privateEventIds ?: emptySet(),
        )
        val materialized = if (isOwn) {
            pendingMutePublishesByPubkey[event.pubkey]?.applyTo(authoritative) ?: authoritative
        } else {
            authoritative
        }
        muteListsByPubkey[event.pubkey] = materialized
        latestMuteEventIdByPubkey[event.pubkey] = event.id
        if (isOwn) _muteListSignal.value = System.nanoTime()

        // Verify the exact accepted event before publishing can reopen. This runs
        // for nsec and Amber, and for empty content, so a late EOSE/event can
        // recover an initially unsafe bootstrap without a fixed delay.
        if (isOwn) {
            ownMuteListEventCallback?.invoke(event)
        }
    }

    /**
     * Decrypt kind-10000 .content (private mute tags encrypted to self).
     * Tries NIP-44 first, falls back to NIP-04 for legacy clients.
     * Returns parsed tag arrays, or null on failure.
     */
    private fun decryptMuteContent(content: String, pubkeyHex: String): List<List<String>>? {
        val privKeyHex = keyProvider.getPrivateKeyHex()
        if (privKeyHex == null) {
            Log.i("MES", "MuteList: Amber mode — skipping private mute decrypt")
            return null
        }
        val privKeyBytes = privKeyHex.hexToByteArray()
        val pubKeyBytes = pubkeyHex.hexToByteArray()

        // Try NIP-44 first (modern clients)
        val plaintext: String? = runCatching {
            Nip44.decrypt(content, privKeyBytes, pubKeyBytes)
        }.getOrNull() ?: runCatching {
            // Fallback to NIP-04 (legacy clients like older Amethyst)
            Nip04.decrypt(content, privKeyBytes, pubKeyBytes)
        }.getOrNull()

        if (plaintext == null) {
            Log.w("MES", "MuteList: failed to decrypt private entries (NIP-44 + NIP-04)")
            return null
        }

        return runCatching {
            val arr = NostrJson.parseToJsonElement(plaintext) as? JsonArray
                ?: return null
            arr.map { tagArr ->
                (tagArr as JsonArray).map { it.jsonPrimitive.content }
            }
        }.getOrElse { e ->
            Log.w("MES", "MuteList: failed to parse decrypted tags: ${e.message}")
            null
        }
    }

    private fun handleRelayList(event: NostrEvent, dirty: InsertDirty? = null) = synchronized(profileRelayStateLock) {
        val key = "${event.pubkey}:10002"
        val existingTs = relayKindCreatedAt[key]
        if (!shouldAcceptProfileRelayEvent(existingTs, event.createdAt, profileRelayEventIds[key], event.id)) return@synchronized

        val configs = parseNip65RelayTags(event.tags, allowOnion = event.pubkey == ownPubkey)
        val readRelays = configs.filter { it.marker != "write" }.map(RelayConfig::url)
        val writeRelays = configs.filter { it.marker != "read" }.map(RelayConfig::url)

        relayKindCreatedAt[key] = event.createdAt
        profileRelayEventIds[key] = event.id
        relayListsByPubkey[event.pubkey] = RelayList(readRelays, writeRelays)

        val existingConfigs = readWriteRelayConfigsByPubkey[event.pubkey]
        if (existingConfigs != configs) {
            readWriteRelayConfigsByPubkey[event.pubkey] = configs
            if (dirty != null) dirty.relayConfig = true
            else _relayConfigSignal.value = System.nanoTime()
        }
    }

    private fun handleBlocked(event: NostrEvent, dirty: InsertDirty? = null) = synchronized(profileRelayStateLock) {
        val key = "${event.pubkey}:10006"
        val existingTs = relayKindCreatedAt[key]
        if (!shouldAcceptProfileRelayEvent(existingTs, event.createdAt, profileRelayEventIds[key], event.id)) return@synchronized

        val urls = parseNip51RelayTags(event.tags, allowOnion = event.pubkey == ownPubkey)

        relayKindCreatedAt[key] = event.createdAt
        profileRelayEventIds[key] = event.id
        val existing = blockedRelaysByPubkey[event.pubkey]
        if (existing != urls) {
            blockedRelaysByPubkey[event.pubkey] = urls
            if (dirty != null) dirty.relayConfig = true
            else _relayConfigSignal.value = System.nanoTime()
        }
    }

    private fun handleSearchRelays(event: NostrEvent, dirty: InsertDirty? = null) = synchronized(profileRelayStateLock) {
        val key = "${event.pubkey}:10007"
        val existingTs = relayKindCreatedAt[key]
        if (!shouldAcceptProfileRelayEvent(existingTs, event.createdAt, profileRelayEventIds[key], event.id)) return@synchronized

        val urls = parseNip51RelayTags(event.tags, allowOnion = event.pubkey == ownPubkey)

        relayKindCreatedAt[key] = event.createdAt
        profileRelayEventIds[key] = event.id
        val existing = searchRelaysByPubkey[event.pubkey]
        if (existing != urls) {
            searchRelaysByPubkey[event.pubkey] = urls
            if (dirty != null) dirty.relayConfig = true
            else _relayConfigSignal.value = System.nanoTime()
        }
    }

    private fun handleFavorites(event: NostrEvent, dirty: InsertDirty? = null) {
        val key = "${event.pubkey}:10012"
        val existingTs = relayKindCreatedAt[key]
        if (existingTs != null && existingTs >= event.createdAt) return

        val entries = mutableListOf<FavoriteEntry>()
        val seenRelayUrls = mutableSetOf<String>()
        val seenSetRefs = mutableSetOf<String>()

        for (tag in event.tags) {
            if (tag.size < 2) continue
            when (tag[0]) {
                "relay" -> {
                    val url = normalizeRelayUrl(tag[1], allowOnion = event.pubkey == ownPubkey) ?: continue
                    if (seenRelayUrls.add(url)) {
                        entries.add(FavoriteEntry(url = url, setRef = null))
                    }
                }
                "a" -> {
                    val ref = tag[1]
                    if (seenSetRefs.add(ref)) {
                        entries.add(FavoriteEntry(url = null, setRef = ref))
                    }
                }
            }
        }

        relayKindCreatedAt[key] = event.createdAt
        val existing = favoritesByPubkey[event.pubkey]
        if (existing != entries) {
            favoritesByPubkey[event.pubkey] = entries
            if (dirty != null) dirty.relayConfig = true
            else _relayConfigSignal.value = System.nanoTime()
        }
    }

    // ─── Kind 30382: NIP-85 user-level WoT assertions ─────────────────────

    private fun handleWotAssertion(event: NostrEvent, dirty: InsertDirty? = null): Boolean {
        val provider = normalizeHexPubkey(event.pubkey) ?: return false

        fun tag(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
            event.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
        }

        val subject = normalizeHexPubkey(tag("d")) ?: return false
        val rank = tag("rank")?.toIntOrNull()?.takeIf { it in 0..100 } ?: return false

        var changed = false
        synchronized(wotProviderLock) {
            if (provider != activeWotProviderPubkey) return false

            wotQueriedSubjects.add(subject)
            wotAccessedAt[subject] = System.nanoTime()

            wotBySubject.compute(subject) { _, existing ->
                if (existing != null && existing.updatedAt >= event.createdAt) {
                    existing
                } else {
                    changed = true
                    WotAssertionEntity(
                        subjectPubkey = subject,
                        providerPubkey = provider,
                        rank = rank,
                        hops = tag("hops", "dos")?.toIntOrNull(),
                        influence = tag(
                            "personalizedGrapeRank_influence",
                            "influence",
                            "personalized_grapeRank",
                        )?.toDoubleOrNull(),
                        average = tag("personalizedGrapeRank_average")?.toDoubleOrNull()
                            ?: tag("average")?.toDoubleOrNull(),
                        confidence = tag("personalizedGrapeRank_confidence")?.toDoubleOrNull()
                            ?: tag("confidence")?.toDoubleOrNull(),
                        input = tag("personalizedGrapeRank_input")?.toDoubleOrNull()
                            ?: tag("input")?.toDoubleOrNull(),
                        pageRank = tag(
                            "personalizedPageRank",
                            "pageRank",
                            "personalized_pageRank",
                        )?.toDoubleOrNull(),
                        verifiedFollowers = tag("verifiedFollowerCount")?.toLongOrNull()
                            ?: tag("followers")?.toLongOrNull(),
                        verifiedMuters = tag("verifiedMuterCount")?.toLongOrNull(),
                        verifiedReporters = tag("verifiedReporterCount")?.toLongOrNull(),
                        updatedAt = event.createdAt,
                        eventId = event.id,
                        confirmedAt = System.currentTimeMillis(),
                    )
                }
            }
            if (changed) {
                wotCacheRevision++
                trimWotAssertionsIfNeeded()
            }
        }

        if (changed) {
            if (dirty != null) dirty.wot = true
            else _wotSignal.value = System.nanoTime()
        }
        return changed
    }

    // ─── Kind 10040: NIP-85 provider registry ─────────────────────────────

    private fun handleWotProviderRegistry(event: NostrEvent, dirty: InsertDirty? = null): Boolean {
        val own = ownPubkey ?: return false
        if (event.pubkey != own) {
            Log.i("MES", "WoT 10040 ignored foreign author=${event.pubkey.take(8)} own=${own.take(8)}")
            return false
        }

        var changed = false
        if (event.createdAt >= ownWotProviderEncryptedUpdatedAt) {
            val encrypted = event.content.takeIf { it.isNotBlank() }
            if (ownWotProviderEncryptedContent != encrypted) changed = true
            ownWotProviderEncryptedContent = encrypted
            ownWotProviderEncryptedUpdatedAt = event.createdAt
        }

        val descriptor = wotProviderDescriptorFromTags(event.tags, event.createdAt)
        val existing = ownWotProviderRegistry
        if (descriptor != null) {
            if (existing == null || existing.updatedAt < event.createdAt) {
                ownWotProviderRegistry = descriptor
                Log.i(
                    "MES",
                    "WoT 10040 accepted provider=${descriptor.providerPubkey.take(8)} relay=${descriptor.relayHint} createdAt=${event.createdAt}",
                )
                changed = true
            }
        } else if (existing != null && event.createdAt > existing.updatedAt) {
            ownWotProviderRegistry = null
            Log.i("MES", "WoT 10040 cleared provider from newer registry without public rank row")
            changed = true
        } else if (event.tags.isNotEmpty()) {
            Log.w("MES", "WoT 10040 has no usable 30382:rank row tags=${event.tags.mapNotNull { it.firstOrNull() }.take(8)}")
        }

        if (changed) {
            if (dirty != null) dirty.wot = true
            else _wotSignal.value = System.nanoTime()
        }
        return changed
    }

    private fun normalizeHexPubkey(pubkey: String?): String? {
        val normalized = pubkey?.trim()?.lowercase() ?: return null
        if (normalized.length != 64) return null
        return normalized.takeIf { value -> value.all { it in '0'..'9' || it in 'a'..'f' } }
    }

    private fun trimWotAssertionsIfNeeded() {
        if (wotAccessedAt.size <= WOT_ASSERTION_CAP && wotBySubject.size <= WOT_ASSERTION_CAP) return
        val toRemove = wotAccessedAt.entries
            .sortedBy { it.value }
            .take(WOT_ASSERTION_TRIM)
            .map { it.key }
        for (subject in toRemove) {
            wotAccessedAt.remove(subject)
            if (wotBySubject.remove(subject) != null) wotCacheRevision++
            wotQueriedSubjects.remove(subject)
        }
    }

    // ─── Kind 10063: Blossom server list (NIP-B7 / BUD-03) ────────────────

    private fun handleBlossomServers(event: NostrEvent) {
        val key = "${event.pubkey}:10063"
        val existingTs = relayKindCreatedAt[key]
        if (existingTs != null && existingTs >= event.createdAt) return

        val servers = event.tags
            .filter { it.size >= 2 && it[0] == "server" }
            .map { it[1] }
            .filter { it.startsWith("https://") || it.startsWith("http://") }

        relayKindCreatedAt[key] = event.createdAt
        blossomServersByPubkey[event.pubkey] = servers
    }

    /** Ordered blossom server URLs for [pubkey], or empty if no kind-10063 seen. */
    fun blossomServersFor(pubkey: String): List<String> =
        blossomServersByPubkey[pubkey] ?: emptyList()

    // ─── Kind 30030: NIP-30 Emoji Set ────────────────────────────────────

    private fun handleEmojiSet(event: NostrEvent, dirty: InsertDirty? = null) {
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return
        val dedupKey = "${event.pubkey}:30030:$dTag"
        val existingTs = emojiKindCreatedAt[dedupKey]
        if (existingTs != null && existingTs >= event.createdAt) return

        val title = event.tags.firstOrNull {
            it.size >= 2 && it[0] == "title"
        }?.get(1)?.takeIf { it.isNotBlank() }

        val emojis = event.tags.mapNotNull { tag ->
            if (tag.size < 3 || tag[0] != "emoji") return@mapNotNull null
            val shortcode = tag[1].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val url = tag[2].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CustomEmoji(shortcode, url)
        }
        if (emojis.isEmpty()) return

        emojiKindCreatedAt[dedupKey] = event.createdAt
        emojiSetsByCoordinate[event.pubkey to dTag] = EmojiSetEntity(
            authorPubkey = event.pubkey,
            setName = dTag,
            title = title,
            emojis = emojis,
            updatedAt = event.createdAt,
        )
        if (dirty != null) dirty.emojiSet = true
        else _emojiSetSignal.value = System.nanoTime()
    }

    // ─── Kind 10030: NIP-30 User Emoji List ──────────────────────────────

    private fun handleUserEmojiList(event: NostrEvent, dirty: InsertDirty? = null) {
        val dedupKey = "${event.pubkey}:10030"
        val existingTs = emojiKindCreatedAt[dedupKey]
        if (existingTs != null && existingTs >= event.createdAt) return

        val setRefs = mutableListOf<EmojiSetRef>()
        val inlineEmojis = mutableListOf<CustomEmoji>()

        for (tag in event.tags) {
            if (tag.size < 2) continue
            when (tag[0]) {
                "a" -> {
                    val parts = tag[1].split(":")
                    if (parts.size != 3 || parts[0] != "30030") continue
                    val authorPubkey = parts[1].lowercase()
                    val setName = parts[2]
                    val hintRelay = tag.getOrNull(2)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { normalizeRelayUrl(it) }
                    setRefs.add(EmojiSetRef(authorPubkey, setName, hintRelay))
                }
                "emoji" -> {
                    if (tag.size < 3) continue
                    val shortcode = tag[1].takeIf { it.isNotBlank() } ?: continue
                    val url = tag[2].takeIf { it.isNotBlank() } ?: continue
                    inlineEmojis.add(CustomEmoji(shortcode, url))
                }
            }
        }

        emojiKindCreatedAt[dedupKey] = event.createdAt
        userEmojiListByPubkey[event.pubkey] = UserEmojiListEntity(
            pubkey = event.pubkey,
            setRefs = setRefs,
            inlineEmojis = inlineEmojis,
            updatedAt = event.createdAt,
        )
        if (dirty != null) dirty.emojiSet = true
        else _emojiSetSignal.value = System.nanoTime()
    }

    // ─── NIP-30 query APIs ───────────────────────────────────────────────

    fun getEmojiSet(authorPubkey: String, setName: String): EmojiSetEntity? =
        emojiSetsByCoordinate[authorPubkey to setName]

    fun getUserEmojiList(pubkey: String): UserEmojiListEntity? =
        userEmojiListByPubkey[pubkey]

    /** Emits on accepted list changes and completed snapshot restore; no polling. */
    internal fun userEmojiListFlow(pubkey: String): Flow<UserEmojiListEntity?> =
        _emojiSetSignal.map { getUserEmojiList(pubkey) }.distinctUntilChanged()

    /** All emoji available to [pubkey]: inline + all subscribed sets, deduped by shortcode. */
    fun resolvedEmojisFor(pubkey: String): List<CustomEmoji> {
        val list = userEmojiListByPubkey[pubkey] ?: return emptyList()
        val seen = HashSet<String>()
        val out = mutableListOf<CustomEmoji>()
        for (e in list.inlineEmojis) {
            if (seen.add(e.shortcode)) out.add(e)
        }
        for (ref in list.setRefs) {
            val set = emojiSetsByCoordinate[ref.authorPubkey to ref.setName] ?: continue
            for (e in set.emojis) {
                if (seen.add(e.shortcode)) out.add(e)
            }
        }
        return out
    }

    /** All known emoji sets (for discover surface). Snapshot-safe: values copied. */
    fun allEmojiSets(): List<EmojiSetEntity> =
        emojiSetsByCoordinate.values.toList()

    fun allEmojiSetsFlow(): Flow<List<EmojiSetEntity>> =
        _emojiSetSignal.map { allEmojiSets() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /** Emojis grouped by set name — inline first, then subscribed sets in order. */
    fun resolvedEmojisBySet(pubkey: String): List<Pair<String, List<CustomEmoji>>> {
        val list = userEmojiListByPubkey[pubkey] ?: return emptyList()
        val result = mutableListOf<Pair<String, List<CustomEmoji>>>()
        if (list.inlineEmojis.isNotEmpty()) {
            result.add("Inline" to list.inlineEmojis)
        }
        for (ref in list.setRefs) {
            val set = emojiSetsByCoordinate[ref.authorPubkey to ref.setName] ?: continue
            val title = set.title ?: set.setName
            if (set.emojis.isNotEmpty()) result.add(title to set.emojis)
        }
        return result
    }

    fun resolvedEmojisBySetFlow(pubkey: String): Flow<List<Pair<String, List<CustomEmoji>>>> =
        _emojiSetSignal
            .map { resolvedEmojisBySet(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun resolvedEmojisFlow(pubkey: String): Flow<List<CustomEmoji>> =
        _emojiSetSignal
            .map { resolvedEmojisFor(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    // ─── Kind 30166: NIP-66 Relay Monitor (liveness / RTT) ───────────────

    /** @return true iff the monitor was novel or newer than the existing entry. */
    // LEGACY-NIP66: partial 30166 parser feeding the health UI (dots/ping/getRelayHealth
    // read relayMonitorsByUrl). Phase 1 of the Relay Directory adds a fuller, verified
    // firehose parser (RelayDirectory.parseMonitorEvent). Convergence plan: Phase 2 makes
    // the directory the SINGLE 30166 parse path and health reads from it — then delete this.
    private fun handleRelayMonitor(event: NostrEvent, dirty: InsertDirty? = null): Boolean {
        fun tag(name: String): String? = event.tags.firstOrNull {
            it.size >= 2 && it[0] == name
        }?.get(1)

        val rawUrl = tag("d") ?: return false
        val relayUrl = normalizeMonitoredRelayUrl(rawUrl) ?: return false

        val rttOpen = tag("rtt-open")?.toIntOrNull()
        val rttRead = tag("rtt-read")?.toIntOrNull()
        val rttWrite = tag("rtt-write")?.toIntOrNull()

        val supportedNips = event.tags
            .filter { it.size >= 2 && it[0] == "N" }
            .mapNotNull { it[1].toIntOrNull() }

        // Network tag is `n` ("clearnet"/"tor"), NOT "network" — the latter has been silently
        // null since shipping (real monitors publish `n`). Fixed here per directory audit (A4).
        val network = tag("n")
        val geohash = tag("g")

        // Extract relay icon from NIP-11 JSON in event content
        val iconUrl = try {
            if (event.content.isNotBlank()) {
                val obj = NostrJson.parseToJsonElement(event.content).jsonObject
                val icon = obj["icon"]
                if (icon != null && icon !is JsonNull && icon is JsonPrimitive) icon.content else null
            } else null
        } catch (_: Exception) { null }

        val requirements = event.tags
            .filter { it.size >= 2 && it[0] == "R" }
            .map { it[1] }

        var changed = false
        relayMonitorsByUrl.compute(relayUrl) { _, existing ->
            if (existing != null && existing.createdAt >= event.createdAt) existing
            else {
                changed = true
                RelayMonitorEntity(
                    relayUrl = relayUrl,
                    rttOpen = rttOpen,
                    rttRead = rttRead,
                    rttWrite = rttWrite,
                    supportedNips = supportedNips,
                    network = network,
                    requirements = requirements,
                    geohash = geohash,
                    iconUrl = iconUrl,
                    monitorPubkey = event.pubkey,
                    createdAt = event.createdAt,
                )
            }
        }
        if (changed) {
            if (dirty != null) dirty.relayMonitor = true
            else _relayMonitorSignal.value = System.nanoTime()
        }
        return changed
    }

    private fun handleRelaySetMaterialized(event: NostrEvent, dirty: InsertDirty? = null) {
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
        val coordKey = "${event.pubkey}:$dTag"

        // Check tombstone — deleted sets block older events
        val tombstoneTs = deletedRelaySetTombstones[coordKey]
        if (tombstoneTs != null && event.createdAt <= tombstoneTs) return
        if (tombstoneTs != null) deletedRelaySetTombstones.remove(coordKey)

        // Replaceable dedup per coordinate (ownerPubkey:dTag)
        val dedupKey = "${event.pubkey}:30002:$dTag"
        val existingTs = relayKindCreatedAt[dedupKey]
        if (existingTs != null && existingTs >= event.createdAt) return

        val title = event.tags.firstOrNull { it.size >= 2 && it[0] == "title" }?.get(1)
        val description = event.tags.firstOrNull { it.size >= 2 && it[0] == "description" }?.get(1)
        val image = event.tags.firstOrNull { it.size >= 2 && it[0] == "image" }?.get(1)
        val relayTags = event.tags
            .filter { it.size >= 2 && it[0] == "relay" }
            .map { it.toList() }
        val members = relayTags
            .map { it[1] }
            .distinct()
        val modeledTags = setOf("d", "title", "description", "image", "relay")
        val foreignTags = event.tags
            .filter { it.firstOrNull() !in modeledTags }
            .map { it.toList() }

        val newSet = RelaySet(
            dTag = dTag,
            ownerPubkey = event.pubkey,
            title = title,
            description = description,
            image = image,
            members = members,
            relayTags = relayTags,
            foreignTags = foreignTags,
        )

        relayKindCreatedAt[dedupKey] = event.createdAt
        val existing = relaySetsByCoordinate[coordKey]
        if (existing != newSet) {
            relaySetsByCoordinate[coordKey] = newSet
            if (dirty != null) dirty.relaySet = true
            else _relaySetSignal.value = System.nanoTime()
        }
    }

    private fun handleParameterizedReplaceable(event: NostrEvent) {
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
        val coordinate = "${event.pubkey}:${event.kind}:$dTag"

        replaceableByCoordinate.compute(coordinate) { _, existingId ->
            if (existingId != null) {
                val existingEvent = eventsById[existingId]
                if (existingEvent != null && existingEvent.createdAt > event.createdAt) {
                    // Existing is newer — remove the new one from indexes
                    removeFromIndexes(event)
                    return@compute existingId
                }
                // New one is newer — remove old from indexes
                if (existingEvent != null) {
                    removeFromIndexes(existingEvent)
                }
            }
            event.id
        }
    }

    private fun removeFromIndexes(event: NostrEvent) {
        contentAdmissionIndex.remove(event.id, event.kind)
        deindexNotificationRecipients(event)
        eventsById.remove(event.id)
        idsByKind[event.kind]?.remove(event.id)
        idsByPubkey[event.pubkey]?.remove(event.id)
        recentByCreatedAt.remove(EventEntry(event.id, event.createdAt))
    }

    /**
     * Type-aware eviction: each content kind has its own cap.
     * Root notes (kind 1) are most valuable — highest cap.
     * Engagement events (kind 7, 9734, 9735) are reconstructible from relays — lowest cap.
     * Mirrors Amethyst's pruning strategy.
     */
    /**
     * Eviction policy — band model:
     *
     *   Band A (anchored, never evicted, not counted against cap):
     *     - Events authored by ownPubkey
     *     - Events mentioning ownPubkey (notifications)
     *     - Events authored by currently viewed profile
     *     - Own-profile referenced events in profileAnchoredIds
     *
     *   Band C (LRU-managed pool):
     *     - Followed, timeline and ordinary content share lastTouchedAt ASC order
     *     - Active requested references are last resort, within the same kind cap
     *
     * Existing reading protection skips victims; tiers still label removals and
     * govern covered-retirement eligibility. Reclassification adds no touch.
     */
    private fun evictOldContentEvents(kindCaps: Map<Int, Int> = CONTENT_EVENT_KIND_CAPS) {
        val ownPubkeyAnchor = ownPubkey
        val viewed = viewedPubkey
        val followedPubkeysSnapshot =
            ownPubkeyAnchor?.let { followsByPubkey[it]?.toSet() }.orEmpty()
        val profileAnchoredIdsSnapshot = profileAnchoredIds.toSet()
        val requestedIds = requestedEvents.snapshot()
        // One immutable union per pass. Never consult TimelineService from a
        // candidate comparator: its refs change as subscriptions deliver.
        val timelineReferencedIds = timelineServiceProvider.get().liveReferencedIds()

        // Own-mention lookup built once from the notification recipient index —
        // replaces a per-candidate tag scan for notification kinds (1/6/7/9735).
        // Kinds outside NOTIFICATION_KINDS aren't indexed and keep the tag scan.
        val ownMentionIds: Set<String> = if (ownPubkeyAnchor != null) {
            notifIdsByRecipient[ownPubkeyAnchor]?.mapTo(HashSet()) { it.eventId } ?: emptySet()
        } else {
            emptySet()
        }

        // Pass 1: bucket events by kind. Anchored events are excluded entirely —
        // they don't count against the cap and can't be evicted.
        val toEvict = mutableListOf<ContentEvictionCandidate>()
        val candidatesByKind = mutableMapOf<Int, MutableList<EventEntry>>()
        var anchoredOwn = 0
        var anchoredMentioned = 0
        var anchoredViewed = 0
        var anchoredProfileRefs = 0

        for (entry in recentByCreatedAt) {
            val event = eventsById[entry.id] ?: continue
            val kind = event.kind
            if (kind !in kindCaps) continue

            // Band A: own pubkey — never evicted, never counted
            if (ownPubkeyAnchor != null && event.pubkey == ownPubkeyAnchor) {
                anchoredOwn++
                continue
            }
            // Band A: events mentioning own pubkey (notifications)
            if (ownPubkeyAnchor != null) {
                val mentionsOwn = if (kind in NOTIFICATION_KINDS) {
                    entry.id in ownMentionIds
                } else {
                    event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == ownPubkeyAnchor }
                }
                if (mentionsOwn) {
                    anchoredMentioned++
                    continue
                }
            }
            // Band A: events authored by currently viewed profile
            if (viewed != null && event.pubkey == viewed) {
                anchoredViewed++
                continue
            }
            // Band A: ref events anchored by own-profile pipeline (quoted notes,
            // repost targets, thread parents of own-authored events)
            if (entry.id in profileAnchoredIdsSnapshot) {
                anchoredProfileRefs++
                continue
            }

            candidatesByKind.getOrPut(kind) { mutableListOf() }.add(entry)
        }

        // Pass 2: for each kind over its cap, materialize all mutable policy
        // inputs, then choose oldest-touched content with active requests last.
        //
        // CRITICAL: snapshot lastTouchedAt values before sorting. The map is
        // concurrently mutated by the hot drainer (insertCore), CardHydrator
        // (lookupEvent), and other insert paths. Reading from it inside the
        // sort comparator triggers TimSort's contract violation check:
        //   IllegalArgumentException: Comparison method violates its general contract!
        // See CLAUDE.md rule #24.
        for ((kind, candidates) in candidatesByKind) {
            val cap = kindCaps[kind] ?: continue
            if (candidates.size <= cap) continue
            val touchSnapshot = HashMap<String, Long>(candidates.size)
            val authorSnapshot = HashMap<String, String>(candidates.size)
            for (candidate in candidates) {
                touchSnapshot[candidate.id] = lastTouchedAt[candidate.id] ?: 0L
                eventsById[candidate.id]?.pubkey?.let { authorSnapshot[candidate.id] = it }
            }
            fun selectCandidates() = selectContentEvictionCandidates(
                entries = candidates,
                cap = cap,
                authorsByEventId = authorSnapshot,
                followedPubkeys = followedPubkeysSnapshot,
                timelineReferencedIds = timelineReferencedIds,
                lastTouchedAt = touchSnapshot,
                requestedIds = requestedIds,
                displayedIds = synchronized(contentPolicyLock) {
                    val resolvedTargets = HashMap<String, ReadingProtection>()
                    candidates.asSequence().mapNotNull { eventsById[it.id] }
                        .filter { readingProtection(it, resolvedTargets = resolvedTargets) != ReadingProtection.NONE }
                        .map { it.id }.toSet()
                },
            )
            var selected = selectCandidates()
            var retired = 0
            while (selected.size < candidates.size - cap && retired < COVERED_WINDOW_LIMIT &&
                displayWindows.retireOldestCovered()) {
                retired++
                selected = selectCandidates()
            }
            toEvict += selected

        }

        val invalidatedReplyTargets = mutableSetOf<String>()
        val removedIds = HashSet<String>(toEvict.size)
        var evictedTier1 = 0
        var evictedRequested = 0
        var evictedTier2 = 0
        var evictedTier3 = 0
        val evictedByKind = mutableMapOf<Int, Int>()
        for (candidate in toEvict) {
            val event = removeContentEventForEviction(
                eventId = candidate.entry.id,
                invalidatedReplyTargets = invalidatedReplyTargets,
            ) ?: continue
            removedIds.add(event.id)
            when (candidate.tier) {
                ContentEvictionTier.REQUESTED_REFERENCE -> evictedRequested++
                ContentEvictionTier.FOLLOWED_AUTHOR -> evictedTier1++
                ContentEvictionTier.TIMELINE_REFERENCED -> evictedTier2++
                ContentEvictionTier.ORDINARY -> evictedTier3++
            }
            evictedByKind[event.kind] = (evictedByKind[event.kind] ?: 0) + 1
        }

        publishEvictionInvalidations(invalidatedReplyTargets, removedIds)

        recordEvictionPass(
            evictedRequested = evictedRequested,
            evictedTier1 = evictedTier1,
            evictedTier2 = evictedTier2,
            evictedTier3 = evictedTier3,
            evictedByKind = evictedByKind,
            anchoredOwn = anchoredOwn,
            anchoredMentioned = anchoredMentioned,
            anchoredViewed = anchoredViewed,
            anchoredProfileRefs = anchoredProfileRefs,
            liveTimelineRefs = timelineReferencedIds.size,
        )
        Log.d(
            "MES",
            "Eviction: ${removedIds.size} removed " +
                "requested=$evictedRequested tier1=$evictedTier1 tier2=$evictedTier2 tier3=$evictedTier3; " +
                "byKind=${evictedByKind.toSortedMap()} " +
                "anchored own=$anchoredOwn mentioned=$anchoredMentioned " +
                "viewed=$anchoredViewed profileRefs=$anchoredProfileRefs " +
                "liveTimelineRefs=${timelineReferencedIds.size}",
        )
    }

    private fun removeContentEventForEviction(
        eventId: String,
        invalidatedReplyTargets: MutableSet<String>,
        incoming: NostrEvent? = null,
        incomingAncestors: Set<String>? = null,
    ): NostrEvent? {
        val kind = eventsById[eventId]?.kind ?: return null
        val lock = contentMutationLocks[kind]
        fun removeIfUnobserved(): NostrEvent? = synchronized(contentPolicyLock) {
            val event = eventsById[eventId] ?: return@synchronized null
            val protection = readingProtection(event)
            val canYield = incoming != null && protection > readingProtection(incoming, incomingAncestors)
            if (protection != ReadingProtection.NONE && !canYield) {
                // A lease may have started after selection. Restore the reserved
                // admission entry and leave payload/indexes untouched.
                contentAdmissionIndex.track(event.id, event.kind, contentAdmissionTier(event))
                null
            } else {
                removeContentEventForEvictionUnlocked(eventId, invalidatedReplyTargets)
            }
        }
        return if (lock == null) removeIfUnobserved() else synchronized(lock) { removeIfUnobserved() }
    }

    private fun removeContentEventForEvictionUnlocked(
        eventId: String,
        invalidatedReplyTargets: MutableSet<String>,
    ): NostrEvent? {
        val event = eventsById[eventId] ?: return null
        val conversationTargets = conversationInvalidationTargets(event)
        val coordinate = articleCoordById[eventId]
        if (!eventsById.remove(eventId, event)) return null
        invalidatedReplyTargets += conversationTargets
        if (event.kind == 9735) {
            val zapDirty = InsertDirty()
            removeAuthenticatedZapReceipt(event, zapDirty)
            invalidatedReplyTargets += zapDirty.invalidatedStatsIds
            zapAuthRecordedIds.remove(event.id)
        }
        if (event.kind == 7) {
            val target = reactionTargetId(event)
            val retainedTarget = target?.let { eventsById[it] ?: articleIdByCoord[it]?.let(eventsById::get) }
            if (target != null && retainedTarget == null) {
                val contributor = ReactionInfo(event.pubkey, parseReactionContent(event.content.ifBlank { "+" }, event.tags))
                reactionsByTarget.computeIfPresent(target) { _, contributors ->
                    if (!hasRetainedReaction(target, contributor)) contributors.remove(contributor)
                    contributors.takeIf { it.isNotEmpty() }
                }
            }
        }
        if (event.kind == 6 || event.kind == 16) {
            repostTargetId(event)?.let { pruneRepostsForMissingTarget(it, invalidatedReplyTargets) }
        }
        contentAdmissionIndex.remove(event.id, event.kind)
        deindexNotificationRecipients(event)
        recentByCreatedAt.remove(EventEntry(event.id, event.createdAt))
        idsByKind[event.kind]?.remove(event.id)
        idsByPubkey[event.pubkey]?.remove(event.id)
        lastTouchedAt.remove(event.id)
        displayWindows.forget(event.id)
        forEachReplyIndexTarget(event) { targetId ->
            if (removeReplyIndexEntry(targetId, event.id) && (event.kind == 1 || event.kind == 1111)) {
                invalidatedReplyTargets += targetId
            }
        }
        // Existing reaction/repost summaries survive contributor eviction while
        // their target is retained. A missing target's retained-engagement projection
        // is pruned above when its last backing contributor disappears. Replies
        // and authenticated receipts have their own invalidation paths above.
        // Article comment index: drop this id from each coord it referenced.
        if (event.kind == 1 || event.kind == 1111) {
            for (tag in event.tags) {
                if (tag.size >= 2 && (tag[0] == "a" || tag[0] == "A")) {
                    val coord = tag[1]
                    if (commentIdsByCoord[coord]?.remove(event.id) == true) {
                        invalidatedReplyTargets += coord
                        articleIdByCoord[coord]?.let(invalidatedReplyTargets::add)
                    }
                }
            }
        }
        // Addressable coordinate maps must not retain an ID whose payload was
        // removed at admission; otherwise readers observe a permanent dead ref.
        articleCoordById.remove(event.id)?.let { coord ->
            articleIdByCoord.remove(coord, event.id)
        }
        if (event.kind in 30000..39999) {
            val dTag = event.tags
                .firstOrNull { it.size >= 2 && it[0] == "d" }
                ?.getOrNull(1)
                .orEmpty()
            replaceableByCoordinate.remove("${event.pubkey}:${event.kind}:$dTag", event.id)
        }
        feedRowCache.remove(event.id)
        feedRowAccessedAt.remove(event.id)
        videoRenderModelsByEventId.remove(event.id)
        imetaImageDimsByEventId.remove(event.id)
        eventModelsByEventId.remove(event.id)
        statsUpdatedAt.remove(event.id)
        pruneRepostsForMissingTarget(event.id, invalidatedReplyTargets)
        coordinate?.let { pruneRepostsForMissingTarget(it, invalidatedReplyTargets) }
        // Retained engagement is still the source of truth. Dropping these rows
        // while keeping their raw events would make provenance-only duplicates
        // unable to restore the count when the target returns. Prune contributors
        // without payloads; retain no eviction journal or new index.
        reactionsByTarget.computeIfPresent(event.id) { _, contributors ->
            contributors.removeAll { reaction ->
                !hasRetainedReaction(event.id, reaction)
            }
            contributors.takeIf { it.isNotEmpty() }
        }
        zapDetailsByTarget.computeIfPresent(event.id) { _, details ->
            synchronized(details) {
                details.removeAll { detail ->
                    detail.eventId?.let { eventsById.containsKey(it) && authenticatedZapReceiptsById.containsKey(it) } != true
                }
                details.takeIf { it.isNotEmpty() }
            }
        }
        return event
    }

    private fun hasRetainedReaction(targetId: String, reaction: ReactionInfo): Boolean =
        reactionEventIdsByActorTarget[actionKey(reaction.pubkey, targetId)].orEmpty().any { id ->
            eventsById[id]?.let { raw ->
                parseReactionContent(raw.content.ifBlank { "+" }, raw.tags) == reaction.content
            } == true
        }

    private fun publishEvictionInvalidations(
        invalidatedReplyTargets: MutableSet<String>,
        removedIds: Set<String>,
        dirty: InsertDirty? = null,
    ) {
        // Removal and final display checks have released contentPolicyLock.
        // One bounded batch, before dropping removed IDs from UI invalidations.
        if (invalidatedReplyTargets.isNotEmpty() || removedIds.isNotEmpty()) {
            engagementEvicted?.invoke(invalidatedReplyTargets + removedIds)
        }
        invalidatedReplyTargets.removeAll(removedIds)
        if (invalidatedReplyTargets.isEmpty()) return
        val updatedAt = System.currentTimeMillis()
        invalidatedReplyTargets.forEach { statsUpdatedAt[it] = updatedAt }
        if (dirty != null) {
            dirty.invalidatedStatsIds += invalidatedReplyTargets
        } else {
            _statsInvalidations.tryEmit(StatsInvalidation.Targeted(invalidatedReplyTargets))
        }
    }

    /** Rebuild access order after snapshot records arrive in persistence order. */
    private fun rebuildContentAdmissionIndex() {
        val candidates = eventsById.values
            .asSequence()
            .filter { it.kind in CONTENT_EVENT_KIND_CAPS }
            .map { event -> Triple(event, contentAdmissionTier(event), lastTouchedAt[event.id] ?: 0L) }
            .sortedWith(compareBy<Triple<NostrEvent, ContentEvictionTier?, Long>> { it.third }.thenBy { it.first.id })
            .toList()
        contentAdmissionIndex.clear()
        for ((event, tier) in candidates) {
            contentAdmissionIndex.track(event.id, event.kind, tier)
        }
    }

    private fun recordEvictionPass(
        evictedRequested: Int,
        evictedTier1: Int,
        evictedTier2: Int,
        evictedTier3: Int,
        evictedByKind: Map<Int, Int>,
        anchoredOwn: Int,
        anchoredMentioned: Int,
        anchoredViewed: Int,
        anchoredProfileRefs: Int,
        liveTimelineRefs: Int,
    ) {
        evictionPasses.incrementAndGet()
        evictionEvicted.addAndGet((evictedRequested + evictedTier1 + evictedTier2 + evictedTier3).toLong())
        evictionRequested.addAndGet(evictedRequested.toLong())
        evictionTier1.addAndGet(evictedTier1.toLong())
        evictionTier2.addAndGet(evictedTier2.toLong())
        evictionTier3.addAndGet(evictedTier3.toLong())
        for ((kind, count) in evictedByKind) {
            evictionByKind.computeIfAbsent(kind) { AtomicLong(0) }.addAndGet(count.toLong())
        }
        lastEvictionAnchors = EvictionAnchorSnapshot(
            own = anchoredOwn.toLong(),
            mentioned = anchoredMentioned.toLong(),
            viewed = anchoredViewed.toLong(),
            profileRefs = anchoredProfileRefs.toLong(),
            liveTimelineRefs = liveTimelineRefs.toLong(),
        )
    }

    private fun recordAdmissionReplacement(tier: ContentEvictionTier, kind: Int) {
        evictionAdmissionReplaced.incrementAndGet()
        evictionEvicted.incrementAndGet()
        when (tier) {
            ContentEvictionTier.REQUESTED_REFERENCE -> evictionRequested.incrementAndGet()
            ContentEvictionTier.FOLLOWED_AUTHOR -> evictionTier1.incrementAndGet()
            ContentEvictionTier.TIMELINE_REFERENCED -> evictionTier2.incrementAndGet()
            ContentEvictionTier.ORDINARY -> evictionTier3.incrementAndGet()
        }
        evictionByKind.computeIfAbsent(kind) { AtomicLong(0) }.incrementAndGet()
    }

    private fun recordAdmissionRejected(kind: Int) {
        evictionAdmissionRejected.incrementAndGet()
        evictionAdmissionRejectedByKind
            .computeIfAbsent(kind) { AtomicLong(0) }
            .incrementAndGet()
    }

    private fun resetEvictionMetrics() {
        evictionPasses.set(0)
        evictionEvicted.set(0)
        evictionTier1.set(0)
        evictionRequested.set(0)
        evictionTier2.set(0)
        evictionTier3.set(0)
        evictionAdmissionReplaced.set(0)
        evictionAdmissionRejected.set(0)
        evictionByKind.clear()
        evictionAdmissionRejectedByKind.clear()
        lastEvictionAnchors = EvictionAnchorSnapshot()
    }

    /** Small-cap entry point for deterministic policy integration tests. */
    internal fun evictOldContentEventsForTest(kindCaps: Map<Int, Int>) {
        evictOldContentEvents(kindCaps)
    }

    // ─── Query API ──────────────────────────────────────────────────────────

    /** With [through], rebuild the closest bounded window ending at that cursor.
     * The cursor need not still have a payload. Used only for explicit session
     * restoration; ordinary feed queries retain their newest-first behavior. */
    fun feedEvents(filter: FeedQuery, limit: Int = 300, through: TimelineRef? = null): List<NostrEvent> {
        val result = mutableListOf<NostrEvent>()
        val entries = if (through == null) recentByCreatedAt else
            recentByCreatedAt.headSet(EventEntry(through.id, through.createdAt), true).descendingSet()
        for (entry in entries) {
            if (result.size >= limit) break
            val event = eventsById[entry.id] ?: continue
            if (event.kind !in filter.kinds) continue
            if (filter.followedPubkeys != null && event.pubkey !in filter.followedPubkeys) continue
            // Content filter: 1 = notes only, 2 = replies only.
            // kind-6 AND kind-16 reposts carry a rootId (the reposted event) and
            // must NOT be treated as replies — admit them to notes, exclude from replies.
            if (filter.contentFilter == 1 && !event.isNotesRowRoot()) continue
            if (filter.contentFilter == 2 && event.isNotesRowRoot()) continue
            // Relay URL scoping — null or empty means no relay filter (all relays pass)
            if (!filter.relayUrls.isNullOrEmpty() && event.relaysSeen.none { it in filter.relayUrls }) continue
            result.add(event)
        }
        if (through != null) result.reverse()
        return result
    }

    fun userEvents(pubkey: String, kinds: Set<Int>, limit: Int = 200): List<NostrEvent> {
        val ids = idsByPubkey[pubkey] ?: return emptyList()
        return ids
            .mapNotNull { eventsById[it] }
            .filter { it.kind in kinds }
            .sortedByDescending { it.createdAt }
            .take(limit)
    }

    /** Latest createdAt for any event by [pubkey] in the given [kinds], or null if MES has none. */
    fun latestEventTimestampForAuthor(pubkey: String, kinds: Set<Int>): Long? {
        val ids = idsByPubkey[pubkey] ?: return null
        var latest: Long? = null
        for (id in ids) {
            val event = eventsById[id] ?: continue
            if (event.kind !in kinds) continue
            if (latest == null || event.createdAt > latest) latest = event.createdAt
        }
        return latest
    }

    fun threadEvents(rootId: String): List<NostrEvent> {
        val result = mutableListOf<NostrEvent>()

        // Include the root itself
        eventsById[rootId]?.let { result.add(it) }

        // All events that reference this root
        val replyIds = idsByReplyTarget[rootId] ?: emptySet()
        for (id in replyIds) {
            val event = eventsById[id] ?: continue
            result.add(event)
        }

        return result.sortedBy { it.createdAt }
    }

    /** Events by author set, sorted by createdAt desc. Used for Following feed cache hydration. */
    fun eventsByAuthors(authors: Set<String>, kinds: Set<Int>, limit: Int = 300): List<NostrEvent> {
        if (authors.isEmpty()) return emptyList()
        val result = mutableListOf<NostrEvent>()
        for (entry in recentByCreatedAt) {
            if (result.size >= limit) break
            val event = eventsById[entry.id] ?: continue
            if (event.kind !in kinds) continue
            if (event.pubkey !in authors) continue
            result.add(event)
        }
        return result
    }

    /** Recent events across all authors, sorted by createdAt desc. Used for Global feed cache hydration. */
    fun recentEvents(kinds: Set<Int>, limit: Int = 300): List<NostrEvent> {
        val result = mutableListOf<NostrEvent>()
        for (entry in recentByCreatedAt) {
            if (result.size >= limit) break
            val event = eventsById[entry.id] ?: continue
            if (event.kind !in kinds) continue
            result.add(event)
        }
        return result
    }

    /**
     * Recent events for Global, scanning recentByCreatedAt until [floor] *displayable*
     * roots are collected OR [scanCap] events examined OR the index is exhausted.
     * Returns the full scanned slice (roots + interleaved replies, muted included) so
     * the NOTES↔REPLIES toggle and mute-reactivity in feedRows still work.
     *
     * "Displayable root" = isNotesRowRoot() AND isDisplayable(event).
     * isDisplayable is injected by the caller (mute + sensitive-if-HIDE) so MES holds
     * no view state. Zero network: reads only events already in MES.
     */
    fun recentEventsWithDisplayableFloor(
        kinds: Set<Int>,
        isDisplayable: (NostrEvent) -> Boolean,
        floor: Int = 100,
        scanCap: Int = 1000,
    ): List<NostrEvent> {
        val result = mutableListOf<NostrEvent>()
        var displayable = 0
        var scanned = 0
        var hitFloor = false
        var hitCap = false
        for (entry in recentByCreatedAt) {
            if (displayable >= floor) { hitFloor = true; break }
            if (scanned >= scanCap) { hitCap = true; break }
            val event = eventsById[entry.id] ?: continue
            if (event.kind !in kinds) continue
            scanned++
            result.add(event)
            if (event.isNotesRowRoot() && isDisplayable(event)) displayable++
        }
        val bound = when { hitFloor -> "floor"; hitCap -> "cap"; else -> "exhausted" }
        Log.d("MES", "displayableFloor: ${result.size} events ($displayable displayable, $scanned scanned, " +
            "$bound-bound, displayable-ratio ${if (scanned > 0) displayable * 100 / scanned else 0}%)")
        return result
    }

    /** Events seen on a specific relay, sorted by createdAt desc. Used for SingleRelay feed cache hydration. */
    fun eventsByRelay(relayUrl: String, kinds: Set<Int>, limit: Int = 300): List<NostrEvent> {
        val result = mutableListOf<NostrEvent>()
        for (entry in recentByCreatedAt) {
            if (result.size >= limit) break
            val event = eventsById[entry.id] ?: continue
            if (event.kind !in kinds) continue
            if (relayUrl !in event.relaysSeen) continue
            result.add(event)
        }
        return result
    }

    fun eventsByIds(ids: Set<String>): List<NostrEvent> {
        return ids.mapNotNull { eventsById[it] }
    }

    // ─── Profile / follows / relay queries ──────────────────────────────────

    fun getProfile(pubkey: String): NostrEvent? = profilesByPubkey[pubkey]
    fun hasProfile(pubkey: String): Boolean = profilesByPubkey.containsKey(pubkey)
    fun getFollows(pubkey: String): Set<String>? {
        val follows = followsByPubkey[pubkey]
        if (follows != null) recordFollowsAccess(pubkey, System.currentTimeMillis())
        return follows
    }
    fun getFollowsCreatedAt(pubkey: String): Long? = followsCreatedAt[pubkey]

    /**
     * Returns a set+version pair under the same per-pubkey lock used by all live
     * kind-3 writes. A null result means unresolved; an empty set is known-empty.
     */
    internal fun getFollowsSnapshot(pubkey: String): FollowsSnapshot? {
        var snapshot: FollowsSnapshot? = null
        followsCreatedAt.compute(pubkey) { _, createdAt ->
            followsByPubkey[pubkey]?.let { follows ->
                snapshot = FollowsSnapshot(
                    follows = follows.toSet(),
                    createdAt = createdAt,
                    retainedContactList = if (pubkey == ownPubkey) {
                        ownContactListEvent?.copyForContactListRetention()
                    } else {
                        null
                    },
                )
            }
            createdAt
        }
        if (snapshot != null) recordFollowsAccess(pubkey, System.currentTimeMillis())
        return snapshot
    }

    /**
     * A non-empty owner list may be republished only when its materialized set
     * and retained raw kind-3 are the same replaceable-event revision. Legacy
     * snapshots contain only the set; treating that state as publishable would
     * silently strip relay hints, petnames, non-p tags, and content on the first
     * follow after upgrade. Known-empty remains a valid new-account state.
     */
    internal fun getPublishableFollowsSnapshot(pubkey: String): FollowsSnapshot? {
        val snapshot = getFollowsSnapshot(pubkey) ?: return null
        if (pubkey != ownPubkey || snapshot.follows.isEmpty()) return snapshot

        val retained = snapshot.retainedContactList ?: return null
        val retainedFollows = retained.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1] }
            .toSet()
        return snapshot.takeIf {
            retained.createdAt == snapshot.createdAt && retainedFollows == snapshot.follows
        }
    }

    /** Test/persistence view; callers cannot mutate the retained provenance set. */
    internal fun getOwnContactListEvent(): NostrEvent? =
        ownContactListEvent?.copyForContactListRetention()

    fun followersOf(pubkey: String): Set<String> = followsByPubkey.entries
        .asSequence()
        .filter { (_, follows) -> pubkey in follows }
        .mapTo(linkedSetOf()) { it.key }

    /** Maximum createdAt across all events in MES, or 0 if empty.
     *  Used by AppBootstrapper to inject `since` into the initial feed subscription. */
    fun getMaxEventCreatedAt(): Long {
        val first = recentByCreatedAt.firstOrNull() ?: return 0L
        return first.createdAt
    }

    /**
     * Mark event ids as recently accessed. Prevents eviction of events the user
     * is actively viewing/referencing. Called by TimelineConsumer warm zone + lookupEvent.
     */
    fun markTouched(eventIds: Collection<String>) {
        if (eventIds.isEmpty()) return
        val now = System.currentTimeMillis()
        for (id in eventIds) {
            lastTouchedAt[id] = now
            eventsById[id]?.let { contentAdmissionIndex.touch(id, it.kind) }
        }
    }

    /** Convenience overload for single id. */
    fun markTouched(eventId: String) {
        lastTouchedAt[eventId] = System.currentTimeMillis()
        eventsById[eventId]?.let { contentAdmissionIndex.touch(eventId, it.kind) }
    }

    /** Local cache freshness — when this profile was last updated in MemoryEventStore (epoch ms).
     *  NOT the kind-0 event's original createdAt. Used by ProfileResolver to decide re-fetch. */
    fun getProfileLastUpdated(pubkey: String): Long = profileUpdatedAt[pubkey] ?: 0L

    /**
     * Direct-path update for kind-3 contact lists. Called by EventProcessor
     * instead of channeling kind 3 through the feed-content batching system.
     * Does NOT insert the kind-3 event into the main store — only updates
     * the follows index. Stale updates (lower createdAt) are ignored.
     */
    fun updateFollows(pubkey: String, followedPubkeys: Set<String>, createdAt: Long) {
        updateFollowsInternal(pubkey, followedPubkeys, createdAt, dirty = null)
    }

    /**
     * Raw kind-3 direct path. The derived set is retained for every author, but
     * the full event is retained only when it belongs to the signed-in account.
     */
    internal fun updateFollows(event: NostrEvent): Int {
        if (event.kind != 3) return 0
        val followedPubkeys = event.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1] }
            .toSet()
        updateFollowsInternal(
            pubkey = event.pubkey,
            followedPubkeys = followedPubkeys,
            createdAt = event.createdAt,
            dirty = null,
            retainedEvent = event,
        )
        return followedPubkeys.size
    }

    /**
     * Applies a locally signed kind-3 only if the exact state captured before
     * signing is still current. This is an atomic post-sign re-read + write.
     */
    internal fun applyOptimisticFollows(
        pubkey: String,
        previous: FollowsSnapshot,
        updatedFollows: Set<String>,
        updatedCreatedAt: Long,
    ): Boolean = compareAndSetFollows(
        pubkey = pubkey,
        expectedFollows = previous.follows,
        expectedCreatedAt = previous.createdAt,
        expectedContactListEventId = previous.retainedContactList?.id,
        updatedFollows = updatedFollows,
        updatedCreatedAt = updatedCreatedAt,
    )

    /**
     * Restores the state that preceded an unacknowledged optimistic publish.
     * Unlike [updateFollows], this deliberately permits moving createdAt backward,
     * but only while our exact optimistic set+version is still current. A newer
     * relay event therefore wins and can never be overwritten by a late rollback.
     */
    internal fun revertOptimisticFollows(
        pubkey: String,
        optimisticFollows: Set<String>,
        optimisticCreatedAt: Long,
        previous: FollowsSnapshot,
    ): Boolean = compareAndSetFollows(
        pubkey = pubkey,
        expectedFollows = optimisticFollows,
        expectedCreatedAt = optimisticCreatedAt,
        expectedContactListEventId = previous.retainedContactList?.id,
        updatedFollows = previous.follows,
        updatedCreatedAt = previous.createdAt,
    )

    /**
     * Commits metadata from a locally signed kind-3 only after a relay accepts
     * it, and only while its optimistic set+version is still authoritative.
     */
    internal fun retainAcceptedOwnContactList(event: NostrEvent): Boolean {
        val owner = ownPubkey
        if (event.kind != 3 || owner == null || event.pubkey != owner) return false
        val eventFollows = event.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1] }
            .toSet()
        var retained = false
        followsCreatedAt.compute(owner) { _, currentCreatedAt ->
            if (currentCreatedAt == event.createdAt && followsByPubkey[owner] == eventFollows) {
                ownContactListEvent = event.copyForContactListRetention()
                retained = true
            }
            currentCreatedAt
        }
        return retained
    }

    private fun compareAndSetFollows(
        pubkey: String,
        expectedFollows: Set<String>,
        expectedCreatedAt: Long?,
        expectedContactListEventId: String?,
        updatedFollows: Set<String>,
        updatedCreatedAt: Long?,
    ): Boolean {
        var applied = false
        followsCreatedAt.compute(pubkey) { _, currentCreatedAt ->
            val currentFollows = followsByPubkey[pubkey]
            val currentContactListEventId =
                if (pubkey == ownPubkey) ownContactListEvent?.id else null
            if (currentCreatedAt != expectedCreatedAt ||
                currentFollows != expectedFollows ||
                currentContactListEventId != expectedContactListEventId
            ) {
                return@compute currentCreatedAt
            }
            followsByPubkey[pubkey] = updatedFollows.toSet()
            recordFollowsAccess(pubkey, System.currentTimeMillis())
            applied = true
            updatedCreatedAt
        }
        if (applied) _followsSignal.value = System.nanoTime()
        return applied
    }

    private fun updateFollowsInternal(
        pubkey: String,
        followedPubkeys: Set<String>,
        createdAt: Long,
        dirty: InsertDirty?,
        retainedEvent: NostrEvent? = null,
    ): Boolean {
        var accepted = false
        followsCreatedAt.compute(pubkey) { _, existingTs ->
            if (existingTs != null && existingTs > createdAt) {
                Log.d("MES", "updateFollows: stale for ${pubkey.take(8)}… (existing=$existingTs > new=$createdAt)")
                return@compute existingTs // stale — ignore
            }
            val existing = followsByPubkey[pubkey]
            val changed = existing == null || existing != followedPubkeys
            followsByPubkey[pubkey] = followedPubkeys
            recordFollowsAccess(pubkey, System.currentTimeMillis())
            if (retainedEvent?.kind == 3 && retainedEvent.pubkey == ownPubkey) {
                ownContactListEvent = retainedEvent.copyForContactListRetention()
            }
            accepted = true
            if (changed) {
                if (dirty != null) dirty.follows = true
                else _followsSignal.value = System.nanoTime()
            }
            Log.d("MES", "updateFollows: ${pubkey.take(8)}… → ${followedPubkeys.size} follows (createdAt=$createdAt, changed=$changed)")
            createdAt
        }
        return accepted
    }

    private fun NostrEvent.copyForContactListRetention(): NostrEvent = copy(
        tags = tags.map { it.toList() },
        relaysSeen = ConcurrentHashMap.newKeySet<String>().apply { addAll(this@copyForContactListRetention.relaysSeen) },
    )

    /**
     * Records a relay-confirmed missing kind-10002 as loaded-empty without
     * inventing a published revision. A concurrently arriving real event wins:
     * either it is already present, or [handleRelayList] overwrites this baseline.
     */
    internal fun materializeEmptyRelayListIfAbsent(pubkey: String): Boolean {
        if (readWriteRelayConfigsByPubkey[pubkey]?.isNotEmpty() == true) return false
        val inserted = relayListsByPubkey.putIfAbsent(
            pubkey,
            RelayList(read = emptyList(), write = emptyList()),
        ) == null
        if (!inserted) return false
        readWriteRelayConfigsByPubkey.putIfAbsent(pubkey, emptyList())
        _relayConfigSignal.value = System.nanoTime()
        return true
    }

    fun getRelayList(pubkey: String): RelayList? = relayListsByPubkey[pubkey]
    fun getMuteList(pubkey: String): MuteList? = muteListsByPubkey[pubkey]

    /**
     * Flow that emits the current user's MuteList whenever it changes.
     * Driven by _muteListSignal, bumped in handleMuteList and updateMuteListPrivateTags.
     */
    fun ownMuteListFlow(): Flow<MuteList?> =
        _muteListSignal.map { ownPubkey?.let(::getMuteList) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /** Fixed-owner observation for session-scoped discovery; injectable dispatcher for flow tests. */
    internal fun discoveryMuteListFlow(
        owner: String,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
    ): Flow<MuteList?> = _muteListSignal.map { getMuteList(owner) }
        .distinctUntilChanged().flowOn(dispatcher)

    /**
     * Update the private (decrypted) portion of an existing MuteList.
     * Called from bootstrap after Amber/signer-based decrypt completes.
     */
    /**
     * Update ONLY private fields. Called by async decryptor when Amber returns plaintext.
     * Preserves all public fields untouched.
     */
    fun updateMuteListPrivateTags(
        pubkey: String,
        privatePubkeys: Set<String>,
        privateHashtags: Set<String>,
        privateWords: Set<String>,
        privateEventIds: Set<String>,
    ) {
        updateMuteListPrivateTagsIfCurrent(
            eventId = null,
            pubkey = pubkey,
            privatePubkeys = privatePubkeys,
            privateHashtags = privateHashtags,
            privateWords = privateWords,
            privateEventIds = privateEventIds,
        )
    }

    /** Apply decrypted private tags only if [eventId] is still the accepted
     * replaceable event, then reapply any durable local mutation journal. */
    internal fun updateMuteListPrivateTagsIfCurrent(
        eventId: String?,
        pubkey: String,
        privatePubkeys: Set<String>,
        privateHashtags: Set<String>,
        privateWords: Set<String>,
        privateEventIds: Set<String>,
    ): Boolean {
        synchronized(muteStateLock) {
            if (eventId != null && latestMuteEventIdByPubkey[pubkey] != eventId) return false
            val existing = muteListsByPubkey[pubkey]
            val decrypted = if (existing == null) {
                MuteList(
                    pubkeys = emptySet(), hashtags = emptySet(),
                    words = emptySet(), eventIds = emptySet(),
                    privatePubkeys = privatePubkeys,
                    privateHashtags = privateHashtags,
                    privateWords = privateWords,
                    privateEventIds = privateEventIds,
                )
            } else {
                existing.copy(
                    privatePubkeys = privatePubkeys,
                    privateHashtags = privateHashtags,
                    privateWords = privateWords,
                    privateEventIds = privateEventIds,
                )
            }
            muteListsByPubkey[pubkey] =
                pendingMutePublishesByPubkey[pubkey]?.applyTo(decrypted) ?: decrypted
        }
        Log.i("MES", "MuteList private update: ${privatePubkeys.size}p ${privateHashtags.size}t ${privateWords.size}word ${privateEventIds.size}e | owner=${pubkey.take(8)}…")
        if (pubkey == ownPubkey) _muteListSignal.value = System.nanoTime()
        return true
    }

    /**
     * Find the kind-10000 event content for a pubkey (for external decrypt).
     * Returns content from the NEWEST kind-10000 event for that pubkey.
     */
    fun getMuteListContent(pubkey: String): String? = getLatestMuteListEvent(pubkey)?.content

    /** Latest accepted kind-10000, including an intentionally empty content field. */
    fun getLatestMuteListEvent(pubkey: String): NostrEvent? = synchronized(muteStateLock) {
        latestMuteEventIdByPubkey[pubkey]?.let(eventsById::get)
    }

    fun ownMuteListEventFlow(): Flow<NostrEvent?> =
        _muteListSignal.map { ownPubkey?.let(::getLatestMuteListEvent) }
            .distinctUntilChangedBy { it?.id }
            .flowOn(Dispatchers.Default)

    internal fun isCurrentMuteListEvent(pubkey: String, eventId: String): Boolean =
        synchronized(muteStateLock) { latestMuteEventIdByPubkey[pubkey] == eventId }

    /**
     * Execute a short base-state decision under the same lock used by kind-10000
     * insertion. This closes the check-then-open race where a newer relay event
     * could close the publish gate between an identity check and the gate write,
     * only for the stale check to reopen it afterward.
     */
    internal fun <T> inspectMuteListBaseAtomically(
        pubkey: String,
        block: (currentEventId: String?) -> T,
    ): T = synchronized(muteStateLock) {
        block(latestMuteEventIdByPubkey[pubkey])
    }

    /** True if [eventId] is the newest kind-10000 for [pubkey] in eventsById. */
    fun isNewestMuteEvent(eventId: String, pubkey: String): Boolean {
        val target = eventsById[eventId] ?: return false
        // Newest-known createdAt from the replaceable dedup index (maintained
        // at the top of handleMuteList for every inserted kind-10000). Equal
        // createdAt means no STRICTLY newer event exists — same semantics as
        // the old `none { it.id != eventId && it.createdAt > target.createdAt }`.
        val newestKnown = relayKindCreatedAt["$pubkey:10000"] ?: return true
        return target.createdAt >= newestKnown
    }

    /**
     * Apply one local edit and durably journal its intent. No optimistic createdAt
     * floor is installed here: while publishing is unsafe, a complete older relay
     * list must still be allowed to arrive and become the base under this overlay.
     */
    internal fun recordPendingMuteMutation(mutation: MuteMutation): PendingMutePublish? {
        val ownPk = ownPubkey ?: return null
        val updated = synchronized(muteStateLock) {
            val previous = pendingMutePublishesByPubkey[ownPk]
                ?: PendingMutePublish(ownerPubkey = ownPk, revision = 0L)
            val next = previous.withMutation(mutation)
            if (next == previous) return null
            if (next.changeCount > PENDING_MUTE_CHANGE_CAP) return null
            pendingMutePublishesByPubkey[ownPk] = next
            muteListsByPubkey[ownPk] = next.applyTo(muteListsByPubkey[ownPk] ?: emptyMuteList())
            next
        }
        _muteListSignal.value = System.nanoTime()
        return updated
    }

    // Compatibility wrappers keep one mutation implementation for every caller.
    fun addPrivateMute(targetPubkey: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.User, targetPubkey, muted = true))
    }

    fun addPrivateWord(word: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.Word, word, muted = true))
    }

    fun removePrivateWord(word: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.Word, word, muted = false))
    }

    fun addPrivateHashtag(tag: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.Hashtag, tag, muted = true))
    }

    fun removePrivateHashtag(tag: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.Hashtag, tag, muted = false))
    }

    fun removePrivateMute(targetPubkey: String) {
        recordPendingMuteMutation(MuteMutation(MuteMutationKind.User, targetPubkey, muted = false))
    }

    internal fun getPendingMutePublish(pubkey: String): PendingMutePublish? =
        synchronized(muteStateLock) { pendingMutePublishesByPubkey[pubkey] }

    /** Preserve valid in-process mute intent if a corrupt snapshot restore must
     * clear partially materialized MES state. */
    internal fun pendingMutePublishesSnapshot(): List<PendingMutePublish> =
        synchronized(muteStateLock) { pendingMutePublishesByPubkey.values.toList() }

    internal fun restorePendingMutePublishesAfterReset(
        pendingPublishes: Collection<PendingMutePublish>,
    ) {
        val owner = ownPubkey ?: return
        val pending = pendingPublishes.firstOrNull { it.ownerPubkey == owner } ?: return
        synchronized(muteStateLock) {
            val live = pendingMutePublishesByPubkey[owner]
            val merged = if (live == null) pending else mergePendingMutePublishes(pending, live)
            pendingMutePublishesByPubkey[owner] = merged
            muteListsByPubkey[owner] = merged.applyTo(muteListsByPubkey[owner] ?: emptyMuteList())
        }
        _muteListSignal.value = System.nanoTime()
    }

    internal fun getMutePublishSnapshot(pubkey: String): MutePublishSnapshot? =
        synchronized(muteStateLock) {
            val pending = pendingMutePublishesByPubkey[pubkey] ?: return@synchronized null
            MutePublishSnapshot(
                pending = pending,
                muteList = muteListsByPubkey[pubkey] ?: pending.applyTo(emptyMuteList()),
                baseEventId = latestMuteEventIdByPubkey[pubkey],
                baseCreatedAt = relayKindCreatedAt["$pubkey:10000"],
            )
        }

    /** CAS the exact journal/base captured before an external signing round-trip. */
    internal fun beginMutePublish(snapshot: MutePublishSnapshot): Boolean =
        synchronized(muteStateLock) {
            val pubkey = snapshot.pending.ownerPubkey
            if (pendingMutePublishesByPubkey[pubkey] != snapshot.pending) return@synchronized false
            if (muteListsByPubkey[pubkey] != snapshot.muteList) return@synchronized false
            if (latestMuteEventIdByPubkey[pubkey] != snapshot.baseEventId) return@synchronized false
            if (relayKindCreatedAt["$pubkey:10000"] != snapshot.baseCreatedAt) return@synchronized false
            true
        }

    /**
     * Relay acceptance is the commit point. Store the signed event before
     * clearing the journal; the binary writer snapshots the journal before its
     * event selection, making every concurrent save ordering recoverable.
     */
    internal fun commitAcceptedMutePublish(
        snapshot: MutePublishSnapshot,
        event: NostrEvent,
    ): Boolean {
        val committed = synchronized(muteStateLock) {
            val pending = pendingMutePublishesByPubkey[event.pubkey] ?: return@synchronized false
            if (pending != snapshot.pending) return@synchronized false

            val key = "${event.pubkey}:10000"
            // The relay base may change during the network round-trip. Preserve
            // the journal and retry against that new base instead of clearing it
            // after a stale event happened to receive an OK.
            if (latestMuteEventIdByPubkey[event.pubkey] != snapshot.baseEventId) {
                return@synchronized false
            }
            if (relayKindCreatedAt[key] != snapshot.baseCreatedAt) {
                return@synchronized false
            }
            val newestCreatedAt = relayKindCreatedAt[key]
            val newestEventId = latestMuteEventIdByPubkey[event.pubkey]
            val superseded = newestCreatedAt != null && (
                newestCreatedAt > event.createdAt ||
                    (newestCreatedAt == event.createdAt &&
                        newestEventId != null && newestEventId != event.id)
                )
            if (superseded) return@synchronized false

            // Re-entrant monitor: storeLocalEvent itself does not run handlers.
            storeLocalEvent(event)
            relayKindCreatedAt.merge(key, event.createdAt) { a, b -> maxOf(a, b) }
            latestMuteEventIdByPubkey[event.pubkey] = event.id
            pendingMutePublishesByPubkey.remove(event.pubkey, pending)
            true
        }
        if (committed) _muteListSignal.value = System.nanoTime()
        return committed
    }

    /**
     * Store a locally-signed event in eventsById without triggering kind handlers.
     * Used after relay acceptance so the committed kind-10000 reaches the next
     * snapshot even when its relay echo has not arrived yet.
     *
     * When the relay echo arrives, [insertCore] sees the existing event via
     * putIfAbsent and merges relaysSeen only (no double-processing).
     */
    fun storeLocalEvent(event: NostrEvent) {
        val existing = eventsById.putIfAbsent(event.id, event)
        if (existing != null) return // already stored
        idsByKind.getOrPut(event.kind) { ConcurrentHashMap.newKeySet() }.add(event.id)
        idsByPubkey.getOrPut(event.pubkey) { ConcurrentHashMap.newKeySet() }.add(event.id)
    }

    // ─── Live stat reads ────────────────────────────────────────────────────

    /** Known conversation total before display pagination and reversible moderation. */
    fun replyCount(eventId: String): Int = conversationMembership(eventId).ids.size

    internal fun conversationMembership(eventId: String): ConversationMembership =
        articleCoordForEvent(eventId)?.let(::articleCommentMembership)
            ?: expandConversationDescendants(
                seeds = replyEventIdsForTarget(eventId),
                targetId = eventId,
                cap = CONVERSATION_MEMBER_LIMIT,
                eventProvider = eventsById::get,
                childrenOf = { idsByReplyTarget[it].orEmpty() },
            )

    /**
     * Unique live replies whose insertion semantics contribute to [replyCount].
     * idsByReplyTarget also contains repost/zap/video events because those kinds
     * parse NIP-10 e-tags, so using the raw set size would count engagement as replies.
     */
    private fun replyEventIdsForTarget(targetId: String): Sequence<String> =
        idsByReplyTarget[targetId]
            .orEmpty()
            .asSequence()
            .filter { id ->
                if (id == targetId) return@filter false
                val event = eventsById[id] ?: return@filter false
                when (event.kind) {
                    1 -> event.replyToId == targetId || event.rootId == targetId
                    1111 -> {
                        val parentKind = event.tags
                            .firstOrNull { it.size >= 2 && it[0] == "k" }
                            ?.getOrNull(1)
                            ?.toIntOrNull()
                        val parentId = event.replyToId
                            ?: event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.getOrNull(1)
                        // A nested poll comment can arrive via #E before its direct
                        // parent. Keep the parsed poll scope as a conversation seed;
                        // lowercase e still owns the direct parent relationship.
                        val rootedAtPoll = parentKind == 1111 && event.rootId == targetId &&
                            event.tags.firstOrNull { it.size >= 2 && it[0] == "K" }?.getOrNull(1) == "1068"
                        parentKind in COUNTED_NIP22_PARENT_KINDS && (parentId == targetId || rootedAtPoll)
                    }
                    else -> false
                }
            }

    /** Keep the reply index symmetric even for legacy kind-1111 rows whose
     * parsed parent field is absent but whose lowercase e-tag is authoritative. */
    private inline fun forEachReplyIndexTarget(
        event: NostrEvent,
        action: (String) -> Unit,
    ) {
        val direct = event.replyToId ?: if (event.kind == 1111) {
            event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.getOrNull(1)
        } else {
            null
        }
        direct?.takeIf { it != event.id }?.let(action)
        event.rootId
            ?.takeIf { it != event.id && it != direct }
            ?.let(action)
    }

    private fun removeReplyIndexEntry(targetId: String, eventId: String): Boolean {
        val ids = idsByReplyTarget[targetId] ?: return false
        // Do not prune an empty set here: a concurrent inserter can already hold
        // this set reference and add after a check-then-remove, orphaning its ID.
        return ids.remove(eventId)
    }
    fun repostCount(eventId: String): Int {
        val pubkeys = repostPubkeysForEvent(eventId)
        if (pubkeys.isNotEmpty()) return pubkeys.size
        val coord = articleCoordForEvent(eventId)
        val direct = repostCounts[eventId] ?: 0
        val viaCoord = if (coord != null) repostCounts[coord] ?: 0 else 0
        return direct + viaCoord
    }
    /**
     * Displayed reaction count for [eventId]: distinct (pubkey, content) entries,
     * excluding NIP-25 "-" dislikes. Equals the total avatars the engagement
     * drawer renders (grouped by emoji) — same source, by construction.
     * Per-entry, NOT per-reactor: one pubkey reacting with two emoji counts as 2.
     */
    fun reactionCount(eventId: String): Int {
        val coord = articleCoordForEvent(eventId)
        val direct = reactionsByTarget[eventId]
        val viaCoord = if (coord != null) reactionsByTarget[coord] else null
        return when {
            viaCoord == null -> direct?.size ?: 0
            direct == null   -> viaCoord.size
            else             -> (direct + viaCoord).size   // Set union dedups
        }
    }

    /** For supported addressable content, its `kind:pubkey:d` coordinate. */
    fun articleCoordForEvent(eventId: String): String? =
        articleCoordById[eventId]
            ?: eventsById[eventId]
                ?.takeIf { it.kind == 30023 || it.kind == 34235 || it.kind == 34236 }
                ?.let { e ->
                    val d = e.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1).orEmpty()
                    "${e.kind}:${e.pubkey}:$d"
                }

    /** Register an addressable content id⇄coordinate mapping and invalidate its stats. */
    fun registerArticleCoord(eventId: String, coord: String) {
        val novel = articleCoordById.put(eventId, coord) != coord
        articleIdByCoord[coord] = eventId
        // A coordinate-only NIP-22 comment can now project its parent event id.
        // Drop any rows built before the addressable target arrived.
        commentIdsByCoord[coord]?.forEach(feedRowCache::remove)
        if (novel) {
            statsUpdatedAt[eventId] = maxOf(
                statsUpdatedAt[eventId] ?: 0L,
                statsUpdatedAt[coord] ?: System.currentTimeMillis(),
            )
            _statsInvalidations.tryEmit(StatsInvalidation.Targeted(setOf(eventId)))
        }
    }

    /** Invalidate a target plus the addressable event id its coordinate resolves to. */
    private fun invalidateStatsForTarget(targetId: String, dirty: InsertDirty) {
        // Deletions need not advance the fetch timestamp; two updates can also
        // share a millisecond. Never reproject stale totals after invalidation.
        feedRowCache.remove(targetId)
        dirty.invalidatedStatsIds.add(targetId)
        if (':' in targetId) articleIdByCoord[targetId]?.let {
            feedRowCache.remove(it)
            dirty.invalidatedStatsIds.add(it)
        }
    }

    /**
     * Index a kind-1111 event under the addressable content coordinate it is
     * ROOTED at, not one it merely quotes or mentions.
     *
     * - kind-1111 (NIP-22): the article is the comment's root iff an uppercase `A`
     *   tag matches the coordinate. (Quotes inside a comment use `q`, not `A`.)
     * - kind-1 (legacy): a lowercase `a` to the coord, but only when the event is
     *   not a quote (`q` tag) and isn't actually a reply to a different event.
     */
    private fun indexArticleComment(event: NostrEvent, dirty: InsertDirty?) {
        // Only NIP-22 kind-1111 is coordinate-indexed here, by its uppercase `A`
        // root scope. Legacy kind-1 article comments are NOT indexed by tag — they
        // flow through the normal reply index (idsByReplyTarget),
        // keyed by the article EVENT id, which inherently counts only genuine replies
        // and excludes quote/mention posts (they reply elsewhere). Indexing legacy
        // kind-1 here too would misattribute unrelated coordinate mentions.
        val coord = articleCommentCoordinate(event) ?: return
        commentIdsByCoord.getOrPut(coord) { ConcurrentHashMap.newKeySet() }.add(event.id)
        dirty?.let { invalidateStatsForTarget(coord, it) }
    }

    private fun articleCommentCoordinate(event: NostrEvent): String? =
        if (event.kind != 1111) null else event.tags.firstOrNull {
            it.size >= 2 && it[0] == "A" && (
                it[1].startsWith("30023:") ||
                    it[1].startsWith("34235:") ||
                    it[1].startsWith("34236:")
                )
        }?.get(1)

    /** Comments (FeedRow) for an article coordinate, oldest-first (chronological
     *  comment-section ordering, NOT the newest-first main feed), id tie-break.
     *  Bounded by [ARTICLE_COMMENT_PAGE_SIZE], independently of the known total. */
    fun articleCommentsFlow(coord: String): Flow<List<FeedRow>> =
        _feedSignal
            .map { articleComments(coord) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /** The article FeedRow for a coordinate (`30023:pubkey:d`), or null if not in
     *  MES. Resolves via the coord⇄id index — used to render a quoted/embedded
     *  article as the canonical card. */
    fun articleRowByCoord(coord: String): FeedRow? =
        articleIdByCoord[coord]?.let { feedRowsByIds(setOf(it)).firstOrNull() }

    /** Reactive version — re-emits when the referenced article arrives. */
    fun articleRowByCoordFlow(coord: String): Flow<FeedRow?> =
        _feedSignal
            .map { articleRowByCoord(coord) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /** Latest locally-known event id for an addressable coordinate. */
    fun eventIdForAddress(kind: Int, pubkey: String, dTag: String): String? =
        idsByPubkey[pubkey]
            .orEmpty()
            .asSequence()
            .mapNotNull(eventsById::get)
            .filter { event ->
                event.kind == kind && event.tags.any { tag ->
                    tag.size >= 2 && tag[0] == "d" && tag[1] == dTag
                }
            }
            .maxWithOrNull(compareBy<NostrEvent> { it.createdAt }.thenBy { it.id })
            ?.id

    fun eventIdForAddressFlow(kind: Int, pubkey: String, dTag: String): Flow<String?> =
        _feedSignal
            .map { eventIdForAddress(kind, pubkey, dTag) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /**
     * The source of truth for coordinate-rooted comments and descendants.
     * NIP-22 kind-1111 (uppercase `A`, filtered to kind 1111 so stale legacy
     * coord-index entries can't leak) + genuine kind-1 replies to the article event
     * (idsByReplyTarget, excluding quote-only posts without a reply edge).
     */
    private fun articleCommentMembership(coord: String): ConversationMembership {
        val articleId = articleIdByCoord[coord]
        val nip22 = commentIdsByCoord[coord].orEmpty().asSequence()
            .filter { eventsById[it]?.kind == 1111 }
        val legacy = articleId?.let(idsByReplyTarget::get).orEmpty().asSequence()
            .filter { eventsById[it]?.kind == 1 }
        return expandConversationDescendants(
            seeds = nip22 + legacy,
            targetId = articleId,
            cap = CONVERSATION_MEMBER_LIMIT,
            eventProvider = eventsById::get,
            childrenOf = { idsByReplyTarget[it].orEmpty() },
        )
    }

    private fun articleComments(coord: String): List<FeedRow> =
        articleCommentMembership(coord).ids
            .mapNotNull { eventsById[it] }
            .sortedWith(compareBy<NostrEvent> { it.createdAt }.thenBy { it.id })
            .take(ARTICLE_COMMENT_PAGE_SIZE)
            .map { toFeedRow(it) }
    fun zapStats(eventId: String): ZapAggregate {
        // Source of truth = authenticated, receipt-backed rows. Legacy scalar
        // aggregates are deliberately never a fallback: they carry no receipt id
        // and therefore cannot be revalidated after an upgrade or restore.
        val receipts = zapDetailsForEvent(eventId).filter { it.eventId != null }
        return if (receipts.isEmpty()) ZapAggregate.EMPTY
        else ZapAggregate(receipts.size, receipts.sumOf { it.sats })
    }
    fun statsLastUpdated(eventId: String): Long = statsUpdatedAt[eventId] ?: 0L

    // ─── Engagement contributor queries (drawer) ────────────────────────────

    /** Deduplicated authors from the same membership as the conversation count. */
    fun replyPubkeysForEvent(eventId: String): List<String> {
        val ids = conversationMembership(eventId).ids
        val seen = HashSet<String>()
        for (id in ids) eventsById[id]?.pubkey?.let { seen.add(it) }
        return seen.toList()
    }

    /** Deduplicated pubkeys of users who reposted [eventId]. */
    fun repostPubkeysForEvent(eventId: String): List<String> {
        val coord = articleCoordForEvent(eventId)
        val direct = repostPubkeysByTarget[eventId]
        val viaCoord = if (coord != null) repostPubkeysByTarget[coord] else null
        return when {
            viaCoord == null -> direct?.toList() ?: emptyList()
            direct == null -> viaCoord.toList()
            else -> (direct + viaCoord).toList()
        }
    }

    /** Reaction info for all reactions to [eventId] — merges id-keyed and
     *  (for addressable events) coordinate-keyed reactions. */
    fun reactionsForEvent(eventId: String): List<ReactionInfo> {
        val coord = articleCoordForEvent(eventId)
        val direct = reactionsByTarget[eventId]
        val viaCoord = if (coord != null) reactionsByTarget[coord] else null
        return when {
            viaCoord == null -> direct?.toList() ?: emptyList()
            direct == null   -> viaCoord.toList()
            else             -> (direct + viaCoord).toList()
        }
    }

    /** Per-zap breakdown for [eventId]: sender, sats, optional comment. Merges
     *  id-keyed and (addressable) coordinate-keyed zaps, and collapses optimistic
     *  rows (eventId == null) once a matching receipt-backed row exists — so a
     *  self-zap shows ONE row, not an optimistic + receipt duplicate. */
    fun zapDetailsForEvent(eventId: String): List<ZapDetail> {
        val coord = articleCoordForEvent(eventId)
        fun snapshot(key: String?): List<ZapDetail> {
            val list = key?.let(zapDetailsByTarget::get) ?: return emptyList()
            return synchronized(list) { list.toList() }
        }
        return dedupeZapDetails(snapshot(eventId) + snapshot(coord))
    }

    /** De-dup zap rows: first by receipt id (a receipt merged from both the id and
     *  coordinate keys appears once), then drop optimistic placeholders (no receipt
     *  id) superseded by a receipt with the same sender + sats. Matching on
     *  (sender, sats) — NOT the comment — since the optimistic comment can differ
     *  from the receipt's (e.g. blank vs decrypted). */
    private fun dedupeZapDetails(rows: List<ZapDetail>): List<ZapDetail> {
        if (rows.size < 2) return rows
        val seenReceiptIds = HashSet<String>()
        val receipts = ArrayList<ZapDetail>()
        val optimistic = ArrayList<ZapDetail>()
        for (r in rows) {
            if (r.eventId != null) {
                if (seenReceiptIds.add(r.eventId)) receipts.add(r)
            } else {
                optimistic.add(r)
            }
        }
        if (optimistic.isEmpty()) return receipts
        val receiptKeys = receipts.map { (it.attribution as? ZapAttribution.Identified)?.pubkey to it.sats }.toSet()
        val keptOptimistic = optimistic.filter { ((it.attribution as? ZapAttribution.Identified)?.pubkey to it.sats) !in receiptKeys }
        return receipts + keptOptimistic
    }

    /** Lookup a decrypted and inner-signature-verified private zap. */
    internal fun getVerifiedPrivateZap(zapReceiptId: String): VerifiedPrivateZap? =
        verifiedPrivateZapsById[zapReceiptId]

    /**
     * Called by PrivateZapRepository when async decrypt completes successfully.
     * Writes the result and bumps stats so the affected event's notification
     * flow re-emits (notification row rebuilds with real sender).
     */
    internal fun acceptVerifiedPrivateZap(
        zapReceiptId: String,
        verified: VerifiedPrivateZap,
        targetId: String,
    ) {
        val authenticated = authenticatedZapReceiptsById[zapReceiptId] ?: return
        if (authenticated.targetId != targetId || authenticated.privateEnvelope == null) return
        verifiedPrivateZapsById[zapReceiptId] = verified
        privateZapPendingSignal.update { it + 1L }

        // Patch the drawer entry — swap anon pubkey for real sender,
        // upgrade comment from "" to the decrypted content. Matched by
        // receipt id (the eventId we wrote in handleZapReceipt). V10
        // entries have eventId=null and won't match — they stay anon.
        val list = zapDetailsByTarget[targetId]
        if (list != null) {
            synchronized(list) {
                val idx = list.indexOfFirst { it.eventId == zapReceiptId }
                if (idx >= 0) {
                    val old = list[idx]
                    list[idx] = old.copy(
                        attribution = ZapAttribution.Identified(
                            verified.senderPubkey,
                            verified.comment ?: (old.attribution as? ZapAttribution.Identified)?.comment,
                        ),
                    )
                }
            }
        }

        statsUpdatedAt[targetId] = System.currentTimeMillis()
        _statsInvalidations.tryEmit(StatsInvalidation.Targeted(setOf(targetId)))
        _statsSignal.value = System.nanoTime()
        // Bump the recipient's notification signal so the row re-emits
        // with the resolved real sender instead of "Anonymous".
        val ownPk = ownPubkey
        if (ownPk != null) bumpNotificationSignal(ownPk)
    }

    private fun pendingPrivateZapDecryptsSnapshot(): Set<PendingPrivateZapDecrypt> {
        val own = ownPubkey ?: return emptySet()
        return authenticatedZapReceiptsById.values.asSequence()
            .filter { receipt ->
                receipt.recipientPubkey == own &&
                    receipt.privateEnvelope != null &&
                    !verifiedPrivateZapsById.containsKey(receipt.receiptId)
            }
            .map { receipt ->
                val envelope = requireNotNull(receipt.privateEnvelope)
                PendingPrivateZapDecrypt(
                    zapReceiptId = receipt.receiptId,
                    anonCiphertext = envelope.ciphertext,
                    anonSignerPubkey = envelope.signerPubkey,
                    recipientPubkey = envelope.recipientPubkey,
                    targetTagName = envelope.targetTagName,
                    targetId = envelope.targetId,
                )
            }
            .toSet()
    }

    /**
     * Returns the subset of [eventIds] whose `statsUpdatedAt` is newer than [threshold].
     * Preserves input order. Replaces `EventStatsDao.getFreshEngagementIds`.
     */
    fun filterFreshEngagement(eventIds: List<String>, threshold: Long): List<String> =
        eventIds.filter { (statsUpdatedAt[it] ?: 0L) > threshold }

    // ─── A.5.1 T2: User feed queries ───────────────────────────────────────

    /**
     * User-scoped feed query: returns events authored by [pubkey], filtered by
     * [contentFilter] and [kinds], sorted by createdAt DESC, capped at [limit].
     *
     * contentFilter semantics (match FeedQuery contract):
     *   0 = all: all kinds in the set, no filter
     *   1 = notes only: roots/reposts, excluding replies and NIP-22 comments
     *   2 = replies only: kind-1 replies plus all NIP-22 kind-1111 comments
     */
    private fun userFeedEvents(
        pubkey: String,
        contentFilter: Int,
        kinds: Set<Int>,
        limit: Int,
    ): List<NostrEvent> {
        val ids = idsByPubkey[pubkey] ?: return emptyList()
        val events = ids.mapNotNull { eventsById[it] }.filter { it.kind in kinds }

        val filtered = when (contentFilter) {
            // Notes tab: kind-1 roots (no replies) + kind-6/16 reposts — matches userNotesFlow
            1 -> events.filter {
                (it.kind == 1 && it.replyToId == null && it.rootId == null) ||
                    it.kind == 6 || it.kind == 16 || it.kind == 1068 || it.kind == 9802
            }
            // NIP-22 addressable comments can have only A/a tags and no event-id parent.
            2 -> events.filter {
                it.kind == 1111 ||
                    (it.kind == 1 && (it.replyToId != null || it.rootId != null))
            }
            else -> events
        }

        return filtered.sortedByDescending { it.createdAt }.take(limit)
    }

    // ─── A.5.1 T2: Batch user entity lookup ───────────────────────────────

    /** Batch variant of [getUserEntity]. Returns entities in input order, skipping unknown pubkeys. */
    fun getUserEntities(pubkeys: List<String>): List<UserEntity> =
        pubkeys.mapNotNull { getUserEntity(it) }

    // ─── A.5.1 T2: Follower count cache ───────────────────────────────────

    /** Cache a NIP-45 COUNT result. Timestamp stored in seconds (parity with legacy storage). */
    fun cacheFollowerCount(pubkey: String, count: Long) {
        followerCountCache[pubkey] = Pair(count, System.currentTimeMillis() / 1000)
    }

    /** Returns (count, updatedAtSeconds) or (null, null) if not cached. */
    fun getFollowerCount(pubkey: String): Pair<Long?, Long?> {
        val cached = followerCountCache[pubkey] ?: return Pair(null, null)
        return Pair(cached.first, cached.second)
    }

    /**
     * Local discovery from verified MES content, ordered by recency (then event ID).
     * Call on Default. Both examined entries and notes are bounded, including
     * stale IDs/non-content entries; excluded people never spend candidate slots.
     */
    internal fun discoverySnapshot(owner: String, limit: Int = 32): LocalDiscoverySnapshot {
        if (ownPubkey != owner) return LocalDiscoverySnapshot()
        val follows = getFollows(owner).orEmpty()
        val muteList = getMuteList(owner)
        val candidateLimit = limit.coerceIn(0, 32)
        val users = LinkedHashMap<String, UserEntity>()
        val freq = HashMap<String, Int>()
        var examined = 0
        var counted = 0
        for (entry in recentByCreatedAt) {
            if (examined >= DISCOVERY_INDEX_SCAN_LIMIT || counted >= DISCOVERY_NOTE_SCAN_LIMIT) break
            examined++
            val event = eventsById[entry.id] ?: continue
            if (event.kind != 1) continue
            counted++
            if (isMuted(event, muteList)) continue
            val pubkey = event.pubkey
            if (users.size < candidateLimit && pubkey != owner && pubkey !in follows &&
                !isPubkeyMuted(pubkey, muteList) && pubkey !in users
            ) {
                // Unknown profiles/counts remain eligible and use the existing
                // bounded profile/WoT hydration after presentation projection.
                users[pubkey] = discoveryUser(pubkey)
            }
            event.tags.forEach { tag ->
                if (tag.size >= 2 && tag[0] == "t" && tag[1].isNotBlank()) {
                    val value = tag[1].lowercase()
                    freq[value] = (freq[value] ?: 0) + 1
                }
            }
        }
        val hashtags = freq.entries
            .sortedByDescending { it.value }
            .take(candidateLimit)
            .map { it.key to it.value }
        if (ownPubkey != owner) return LocalDiscoverySnapshot()
        return LocalDiscoverySnapshot(hashtags, users.values.toList(), examined, counted)
    }

    internal fun discoveryUser(pubkey: String, fallback: UserEntity? = null): UserEntity {
        val user = getUserEntity(pubkey) ?: fallback ?: UserEntity(pubkey = pubkey)
        val (count, updatedAt) = getFollowerCount(pubkey)
        return user.copy(followerCount = count, followerCountUpdatedAt = updatedAt)
    }

    // ─── A.5.1 T2: Optimistic follow mutations ───────────────────────────

    /** Optimistic add: appends [targetPubkey] to [ownPubkey]'s follows set. */
    fun addFollow(ownPubkey: String, targetPubkey: String) {
        val current = followsByPubkey[ownPubkey] ?: emptySet()
        updateFollows(ownPubkey, current + targetPubkey, System.currentTimeMillis() / 1000)
    }

    /** Optimistic remove: drops [targetPubkey] from [ownPubkey]'s follows set. */
    fun removeFollow(ownPubkey: String, targetPubkey: String) {
        val current = followsByPubkey[ownPubkey] ?: return
        updateFollows(ownPubkey, current - targetPubkey, System.currentTimeMillis() / 1000)
    }

    // ─── A.5.1 T2: Profile freshness queries ─────────────────────────────

    /** Returns subset of [pubkeys] whose profileUpdatedAt is newer than [threshold] (millis). Preserves input order. */
    fun filterFreshPubkeys(pubkeys: List<String>, threshold: Long): List<String> =
        pubkeys.filter { (profileUpdatedAt[it] ?: 0L) > threshold }

    /** Returns pubkeys whose profileUpdatedAt is older than [olderThan] (millis) or never set. */
    fun stalePubkeys(olderThan: Long): List<String> {
        val allKnown = HashSet<String>()
        allKnown.addAll(profilesByPubkey.keys)
        allKnown.addAll(idsByPubkey.keys)
        return allKnown.filter { (profileUpdatedAt[it] ?: 0L) < olderThan }
    }

    // ─── A.5.1 T4: Actor-side action state flows ─────────────────────────

    /** Expand a raw actor-target set so coordinate targets (#a/#A on an article)
     *  also include the resolved article event id — otherwise `articleId in reacted`
     *  misses for a like keyed by coordinate. */
    private fun withResolvedCoords(targets: Set<String>?): Set<String> {
        if (targets.isNullOrEmpty()) return emptySet()
        // Always return a fresh snapshot — never the live mutable index set, or
        // distinctUntilChanged would compare a reference against its own mutation
        // and stop emitting (breaks reactive icon updates).
        return buildSet {
            for (t in targets) {
                add(t)
                if (':' in t) articleIdByCoord[t]?.let { add(it) }
            }
        }
    }

    /** Set of target event IDs the given [pubkey] has reacted to (kind 7). */
    fun reactedEventIdsFlow(pubkey: String): Flow<Set<String>> =
        _actionSignal
            .map { withResolvedCoords(reactedTargetsByActor[pubkey]) }
            .distinctUntilChanged()

    /** Set of target event IDs the given [pubkey] has reposted (kind 6). */
    fun repostedEventIdsFlow(pubkey: String): Flow<Set<String>> =
        _actionSignal
            .map { withResolvedCoords(repostedTargetsByActor[pubkey]) }
            .distinctUntilChanged()

    fun reactionEventIdsForTarget(pubkey: String, targetId: String): Set<String> =
        actionEventIdsForTarget(reactionEventIdsByActorTarget, pubkey, targetId, setOf(7))

    fun repostEventIdsForTarget(pubkey: String, targetId: String): Set<String> =
        actionEventIdsForTarget(repostEventIdsByActorTarget, pubkey, targetId, setOf(6, 16))

    private fun actionEventIdsForTarget(
        index: ConcurrentHashMap<ActorTargetKey, MutableSet<String>>,
        pubkey: String,
        targetId: String,
        kinds: Set<Int>,
    ): Set<String> {
        val indexed = index[actionKey(pubkey, targetId)]?.toSet().orEmpty()
        if (indexed.isNotEmpty()) return indexed
        val eventIds = idsByPubkey[pubkey]?.toList() ?: return emptySet()
        return eventIds.mapNotNull { eventsById[it] }
            .filter { event ->
                event.kind in kinds && when (event.kind) {
                    7 -> reactionTargetId(event) == targetId
                    6, 16 -> repostTargetId(event) == targetId
                    else -> false
                }
            }
            .mapTo(mutableSetOf()) { it.id }
    }

    /** Set of target event IDs the given [pubkey] has zapped (kind 9734, NOT 9735). */
    fun zappedEventIdsFlow(pubkey: String): Flow<Set<String>> =
        _actionSignal
            .map { withResolvedCoords(zappedTargetsByActor[pubkey]) }
            .distinctUntilChanged()

    /** NIP-88 responses for a poll. Consumers apply the poll's time bounds and vote mode. */
    fun pollResponsesFlow(pollId: String): Flow<List<NostrEvent>> =
        _actionSignal
            .map { pollResponses(pollId) }
            .distinctUntilChanged()

    private fun pollResponses(pollId: String): List<NostrEvent> {
        val result = ArrayList<NostrEvent>()
        for (id in idsByKind[1018].orEmpty()) {
            val event = eventsById[id] ?: continue
            val target = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.getOrNull(1)
            if (target != pollId) continue
            if (event.tags.none { it.size >= 2 && it[0] == "response" }) continue
            result.add(event)
        }
        return result.sortedWith(compareBy<NostrEvent> { it.pubkey }.thenBy { it.createdAt }.thenBy { it.id })
    }

    /** Synchronous check: has the current user reacted to or reposted [eventId]?
     *  Used by CardHydrator to skip backfill for already-lit posts. Also checks the
     *  article coordinate so a coordinate-keyed own like/repost counts. */
    fun isOwnEngaged(eventId: String): Boolean {
        val pk = ownPubkey ?: return false
        val coord = articleCoordForEvent(eventId)
        val reacted = reactedTargetsByActor[pk]
        val reposted = repostedTargetsByActor[pk]
        return reacted?.contains(eventId) == true || reposted?.contains(eventId) == true ||
            (coord != null && (reacted?.contains(coord) == true || reposted?.contains(coord) == true))
    }

    /**
     * Insert an optimistic zap detail so the engagement drawer shows the
     * user's chip immediately after payment, before the kind-9735 receipt
     * arrives from the LNURL service.
     */
    fun addOptimisticZapDetail(targetId: String, senderPubkey: String, sats: Long, comment: String?) {
        zapDetailsByTarget
            .computeIfAbsent(targetId) { java.util.Collections.synchronizedList(mutableListOf()) }
            .add(ZapDetail.identified(senderPubkey, sats, comment, eventId = null))
        statsUpdatedAt[targetId] = System.currentTimeMillis()
        _statsInvalidations.tryEmit(StatsInvalidation.Targeted(setOf(targetId)))
    }

    /**
     * Restore repair: authenticate retained kind-9735 events and rebuild typed
     * details/totals from those receipts. Snapshot contributor rows are never a
     * trust source; only local optimistic rows are restored directly. Receipts for
     * the signed-in user remain hidden while zapper authority is unavailable and
     * are reconciled by [updateOwnZapServiceAuthority]. Idempotent by receipt id.
     */
    internal fun repairZapDetailsFromReceipts() {
        val dirty = InsertDirty()
        val lock = contentMutationLocks.getValue(9735)
        synchronized(lock) {
            val receiptIds = idsByKind[9735]?.toList().orEmpty()
            for (rid in receiptIds) {
                val event = eventsById[rid] ?: continue
                if (reconcileStoredZapReceipt(event, dirty)) {
                    indexNotificationRecipients(event)
                }
            }
        }
        flushDirty(dirty)
    }

    /**
     * Register the anon pubkey of an outgoing private zap to [targetId] so a
     * later kind-9735 receipt (anon-signed) is recognized as ours and its drawer
     * row is promoted to own. Also reconciles a receipt that ALREADY arrived
     * (before this call): any receipt-backed row under [targetId]/its coord whose
     * sender == [anonPubkey] is patched to own in place, and the existing
     * (sender, sats) dedup then collapses it against the optimistic own row.
     * Returns true iff it patched an already-present receipt — the caller uses
     * that to clear the optimistic overlay (the live emit was missed because the
     * receipt was processed before the mapping existed). Sender-local only.
     */
    internal fun registerPendingPrivateZap(targetId: String, anonPubkey: String): Boolean {
        val own = ownPubkey
        if (own == null || anonPubkey == own) return false
        addOwnAnonZap(anonPubkey)
        var matched = false
        val keys = listOfNotNull(targetId, articleCoordForEvent(targetId))
        for (key in keys) {
            val list = zapDetailsByTarget[key] ?: continue
            synchronized(list) {
                val it = list.listIterator()
                while (it.hasNext()) {
                    val row = it.next()
                    val authenticated = row.eventId?.let(authenticatedZapReceiptsById::get)
                    if (authenticated?.requestSignerPubkey == anonPubkey &&
                        authenticated.attribution == ZapAttribution.IntentionallyAnonymous
                    ) {
                        it.set(
                            row.copy(
                                attribution = ZapAttribution.Identified(own, (row.attribution as? ZapAttribution.Identified)?.comment),
                            )
                        )
                        matched = true
                    }
                }
            }
        }
        if (matched) {
            statsUpdatedAt[targetId] = System.currentTimeMillis()
            _statsInvalidations.tryEmit(StatsInvalidation.Targeted(setOf(targetId)))
        }
        return matched
    }

    /** True if a receipt-backed zap by OUR pubkey is present for [eventId] (or its
     *  article coord) — the state predicate behind the race-safe optimistic-overlay
     *  clear (covers a receipt processed before the VM's flow collector subscribed). */
    fun hasOwnZapReceipt(eventId: String): Boolean {
        val own = ownPubkey ?: return false
        fun anyOwnReceipt(key: String?): Boolean {
            val list = key?.let { zapDetailsByTarget[it] } ?: return false
            return synchronized(list) { list.any { it.eventId != null && (it.attribution as? ZapAttribution.Identified)?.pubkey == own } }
        }
        return anyOwnReceipt(eventId) || anyOwnReceipt(articleCoordForEvent(eventId))
    }

    /**
     * Invalidate cached FeedRows for the given event IDs so the next feedFlow scan
     * rebuilds them with fresh stats. Called after engagement batch completion.
     */
    fun invalidateFeedRowCache(eventIds: Collection<String>) {
        if (eventIds.isEmpty()) return
        for (id in eventIds) {
            feedRowCache.remove(id)
            feedRowAccessedAt.remove(id)
        }
        _statsSignal.value = System.nanoTime()
        _statsInvalidations.tryEmit(StatsInvalidation.Targeted(eventIds.toSet()))
    }

    // ─── A.5.1 T3: Search flows ────────────────────────────────────────────

    /** Reactive note search: kind 1 + 30023, case-insensitive words or phrases, createdAt DESC, limit 50. */
    fun searchNotesFlow(query: String): Flow<List<FeedRow>> =
        _feedSignal
            .map { searchNotes(query) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    private fun searchNotes(query: String): List<FeedRow> {
        return eventsById.values
            .filter { (it.kind == 1 || it.kind == 30023) && containsNoteSearchText(it.content, query) }
            .sortedByDescending { it.createdAt }
            .take(50)
            .map { toFeedRow(it) }
    }

    /** Reactive hashtag search: finds kind-1 events with a matching `t` tag. */
    fun searchNotesByHashtagFlow(tag: String): Flow<List<FeedRow>> =
        _feedSignal
            .map { searchNotesByHashtag(tag) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    private fun searchNotesByHashtag(tag: String): List<FeedRow> {
        val lower = tag.lowercase()
        return eventsById.values
            .filter { event ->
                event.kind == 1 && event.tags.any { t ->
                    t.size >= 2 && t[0] == "t" && t[1].lowercase() == lower
                }
            }
            .sortedByDescending { it.createdAt }
            .take(50)
            .map { toFeedRow(it) }
    }

    /**
     * Reactive profile candidate search over identity fields only.
     *
     * This deliberately does not rank or apply the 50-row display limit. The
     * consumer applies the single WoT-aware ranking pass before truncation.
     */
    fun searchUsersFlow(query: String): Flow<List<UserEntity>> =
        _profileSignal
            .map { searchUsers(query) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    private fun searchUsers(query: String): List<UserEntity> {
        return boundedIdentitySearchCandidates(
            users = profilesByPubkey.values.asSequence().mapNotNull { event ->
                getUserEntity(event.pubkey)
            },
            query = query,
            limit = SEARCH_PROFILE_MATCH_CAP,
        )
    }

    /** Presentation-only peek: never synthesize rows, scan a thread or retain evicted payloads. */
    internal fun cachedFeedRow(eventId: String): FeedRow? =
        feedRowCache[eventId]?.row?.takeIf { eventsById.containsKey(eventId) }

    /** Exact ID lookup returning FeedRows, sorted by createdAt DESC. */
    fun feedRowsByIds(ids: Set<String>): List<FeedRow> =
        ids.mapNotNull { eventsById[it] }
            .sortedByDescending { it.createdAt }
            .map { toFeedRow(it) }

    /**
     * Synthesize a FeedRow from an event that may or may not be in this store.
     * Used by FeedViewModel.feedRows when an event has arrived in the consumer's
     * timeline state but the event-processor hasn't inserted it into MES yet.
     *
     * The returned FeedRow has un-hydrated metadata (no author profile fields,
     * no parent reference data); CardHydrator fills these in once visible.
     */
    fun synthesizeFeedRow(event: NostrEvent): FeedRow = toFeedRow(event)

    // ─── Reactive flows ─────────────────────────────────────────────────────

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun userFeedFlow(
        pubkey: String,
        contentFilter: Int = 0,
        kinds: Set<Int> = PROFILE_NOTE_REPLY_EVENT_KIND_SET + 30023,
        limit: Int = 200,
    ): Flow<List<FeedRow>> =
        // No _statsSignal: stats changes don't alter feed membership/order, and
        // per-card statsFlow carries the counts. _profileSignal stays — the
        // emitted rows embed author name/picture resolved at emission time
        // with no per-card reactive profile path through this flow.
        combine(_feedSignal, _profileSignal) { _, _ -> }
            .sample(200)
            .map { userFeedEvents(pubkey, contentFilter, kinds, limit).map { toFeedRow(it) } }
            .flowOn(Dispatchers.Default)

    fun followsFlow(pubkey: String): Flow<Set<String>> =
        _followsSignal.map { getFollows(pubkey) ?: emptySet() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun followersFlow(pubkey: String): Flow<Set<String>> =
        _followsSignal.map { followersOf(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun profileFlow(pubkey: String): Flow<NostrEvent?> =
        _profileSignal.map { getProfile(pubkey) }
            .flowOn(Dispatchers.Default)

    /** Thread flow with fixpoint collection — re-emits when feed signal bumps. */
    fun threadFlow(rootId: String): Flow<List<NostrEvent>> =
        _feedSignal.map { collectThread(rootId) }
            .flowOn(Dispatchers.Default)

    /** Thread flow producing FeedRow for UI consumption (ThreadViewModel). */
    fun threadFeedRowFlow(rootId: String): Flow<List<FeedRow>> =
        // _feedSignal only: ThreadScreen wires per-card statsFlow/profileFlow
        // through ThreadViewModel, so stats/profile bumps don't need to
        // recompute the whole thread list.
        _feedSignal
            .map { collectThread(rootId).map { toFeedRow(it) } }
            .flowOn(Dispatchers.Default)

    private fun collectThread(rootId: String): List<NostrEvent> {
        val replies = conversationMembership(rootId).ids.mapNotNull(eventsById::get)
        return (listOfNotNull(eventsById[rootId]) + replies)
            .sortedWith(compareBy<NostrEvent> { it.createdAt }.thenBy { it.id })
    }

    // ─── Event/User entity getters ──

    /** Convert NostrEvent to EventEntity. Returns null if event not found. */
    fun getEventEntity(eventId: String): EventEntity? {
        val event = eventsById[eventId] ?: return null
        return event.toEventEntity()
    }

    /** Return the raw NostrEvent for an event ID, or null if not stored. */
    fun getNostrEvent(eventId: String): NostrEvent? = eventsById[eventId]

    /** Convert profile NostrEvent to UserEntity. Returns null if no profile stored. */
    fun getUserEntity(pubkey: String): UserEntity? {
        val profile = profilesByPubkey[pubkey] ?: return null
        val fields = cachedProfileFields(pubkey)
        return UserEntity(
            pubkey = pubkey,
            name = fields["name"],
            displayName = fields["display_name"],
            about = fields["about"],
            picture = fields["picture"],
            nip05 = fields["nip05"],
            lud16 = fields["lud16"],
            banner = fields["banner"],
            website = fields["website"],
            createdAt = profile.createdAt,
            updatedAt = profileUpdatedAt[pubkey] ?: 0L,
        )
    }

    /** Observe a single event by ID. Emits null until the event arrives. */
    fun eventEntityFlow(eventId: String): Flow<EventEntity?> =
        _feedSignal.map { getEventEntity(eventId) }

    /** Observe a single user profile by pubkey. Emits null until the profile arrives. */
    fun userEntityFlow(pubkey: String): Flow<UserEntity?> =
        _profileSignal.map { getUserEntity(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    internal fun verifiedProfileRelayHints(pubkey: String, nip05: String?): List<String> {
        val key = nip05?.let { nip05VerificationCacheKey(pubkey, it) } ?: return emptyList()
        val entry = nip05VerificationCache[key] ?: return emptyList()
        return if (entry.status == Nip05VerificationStatus.VERIFIED && entry.isValidAt(System.currentTimeMillis())) {
            entry.relayHints
        } else emptyList()
    }

    /** A resumed profile can receive its verified relay hints before or after its metadata. */
    internal fun missingPictureRelayHints(pubkey: String): Flow<List<String>> =
        combine(userEntityFlow(pubkey), nip05VerificationSignal) { user, _ ->
            if (!profileMissingPicture(user)) return@combine emptyList()
            val hints = verifiedProfileRelayHints(pubkey, user?.nip05)
            if (hints.isEmpty()) return@combine emptyList()
            val profile = getProfile(pubkey) ?: return@combine emptyList()
            val seen = (sequenceOf(profile.relayUrl) + profile.relaysSeen.asSequence())
                .mapNotNull(::normalizeNip05RelayHint).toSet()
            hints.filterNot(seen::contains)
        }.distinctUntilChanged()

    internal fun nip05VerificationFlow(
        pubkey: String,
        nip05: String,
    ): Flow<Nip05VerificationStatus> {
        val key = nip05VerificationCacheKey(pubkey, nip05)
            ?: return kotlinx.coroutines.flow.flowOf(Nip05VerificationStatus.UNKNOWN)
        return nip05VerificationSignal
            .map { currentNip05Verification(key, nowMs = System.currentTimeMillis()) }
            .distinctUntilChanged()
    }

    internal fun currentNip05Verification(
        key: Nip05VerificationCacheKey,
        nowMs: Long = System.currentTimeMillis(),
    ): Nip05VerificationStatus {
        val entry = nip05VerificationCache[key] ?: return Nip05VerificationStatus.UNKNOWN
        if (!isCurrentProfileNip05Claim(key)) {
            if (nip05VerificationCache.remove(key, entry)) bumpNip05VerificationSignal()
            return Nip05VerificationStatus.UNKNOWN
        }
        if (entry.isValidAt(nowMs)) return entry.status
        if (nip05VerificationCache.remove(key, entry)) bumpNip05VerificationSignal()
        return Nip05VerificationStatus.UNKNOWN
    }

    internal fun storeNip05Verification(
        entry: Nip05VerificationCacheEntry,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!entry.isValidAt(nowMs)) return false
        if (!isCurrentProfileNip05Claim(entry.key)) return false

        nip05VerificationCache[entry.key] = entry
        trimNip05VerificationCache()
        bumpNip05VerificationSignal()
        return true
    }

    private fun retainNip05VerificationForCurrentProfile(pubkey: String, nip05: String?) {
        val normalizedPubkey = pubkey.lowercase()
        val currentKey = nip05?.let { nip05VerificationCacheKey(normalizedPubkey, it) }
        val staleKeys = nip05VerificationCache.keys
            .filter { it.pubkey == normalizedPubkey && it != currentKey }
        var changed = false
        for (staleKey in staleKeys) {
            changed = nip05VerificationCache.remove(staleKey) != null || changed
        }
        if (changed) bumpNip05VerificationSignal()
    }

    internal fun isCurrentProfileNip05Claim(key: Nip05VerificationCacheKey): Boolean {
        if (!profilesByPubkey.containsKey(key.pubkey)) return true
        return profileFieldsCache[key.pubkey]?.get("nip05")?.trim() == key.nip05
    }

    internal fun nip05VerificationSnapshot(
        nowMs: Long = System.currentTimeMillis(),
    ): List<Nip05VerificationCacheEntry> {
        val valid = ArrayList<Nip05VerificationCacheEntry>(nip05VerificationCache.size)
        var changed = false
        for ((key, entry) in nip05VerificationCache) {
            if (entry.isValidAt(nowMs) && isCurrentProfileNip05Claim(key)) {
                valid.add(entry)
            } else {
                changed = nip05VerificationCache.remove(key, entry) || changed
            }
        }
        if (changed) bumpNip05VerificationSignal()
        return valid.sortedByDescending { it.checkedAtMs }.take(NIP05_CACHE_CAP)
    }

    private fun trimNip05VerificationCache() {
        if (nip05VerificationCache.size <= NIP05_CACHE_CAP) return
        val overflow = nip05VerificationCache.entries
            .sortedBy { it.value.checkedAtMs }
            .take(nip05VerificationCache.size - NIP05_CACHE_CAP)
        for ((key, entry) in overflow) {
            nip05VerificationCache.remove(key, entry)
        }
    }

    private fun clearNip05VerificationCache() {
        nip05VerificationCache.clear()
        bumpNip05VerificationSignal()
    }

    private fun bumpNip05VerificationSignal() {
        nip05VerificationSignal.value = nip05VerificationSignal.value + 1L
    }

    /**
     * Observe per-event engagement counts. Used by EventActionBar so individual
     * cards update their counts without going through a list-wide signal trigger.
     *
     * Targeted invalidations fire when a reply/reaction/repost/zap changes this
     * event. [EventStats] equality suppresses emission when THIS event's counts
     * didn't change — so a kind-7 reaction on an unrelated event doesn't
     * recompose 100 visible cards, only the affected card.
     */
    fun statsFlow(eventId: String): Flow<EventStats> =
        _statsInvalidations
            // Register with the hot invalidation stream before reading the
            // initial value. onStart reads first and subscribes second, leaving
            // a gap where an admission/eviction invalidation can be lost.
            .onSubscription {
                emit(StatsInvalidation.Targeted(setOf(eventId)))
            }
            .filter { inv ->
                when (inv) {
                    is StatsInvalidation.Targeted -> eventId in inv.ids
                    StatsInvalidation.Broadcast -> true
                }
            }
            .map { currentStats(eventId) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    private fun currentStats(eventId: String): EventStats {
        val zap = zapStats(eventId)
        val replies = conversationMembership(eventId)
        return EventStats(
            replyCount = replies.ids.size,
            repostCount = repostCount(eventId),
            reactionCount = reactionCount(eventId),
            zapCount = zap.count,
            zapTotalSats = zap.totalSats,
            replyCountTruncated = replies.truncated,
        )
    }

    /** Non-Flow snapshot of current engagement counts for a post. */
    fun currentStatsSnapshot(eventId: String): EventStats = currentStats(eventId)

    // ─── Outbox routing ─────────────────────────────────────────────────────

    /** Relay URLs that have delivered events by [pubkey]. For profile fallback
     *  routing — a relay serving an author's kind-1s likely has their kind-0.
     *  Snapshots the concurrent [idsByPubkey] set before iteration (Rule #23). */
    fun relaysSeenForPubkey(pubkey: String): Set<String> {
        val eventIds = idsByPubkey[pubkey]?.toList() ?: return emptySet()
        val relays = mutableSetOf<String>()
        for (id in eventIds.take(20)) {
            val event = eventsById[id] ?: continue
            relays.addAll(event.relaysSeen)
            if (relays.size >= 8) break
        }
        return relays
    }

    override fun writeRelaysFor(pubkey: String): List<String> =
        relayListsByPubkey[pubkey]?.write ?: emptyList()

    /**
     * Author outboxes for on-demand resolution. A real kind-10002 always wins;
     * only authors whose accepted kind-0 identifies them as a mostr bridge get
     * the recorded bootstrap relay when no relay list exists.
     */
    fun lookupWriteRelaysFor(pubkey: String): List<String> =
        relayListsByPubkey[pubkey]?.write
            ?: profileDerivedLookupRelaysByPubkey[pubkey].orEmpty()

    override fun readRelaysFor(pubkey: String): List<String> =
        relayListsByPubkey[pubkey]?.read ?: emptyList()

    fun writeRelaysFlow(pubkey: String): Flow<List<String>> =
        _relayConfigSignal.map { writeRelaysFor(pubkey) }
            .distinctUntilChanged().flowOn(Dispatchers.Default)

    /** Snapshot of all relay lists (pubkey → RelayList). Used by OutboxRelayResolver. */
    fun allRelayListsSnapshot(): Map<String, RelayList> =
        HashMap(relayListsByPubkey)

    /** Reactive flow of all relay lists. Emits on every kind-10002 update. */
    fun allRelayListsFlow(): Flow<Map<String, RelayList>> =
        _relayConfigSignal
            .map { allRelayListsSnapshot() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    // ─── A.5.1 T5a: Relay config query APIs ────────────────────────────────

    fun getBlockedRelayUrls(pubkey: String): List<String> =
        blockedRelaysByPubkey[pubkey] ?: emptyList()

    fun getSearchRelayUrls(pubkey: String): List<String> =
        searchRelaysByPubkey[pubkey] ?: emptyList()

    fun getFavoriteRelayConfigs(pubkey: String): List<FavoriteEntry> =
        favoritesByPubkey[pubkey] ?: emptyList()

    fun getReadWriteRelayConfigs(pubkey: String): List<RelayConfig> =
        readWriteRelayConfigsByPubkey[pubkey] ?: emptyList()

    fun getProfileRelayFacts(pubkey: String): ProfileRelayFacts = ProfileRelayFacts(
        relays = getReadWriteRelayConfigs(pubkey),
        searchRelays = getSearchRelayUrls(pubkey),
        blockedRelays = getBlockedRelayUrls(pubkey),
        publishedKinds = setOf(10002, 10006, 10007).filterTo(mutableSetOf()) { kind ->
            relayKindCreatedAt.containsKey("$pubkey:$kind")
        },
    )

    // ─── A.5.1 T5a: Relay config reactive Flows ────────────────────────────

    fun blockedRelayUrlsFlow(pubkey: String): Flow<List<String>> =
        _relayConfigSignal
            .map { getBlockedRelayUrls(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun searchRelayUrlsFlow(pubkey: String): Flow<List<String>> =
        _relayConfigSignal
            .map { getSearchRelayUrls(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun readWriteRelayConfigsFlow(pubkey: String): Flow<List<RelayConfig>> =
        _relayConfigSignal
            .map { getReadWriteRelayConfigs(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun profileRelayFactsFlow(pubkey: String): Flow<ProfileRelayFacts> =
        _relayConfigSignal
            .map { getProfileRelayFacts(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun profileRelayCountFlow(pubkey: String): Flow<Int?> =
        profileRelayFactsFlow(pubkey)
            .map { facts -> deriveProfileRelayCount(10002 in facts.publishedKinds, facts.relays) }
            .distinctUntilChanged()

    fun favoriteRelayConfigsFlow(pubkey: String): Flow<List<FavoriteEntry>> =
        _relayConfigSignal
            .map { getFavoriteRelayConfigs(pubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    // ─── NIP-85 WoT query APIs (kind 30382 / kind 10040) ─────────────────

    fun isActiveWotProvider(pubkey: String): Boolean =
        normalizeHexPubkey(pubkey) == activeWotProviderPubkey

    fun setActiveWotProvider(providerPubkey: String, relayHint: String = DEFAULT_WOT_RELAY, allowDiscovery: Boolean = true) {
        val normalizedProvider = normalizeHexPubkey(providerPubkey) ?: DEFAULT_WOT_PROVIDER_PUBKEY
        val normalizedRelay = normalizeRelayUrl(relayHint) ?: DEFAULT_WOT_RELAY
        synchronized(wotProviderLock) {
            if (normalizedProvider == activeWotProviderPubkey && normalizedRelay == activeWotProviderRelay && allowDiscovery == allowWotRelayDiscovery) return
            if (normalizedProvider != activeWotProviderPubkey) clearWotAssertionsLocked() else clearWotMissesLocked()
            activeWotProviderPubkey = normalizedProvider
            activeWotProviderRelay = normalizedRelay
            allowWotRelayDiscovery = allowDiscovery
            wotQueryRelay = normalizedRelay
        }
        _wotSignal.value = System.nanoTime()
    }

    internal fun useWotQueryRelay(owner: String?, signer: String, hint: String, relay: String, allowDiscovery: Boolean): Boolean {
        synchronized(wotProviderLock) {
            if (owner != ownPubkey || signer != activeWotProviderPubkey || hint != activeWotProviderRelay ||
                allowDiscovery != allowWotRelayDiscovery) return false
            if (relay == wotQueryRelay) return true
            clearWotMissesLocked()
            wotQueryRelay = relay
        }
        _wotSignal.value = System.nanoTime()
        return true
    }

    fun activeWotProvider(): WotProviderDescriptor =
        WotProviderDescriptor(
            providerPubkey = activeWotProviderPubkey,
            relayHint = activeWotProviderRelay,
            updatedAt = 0L,
        )

    fun effectiveWotProvider(): WotProviderDescriptor = synchronized(wotProviderLock) {
        WotProviderDescriptor(activeWotProviderPubkey, wotQueryRelay, updatedAt = 0L)
    }

    fun ownWotProviderFromRegistry(): WotProviderDescriptor? = ownWotProviderRegistry

    fun ownWotProviderEncryptedContent(): String? = ownWotProviderEncryptedContent

    fun latestOwnWotProviderRegistryEvent(): NostrEvent? {
        val own = ownPubkey ?: return null
        return eventsById.values
            .asSequence()
            .filter { it.kind == 10040 && it.pubkey == own }
            .maxByOrNull { it.createdAt }
    }

    fun getWotAssertions(): Map<String, WotAssertionEntity> {
        val now = System.currentTimeMillis()
        return wotBySubject.filterValues { it.freshAt(now) }
    }

    fun hasWotData(): Boolean = wotBySubject.isNotEmpty() || wotQueriedSubjects.isNotEmpty()

    internal fun hasFreshWotCoverage(subjects: Collection<String>): Boolean {
        val now = System.currentTimeMillis()
        return subjects.isNotEmpty() && subjects.all { subject ->
            wotBySubject[subject]?.freshAt(now) ?: (subject in wotQueriedSubjects)
        }
    }

    fun wotFor(pubkey: String): WotLookup = when (val result = displayWotFor(pubkey)) {
        is WotLookup.Scored -> if (result.cached) WotLookup.Pending else result
        else -> result
    }

    fun displayWotFor(pubkey: String): WotLookup = displayWotFor(pubkey, System.currentTimeMillis())

    internal fun displayWotFor(pubkey: String, now: Long): WotLookup {
        val subject = normalizeHexPubkey(pubkey) ?: return WotLookup.Pending
        val assertion = wotBySubject[subject]
        if (assertion != null) {
            if (!assertion.displayableAt(now)) return WotLookup.Pending
            wotAccessedAt[subject] = System.nanoTime()
            return WotLookup.Scored(assertion, cached = !assertion.freshAt(now))
        }
        if (subject !in wotQueriedSubjects) return WotLookup.Pending
        wotAccessedAt[subject] = System.nanoTime()
        return WotLookup.Absent
    }

    internal fun wotCacheSnapshot(): WotScoreSnapshot? = synchronized(wotProviderLock) {
        val owner = ownPubkey ?: return null
        val now = System.currentTimeMillis()
        WotScoreSnapshot(owner, activeWotProviderPubkey, wotBySubject.values.filter { it.displayableAt(now) })
    }

    internal fun restoreWotScores(snapshot: WotScoreSnapshot) {
        synchronized(wotProviderLock) {
            if (ownPubkey != snapshot.owner || activeWotProviderPubkey != snapshot.provider ||
                snapshot.scores.size > WOT_ASSERTION_CAP) return
            val now = System.currentTimeMillis()
            // Rewrite a matching cache that accumulated expired rows while the app was stopped.
            if (snapshot.scores.any { !it.displayableAt(now) }) wotCacheRevision++
            for (score in snapshot.scores) {
                if (score.providerPubkey != snapshot.provider || normalizeHexPubkey(score.subjectPubkey) != score.subjectPubkey ||
                    score.rank !in 0..100 || !score.displayableAt(now) || score.subjectPubkey in wotQueriedSubjects) continue
                if (wotBySubject.putIfAbsent(score.subjectPubkey, score) == null) {
                    wotAccessedAt[score.subjectPubkey] = System.nanoTime()
                }
            }
            trimWotAssertionsIfNeeded()
        }
        notifyWotAgeChanged()
    }

    internal fun refreshWotAges(now: Long = System.currentTimeMillis()) {
        synchronized(wotProviderLock) {
            for ((subject, score) in wotBySubject) {
                if (score.displayableAt(now)) continue
                wotBySubject.remove(subject)
                wotQueriedSubjects.remove(subject)
                wotAccessedAt.remove(subject)
                wotCacheRevision++
            }
        }
        notifyWotAgeChanged()
    }

    private fun notifyWotAgeChanged() {
        _wotSignal.value = System.nanoTime()
    }

    internal fun nextWotAgeChange(now: Long): Long? =
        wotBySubject.values.minOfOrNull { it.nextAgeChange(now) }?.takeIf { it != Long.MAX_VALUE }

    fun wotFlow(pubkey: String): Flow<WotLookup> =
        _wotSignal
            .map { wotFor(pubkey) }
            .onStart { emit(wotFor(pubkey)) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun markWotSubjectsQueried(subjects: Collection<String>) {
        var changed = false
        synchronized(wotProviderLock) {
            for (subject in subjects.mapNotNull { normalizeHexPubkey(it) }) {
                wotAccessedAt[subject] = System.nanoTime()
                if (wotQueriedSubjects.add(subject)) changed = true
            }
            if (changed) {
                trimWotAssertionsIfNeeded()
            }
        }
        if (changed) _wotSignal.value = System.nanoTime()
    }

    fun clearWotAssertions() {
        val changed = synchronized(wotProviderLock) {
            clearWotAssertionsLocked()
        }
        if (changed) _wotSignal.value = System.nanoTime()
    }

    private fun clearWotMissesLocked() {
        for (subject in wotQueriedSubjects) {
            if (subject !in wotBySubject.keys) wotAccessedAt.remove(subject)
        }
        wotQueriedSubjects.clear()
    }

    private fun clearWotAssertionsLocked(): Boolean {
        if (wotBySubject.isEmpty() && wotQueriedSubjects.isEmpty() && wotAccessedAt.isEmpty()) return false
        wotCacheRevision++
        wotBySubject.clear()
        wotQueriedSubjects.clear()
        wotAccessedAt.clear()
        return true
    }

    // ─── Relay monitor query APIs (kind 30166 / NIP-66) ──────────────────

    override fun getRelayMonitors(): Map<String, RelayMonitorEntity> =
        HashMap(relayMonitorsByUrl)

    fun relayMonitorCount(): Int = relayMonitorsByUrl.size

    fun relayMonitorsFlow(): Flow<Map<String, RelayMonitorEntity>> =
        _relayMonitorSignal
            .map { getRelayMonitors() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun getRelayIdentity(url: String): RelayIdentityEntity? {
        val normalized = normalizeRelayEndpoint(url) ?: return null
        return relayIdentitiesByUrl[normalized]
    }

    /** Store a successful device NIP-11 identity read. Newer device reads win. */
    fun putRelayIdentity(
        url: String,
        name: String?,
        iconUrl: String?,
        fetchedAt: Long,
    ): Boolean {
        val normalized = normalizeRelayEndpoint(url) ?: return false
        val incoming = RelayIdentityEntity(
            relayUrl = normalized,
            name = name?.trim()?.takeIf(String::isNotBlank),
            iconUrl = iconUrl?.trim()?.takeIf(String::isNotBlank),
            fetchedAt = fetchedAt,
        )
        var changed = false
        relayIdentitiesByUrl.compute(normalized) { _, existing ->
            when {
                existing != null && existing.fetchedAt > fetchedAt -> existing
                existing == incoming -> existing
                else -> incoming.also { changed = true }
            }
        }
        if (!changed) return false

        val overflow = relayIdentitiesByUrl.size - RELAY_IDENTITY_CAP
        if (overflow > 0) {
            relayIdentitiesByUrl.entries
                .sortedBy { it.value.fetchedAt }
                .take(overflow)
                .forEach { relayIdentitiesByUrl.remove(it.key, it.value) }
        }
        _relayIdentitySignal.value = System.nanoTime()
        return true
    }

    // ─── Combined relay health (monitor + device identity) ──────────────

    /**
     * Look up health info for a relay URL, trying both raw and normalized forms.
     * Handles the case where configured relay URLs (from kind-10002) aren't
     * normalized but health data keys are.
     */
    fun getRelayHealth(url: String): RelayHealthInfo? {
        val normalized = normalizeRelayEndpoint(url) ?: return null
        val monitor = relayMonitorsByUrl[normalized]
        val identity = relayIdentitiesByUrl[normalized]
        if (monitor == null && identity == null) return null
        return RelayHealthInfo(
            relayUrl = normalized,
            monitor = monitor,
            identity = identity,
        )
    }

    fun relayHealthFlow(): Flow<Map<String, RelayHealthInfo>> =
        combine(_relayMonitorSignal, _relayIdentitySignal) { _, _ ->
            val result = mutableMapOf<String, RelayHealthInfo>()
            for ((url, monitor) in relayMonitorsByUrl) {
                result[url] = RelayHealthInfo(url, monitor, relayIdentitiesByUrl[url])
            }
            for ((url, identity) in relayIdentitiesByUrl) {
                val existing = result[url]
                if (existing != null) {
                    if (existing.identity == null) result[url] = existing.copy(identity = identity)
                } else {
                    result[url] = RelayHealthInfo(url, identity = identity)
                }
            }
            result.toMap()
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    // ─── A.5.1 T5b: Relay set query APIs ───────────────────────────────────

    fun getAllRelaySets(ownerPubkey: String): List<RelaySet> =
        relaySetsByCoordinate.values.filter { it.ownerPubkey == ownerPubkey && it.members.isNotEmpty() }

    fun getSetMembers(ownerPubkey: String, dTag: String): List<String> =
        relaySetsByCoordinate["$ownerPubkey:$dTag"]?.members ?: emptyList()

    fun getRelaySet(ownerPubkey: String, dTag: String): RelaySet? =
        relaySetsByCoordinate["$ownerPubkey:$dTag"]

    fun getAllSetsFlow(ownerPubkey: String): Flow<List<RelaySet>> =
        _relaySetSignal
            .map { getAllRelaySets(ownerPubkey) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun getSetMembersFlow(ownerPubkey: String, dTag: String): Flow<List<String>> =
        _relaySetSignal
            .map { getSetMembers(ownerPubkey, dTag) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    // ─── A.5.1 T5b: Relay set CRUD mutations ──────────────────────────────

    fun upsertRelaySet(set: RelaySet) {
        val coordKey = "${set.ownerPubkey}:${set.dTag}"
        deletedRelaySetTombstones.remove(coordKey)
        val existing = relaySetsByCoordinate[coordKey]
        if (existing != set) {
            relaySetsByCoordinate[coordKey] = set
            _relaySetSignal.value = System.nanoTime()
        }
    }

    fun deleteRelaySet(ownerPubkey: String, dTag: String, deletedAtCreatedAt: Long) {
        val coordKey = "$ownerPubkey:$dTag"
        deletedRelaySetTombstones[coordKey] = deletedAtCreatedAt
        if (relaySetsByCoordinate.remove(coordKey) != null) {
            _relaySetSignal.value = System.nanoTime()
        }
    }

    fun addRelayToSet(ownerPubkey: String, dTag: String, url: String) {
        val coordKey = "$ownerPubkey:$dTag"
        val existing = relaySetsByCoordinate[coordKey] ?: return
        if (url in existing.members) return
        relaySetsByCoordinate[coordKey] = existing.copy(members = existing.members + url)
        _relaySetSignal.value = System.nanoTime()
    }

    fun removeRelayFromSet(ownerPubkey: String, dTag: String, url: String) {
        val coordKey = "$ownerPubkey:$dTag"
        val existing = relaySetsByCoordinate[coordKey] ?: return
        val newMembers = existing.members.filter { it != url }
        if (newMembers.size == existing.members.size) return
        relaySetsByCoordinate[coordKey] = existing.copy(members = newMembers)
        _relaySetSignal.value = System.nanoTime()
    }

    // ─── A.5.1 T5b: Optimistic relay config mutations ─────────────────────

    fun addReadWriteRelay(pubkey: String, config: RelayConfig) {
        val existing = readWriteRelayConfigsByPubkey[pubkey] ?: emptyList()
        if (existing.any { it.url == config.url }) return
        readWriteRelayConfigsByPubkey[pubkey] = existing + config
        _relayConfigSignal.value = System.nanoTime()
    }

    fun removeReadWriteRelay(pubkey: String, url: String) {
        val existing = readWriteRelayConfigsByPubkey[pubkey] ?: return
        val filtered = existing.filter { it.url != url }
        if (filtered.size == existing.size) return
        readWriteRelayConfigsByPubkey[pubkey] = filtered
        _relayConfigSignal.value = System.nanoTime()
    }

    fun updateRelayMarker(pubkey: String, url: String, newMarker: String?) {
        val existing = readWriteRelayConfigsByPubkey[pubkey] ?: return
        val updated = existing.map { if (it.url == url) it.copy(marker = newMarker) else it }
        if (updated == existing) return
        readWriteRelayConfigsByPubkey[pubkey] = updated
        _relayConfigSignal.value = System.nanoTime()
    }

    fun addBlockedRelay(pubkey: String, url: String) {
        val existing = blockedRelaysByPubkey[pubkey] ?: emptyList()
        if (url in existing) return
        blockedRelaysByPubkey[pubkey] = existing + url
        _relayConfigSignal.value = System.nanoTime()
    }

    fun removeBlockedRelay(pubkey: String, url: String) {
        val existing = blockedRelaysByPubkey[pubkey] ?: return
        val filtered = existing.filter { it != url }
        if (filtered.size == existing.size) return
        blockedRelaysByPubkey[pubkey] = filtered
        _relayConfigSignal.value = System.nanoTime()
    }

    fun addSearchRelay(pubkey: String, url: String) {
        val existing = searchRelaysByPubkey[pubkey] ?: emptyList()
        if (url in existing) return
        searchRelaysByPubkey[pubkey] = existing + url
        _relayConfigSignal.value = System.nanoTime()
    }

    fun removeSearchRelay(pubkey: String, url: String) {
        val existing = searchRelaysByPubkey[pubkey] ?: return
        val filtered = existing.filter { it != url }
        if (filtered.size == existing.size) return
        searchRelaysByPubkey[pubkey] = filtered
        _relayConfigSignal.value = System.nanoTime()
    }

    fun addFavoriteRelay(pubkey: String, entry: FavoriteEntry) {
        val existing = favoritesByPubkey[pubkey] ?: emptyList()
        if (entry.url != null && existing.any { it.url == entry.url }) return
        if (entry.setRef != null && existing.any { it.setRef == entry.setRef }) return
        favoritesByPubkey[pubkey] = existing + entry
        _relayConfigSignal.value = System.nanoTime()
    }

    fun removeFavoriteRelay(pubkey: String, url: String) {
        val existing = favoritesByPubkey[pubkey] ?: return
        val filtered = existing.filter { it.url != url }
        if (filtered.size == existing.size) return
        favoritesByPubkey[pubkey] = filtered
        _relayConfigSignal.value = System.nanoTime()
    }

    fun removeFavoriteBySetRef(pubkey: String, setRef: String) {
        val existing = favoritesByPubkey[pubkey] ?: return
        val filtered = existing.filter { it.setRef != setRef }
        if (filtered.size == existing.size) return
        favoritesByPubkey[pubkey] = filtered
        _relayConfigSignal.value = System.nanoTime()
    }

    // ─── A.5.2: Notification query APIs (scan-based, no insert-time index) ──

    /**
     * Scan-based notification query. Walks idsByKind for notification-eligible
     * Notification query backed by the recipient-pubkey reverse index.
     * Iterates the per-recipient sorted set in createdAt-DESC order until
     * [limit] items are collected, applying self-exclusion from authenticated
     * zap attribution and an optional
     * followed-only filter at read time.
     *
     * @param limit Maximum rows to return. null = unlimited.
     */
    /**
     * Notifications for [recipientPubkey], grouped for display.
     *
     * Reactions, reposts (kind 6 & 16) and zaps fold by (targetNoteId, notifType)
     * into [NotificationRow.Grouped]; replies and mentions stay individual
     * [NotificationRow.Single] rows. Rows are returned newest-first by their most
     * recent contributing event.
     *
     * [limit] caps the number of VISIBLE ROWS returned (groups + singles combined),
     * NOT raw events. The recipient index is scanned DESC and bounded by
     * [NOTIF_RAW_SCAN_CAP] raw events; a group's member count / summed sats reflect
     * only events within that window. The bell/unread count stays event-based in
     * [notificationCountSince] and is unaffected by grouping.
     *
     * Filtering (self-exclusion, followed-only, NIP-25 "-" dislikes) is applied per
     * raw event BEFORE folding, so group counts are correct.
     */
    fun getNotifications(
        recipientPubkey: String,
        followedOnly: Boolean = false,
        limit: Int? = null,
    ): List<NotificationRow> {
        val entries = notifIdsByRecipient[recipientPubkey] ?: return emptyList()
        val follows = if (followedOnly) followsByPubkey[recipientPubkey] else null
        val cap = limit ?: Int.MAX_VALUE
        val singles = ArrayList<NotificationRow.Single>()
        val groups = LinkedHashMap<String, NotifGroupAcc>()
        fun slots() = singles.size + groups.size

        forEachNotificationCandidate(recipientPubkey, entries, follows) { event, effectivePubkey, authenticatedZap, reaction ->
            val notifType = deriveNotifType(event, recipientPubkey)
            when (notifType) {
                "reply", "mention", "poll_vote" -> {
                    if (slots() >= cap) return@forEachNotificationCandidate
                    singles.add(buildSingleNotification(event, notifType))
                }
                "reaction", "repost", "zap" -> {
                    val targetId = notifTargetId(event, notifType)
                    val gkey = "$notifType|$targetId"
                    var g = groups[gkey]
                    if (g == null) {
                        if (slots() >= cap) return@forEachNotificationCandidate
                        g = NotifGroupAcc(notifType, targetId)
                        groups[gkey] = g
                    }
                    val sats = authenticatedZap?.sats ?: 0L
                    g.fold(
                        effectivePubkey, effectivePubkey?.let(::cachedProfileFields).orEmpty(), event.createdAt, sats, reaction,
                        unverified = authenticatedZap?.attribution == ZapAttribution.Unverified,
                    )
                }
            }
        }

        val rows = ArrayList<NotificationRow>(slots())
        rows.addAll(singles)
        groups.values.forEach { rows.add(it.toGrouped()) }
        rows.sortByDescending { it.mostRecentAt }
        return if (limit != null && rows.size > limit) rows.subList(0, limit).toList() else rows
    }

    /** Both the inbox and its badge admit the same raw events before applying their projections. */
    private inline fun forEachNotificationCandidate(
        recipientPubkey: String,
        entries: Iterable<NotifEntry>,
        follows: Set<String>? = null,
        visit: (NostrEvent, String?, AuthenticatedZapReceipt?, ReactionContent?) -> Unit,
    ) {
        var latestPollVoteIds: Set<String>? = null
        var scanned = 0

        for (entry in entries) {
            if (scanned >= NOTIF_RAW_SCAN_CAP) break
            val event = eventsById[entry.eventId] ?: continue
            scanned++

            val authenticatedZap = if (event.kind == 9735) {
                authenticatedZapReceiptsById[event.id] ?: continue
            } else null
            val decryptedZap = authenticatedZap?.let { verifiedPrivateZapsById[event.id] }
            val effectivePubkey = if (authenticatedZap != null) {
                decryptedZap?.senderPubkey
                    ?: (authenticatedZap.attribution as? ZapAttribution.Identified)?.pubkey
            } else event.pubkey
            if (effectivePubkey != null && effectivePubkey == recipientPubkey) continue
            if (follows != null && (effectivePubkey == null || effectivePubkey !in follows)) continue

            if (event.kind == 1018) {
                val winners = latestPollVoteIds ?: latestPollVoteNotificationIds(entries).also { latestPollVoteIds = it }
                if (event.id !in winners) continue
            }

            // NIP-25 "-" dislikes are not displayable notifications (mirrors the card path).
            val reaction = if (event.kind == 7) {
                val rc = parseReactionContent(event.content.ifBlank { "+" }, event.tags)
                if (rc == ReactionContent.Standard("-")) continue
                rc
            } else null

            visit(event, effectivePubkey, authenticatedZap, reaction)
        }
    }

    /** The badge needs an existence check, or the distinct unread actors when scores are enabled. */
    internal fun unreadNotificationActors(
        owner: String, cutoff: Long, mutes: MuteList?, firstOnly: Boolean,
    ): Set<String?> {
        val entries = notifIdsByRecipient[owner] ?: return emptySet()
        // The index sorts newest first, then by ascending ID. The empty ID excludes all cutoff ties.
        val unread = entries.headSet(NotifEntry(cutoff, ""), false)
        val actors = mutableSetOf<String?>()
        forEachNotificationCandidate(owner, unread) { event, actor, _, _ ->
            val muted = when {
                mutes == null -> false
                event.kind == 7 || event.kind == 6 || event.kind == 16 || event.kind == 9735 ->
                    actor != null && isPubkeyMuted(actor, mutes)
                else -> isMuted(event, mutes, ::getNostrEvent)
            }
            if (!muted) {
                actors.add(actor)
                if (firstOnly) return actors
            }
        }
        return actors
    }

    internal fun unreadNotificationActorsFlow(owner: String, cutoff: Flow<Long>, firstOnly: Boolean) =
        combine(notificationSignalFor(owner), ownMuteListFlow(), cutoff) { _, mutes, since ->
            unreadNotificationActors(owner, since, mutes, firstOnly)
        }

    /**
     * Count notifications for [recipientPubkey] with createdAt > [since].
     * Walks the sorted set and breaks early when entries drop below [since].
     */
    fun notificationCountSince(recipientPubkey: String, since: Long): Int {
        val entries = notifIdsByRecipient[recipientPubkey] ?: return 0
        var count = 0
        val latestPollVoteIds = latestPollVoteNotificationIds(entries)
        for (entry in entries) {
            if (entry.createdAt <= since) break  // sorted DESC — done
            val event = eventsById[entry.eventId] ?: continue
            if (event.kind == 9735) {
                val authenticated = authenticatedZapReceiptsById[event.id] ?: continue
                val decrypted = verifiedPrivateZapsById[event.id]
                val effectiveSender = decrypted?.senderPubkey
                    ?: (authenticated.attribution as? ZapAttribution.Identified)?.pubkey
                if (effectiveSender != null && effectiveSender == recipientPubkey) continue
            } else {
                if (event.pubkey == recipientPubkey) continue
            }
            if (event.kind == 1018) {
                if (event.id !in latestPollVoteIds) continue
            }
            count++
        }
        return count
    }

    /**
     * Reactive notification flow driven by per-recipient signal.
     * Also listens to profile changes so actor avatars/names fetched after the
     * row was built repaint without waiting for another notification event.
     */
    fun notificationsFlow(
        recipientPubkey: String,
        followedOnly: Boolean = false,
        limit: Int? = null,
        includeProfileChanges: Boolean = true,
    ): Flow<List<NotificationRow>> {
        // Badge consumers need activity/mute changes, not every hydrated avatar.
        val changes = if (includeProfileChanges) {
            combine(notificationSignalFor(recipientPubkey), _profileSignal) { activity, profile ->
                activity to profile
            }
        } else notificationSignalFor(recipientPubkey)
        return changes.map { getNotifications(recipientPubkey, followedOnly, limit) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    /** Defensive bound on raw events scanned per notification query (see getNotifications). */
    private val NOTIF_RAW_SCAN_CAP = 1500

    /** Same deterministic latest-wins rule as poll tally: createdAt, then event id. */
    private fun latestPollVoteNotificationIds(entries: Iterable<NotifEntry>): Set<String> {
        val latestByVoterAndPoll = HashMap<String, NostrEvent>()
        var scanned = 0
        for (entry in entries) {
            if (scanned++ >= NOTIF_RAW_SCAN_CAP) break
            val event = eventsById[entry.eventId]?.takeIf { it.kind == 1018 } ?: continue
            val pollId = pollIdForResponse(event) ?: continue
            val key = "$pollId|${event.pubkey}"
            val previous = latestByVoterAndPoll[key]
            if (previous == null || event.createdAt > previous.createdAt ||
                (event.createdAt == previous.createdAt && event.id > previous.id)
            ) {
                latestByVoterAndPoll[key] = event
            }
        }
        return latestByVoterAndPoll.values.mapTo(HashSet()) { it.id }
    }

    /** Target note id a grouped notification folds under (mirrors the old per-type logic). */
    private fun notifTargetId(event: NostrEvent, notifType: String): String? = when (notifType) {
        "reaction" -> event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
        "repost" -> event.rootId
        "zap" -> event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1) ?: event.rootId
        else -> null
    }

    /** Build a [NotificationRow.Single] for a reply/mention (kind-1/1111). */
    private fun buildSingleNotification(event: NostrEvent, notifType: String): NotificationRow.Single {
        val fields = cachedProfileFields(event.pubkey)
        val pollId = pollIdForResponse(event).takeIf { notifType == "poll_vote" }
        return NotificationRow.Single(
            id = event.id,
            notifType = notifType,
            actorPubkey = event.pubkey,
            actorName = fields["name"],
            actorDisplayName = fields["display_name"],
            actorPicture = fields["picture"],
            targetNoteId = pollId ?: event.id,
            createdAt = event.createdAt,
        )
    }

    /**
     * Accumulator that folds many contributing events into one
     * [NotificationRow.Grouped]. Named actors dedup by pubkey (per-actor sats
     * summed, most-recent timestamp kept); anonymous zaps collapse into a single
     * count/sats aggregate; the dominant reaction is the modal emoji.
     */
    private class NotifGroupAcc(
        private val notifType: String,
        private val targetNoteId: String?,
    ) {
        private val actorsByPubkey = LinkedHashMap<String, NotificationActor>()
        private val reactionCounts = HashMap<ReactionContent, Int>()
        private var anonymousCount = 0
        private var anonymousSats = 0L
        private var anonymousMostRecentAt = 0L
        private var unverifiedCount = 0
        private var unverifiedSats = 0L
        private var unverifiedMostRecentAt = 0L
        private var sumSats = 0L
        private var mostRecentAt = 0L

        fun fold(
            actorPubkey: String?,
            fields: Map<String, String?>,
            createdAt: Long,
            sats: Long,
            reaction: ReactionContent?,
            unverified: Boolean,
        ) {
            if (createdAt > mostRecentAt) mostRecentAt = createdAt
            sumSats += sats
            if (reaction != null) reactionCounts[reaction] = (reactionCounts[reaction] ?: 0) + 1
            if (actorPubkey == null) {
                if (unverified) {
                    unverifiedCount++
                    unverifiedSats += sats
                    unverifiedMostRecentAt = maxOf(unverifiedMostRecentAt, createdAt)
                } else {
                    anonymousCount++
                    anonymousSats += sats
                    anonymousMostRecentAt = maxOf(anonymousMostRecentAt, createdAt)
                }
                return
            }
            val prev = actorsByPubkey[actorPubkey]
            actorsByPubkey[actorPubkey] = NotificationActor(
                pubkey = actorPubkey,
                name = fields["name"] ?: prev?.name,
                displayName = fields["display_name"] ?: prev?.displayName,
                picture = fields["picture"] ?: prev?.picture,
                sats = (prev?.sats ?: 0L) + sats,
                reaction = reaction ?: prev?.reaction,
                createdAt = maxOf(prev?.createdAt ?: 0L, createdAt),
            )
        }

        fun toGrouped(): NotificationRow.Grouped {
            val actors = actorsByPubkey.values.sortedByDescending { it.createdAt }
            return NotificationRow.Grouped(
                notifType = notifType,
                targetNoteId = targetNoteId,
                actors = actors,
                people = actors.size + anonymousCount + unverifiedCount,
                sumSats = sumSats,
                dominantReaction = reactionCounts.maxByOrNull { it.value }?.key,
                anonymousCount = anonymousCount,
                anonymousSats = anonymousSats,
                anonymousMostRecentAt = anonymousMostRecentAt,
                unverifiedCount = unverifiedCount,
                unverifiedSats = unverifiedSats,
                unverifiedMostRecentAt = unverifiedMostRecentAt,
                mostRecentAt = mostRecentAt,
            )
        }
    }

    /**
     * Derive notification type from event kind and threading info.
     * Kind 1 disambiguates: if replyToId/rootId → recipient's event, it's "reply"; else "mention".
     */
    private fun deriveNotifType(event: NostrEvent, recipientPubkey: String): String = when (event.kind) {
        7 -> "reaction"
        1018 -> "poll_vote"
        6, 16 -> "repost"
        9735 -> "zap"
        1, 1111 -> {
            // kind-1111 (NIP-22 comment) threads via lowercase e (parseNip22Threading
            // → replyToId); a reply to the recipient's note/comment/article is a reply.
            val isReply = event.replyToId?.let { eventsById[it]?.pubkey == recipientPubkey } == true
                || event.rootId?.let { eventsById[it]?.pubkey == recipientPubkey } == true
            if (isReply) "reply" else "mention"
        }
        else -> "mention"
    }

    /** Newest authored poll IDs used by the notification relay #e filter. */
    fun authoredPollIds(pubkey: String, limit: Int = 200): List<String> =
        idsByKind[1068].orEmpty()
            .asSequence()
            .mapNotNull(eventsById::get)
            .filter { it.pubkey == pubkey }
            .sortedWith(compareByDescending<NostrEvent> { it.createdAt }.thenByDescending { it.id })
            .take(limit.coerceAtLeast(0))
            .map { it.id }
            .toList()

    // ─── FeedRow conversion ─────────────────────────────────────────────────

    private fun toFeedRow(event: NostrEvent): FeedRow {
        // Per-author + per-event cache keys. A profile update for author X
        // bumps profileUpdatedAt[X] but leaves other authors' timestamps
        // unchanged — rows for those authors stay cached. A stat update for
        // event Y bumps statsUpdatedAt[Y] but leaves other rows alone.
        // kind-16 (NIP-18 generic repost) keys stats off the reposted event too,
        // not just kind-6 — so a reposted article's counts/cache-invalidation track
        // the original, matching EventModel.engagementId.
        val statsId = if (event.kind == 6 || event.kind == 16) event.rootId ?: event.id else event.id
        val authorProfileTs = profileUpdatedAt[event.pubkey] ?: 0L
        val statsTs = statsUpdatedAt[statsId] ?: 0L

        val cached = feedRowCache[event.id]
        if (cached != null
            && cached.authorProfileTs == authorProfileTs
            && cached.statsTs == statsTs
        ) {
            feedRowAccessedAt[event.id] = System.nanoTime()
            return cached.row
        }

        val fields = cachedProfileFields(event.pubkey)
        val zap = zapStats(statsId)

        val projectedRootId = event.rootId ?: if (event.kind == 1111) {
            event.tags.firstOrNull { tag ->
                tag.size >= 2 && tag[0] == "A"
            }?.get(1)?.let(articleIdByCoord::get)
        } else {
            null
        }

        val row = FeedRow(
            id = event.id,
            pubkey = event.pubkey,
            kind = event.kind,
            content = event.content,
            createdAt = event.createdAt,
            tags = tagsToJson(event.tags),
            relayUrl = event.relayUrl,
            replyToId = event.replyToId,
            rootId = projectedRootId,
            hasContentWarning = event.hasContentWarning,
            contentWarningReason = event.contentWarningReason,
            zapTotalSats = zap.totalSats,
            authorName = fields["name"],
            authorDisplayName = fields["display_name"],
            authorPicture = fields["picture"],
            authorNip05 = fields["nip05"],
            reactionCount = reactionCount(statsId),
            replyCount = replyCount(statsId),
            repostCount = repostCount(statsId),
            zapCount = zap.count,
            relaysSeen = boundedSeenRelayHints(
                seenRelays = listOf(event.relayUrl) + event.relaysSeen,
            ),
        )

        feedRowCache[event.id] = CachedFeedRow(row, authorProfileTs, statsTs)
        feedRowAccessedAt[event.id] = System.nanoTime()
        // Gated: CHM .size per row conversion adds up during feed scans —
        // check every 64th put. Worst-case overshoot past FEED_ROW_CACHE_CAP
        // between checks is 64 entries.
        if (feedRowPutsSinceTrimCheck.incrementAndGet() >= 64) {
            feedRowPutsSinceTrimCheck.set(0)
            trimFeedRowCacheIfNeeded()
        }
        return row
    }

    private fun trimFeedRowCacheIfNeeded() {
        if (feedRowCache.size <= FEED_ROW_CACHE_CAP) return
        // Snapshot accessed-at values before sorting — feedRowAccessedAt is concurrently
        // mutated by the touch path. Without snapshot, TimSort throws IllegalArgumentException.
        val accessSnapshot = HashMap<String, Long>(feedRowAccessedAt.size)
        for ((k, v) in feedRowAccessedAt) accessSnapshot[k] = v
        val candidates = accessSnapshot.entries.sortedBy { it.value }
        var removed = 0
        for (entry in candidates) {
            if (feedRowCache.size <= FEED_ROW_CACHE_CAP * 4 / 5) break
            feedRowCache.remove(entry.key)
            feedRowAccessedAt.remove(entry.key)
            removed++
        }
        if (removed > 0) {
            Log.d("MES", "FeedRowCache trimmed $removed entries, remaining=${feedRowCache.size}")
        }
    }

    // ─── Metrics ────────────────────────────────────────────────────────────

    /**
     * Produce a point-in-time size snapshot. No extra locking — relies on
     * ConcurrentHashMap's weakly-consistent iteration. Safe to call from any thread.
     */
    fun snapshotSize(): MesSizeSnapshot {
        // Per-kind breakdown of eventsById
        val kindCounts = mutableMapOf<Int, Int>()
        var eventBytes = 0L
        for ((_, event) in eventsById) {
            kindCounts[event.kind] = (kindCounts[event.kind] ?: 0) + 1
            eventBytes += estimateNostrEventRetainedBytes(event)
        }

        // Profile byte estimate
        var profileBytes = 0L
        for ((_, event) in profilesByPubkey) {
            profileBytes += event.content.length + 320L
        }

        // Actor index totals
        var reactedTotal = 0
        for ((_, set) in reactedTargetsByActor) reactedTotal += set.size
        var repostedTotal = 0
        for ((_, set) in repostedTargetsByActor) repostedTotal += set.size
        var zappedTotal = 0
        for ((_, set) in zappedTargetsByActor) zappedTotal += set.size

        return MesSizeSnapshot(
            eventCount = eventsById.size,
            eventBytes = eventBytes,
            eventsByKind = kindCounts.toMap(),
            profileCount = profilesByPubkey.size,
            profileBytes = profileBytes,
            followsEntries = followsByPubkey.size,
            followerCountEntries = followerCountCache.size,
            replyIndexEntries = idsByReplyTarget.values.sumOf { it.size },
            repostCountEntries = repostCounts.size,
            reactionCountEntries = reactionsByTarget.size,
            zapStatsEntries = zapDetailsByTarget.size,
            statsUpdatedAtEntries = statsUpdatedAt.size,
            reactedActors = reactedTargetsByActor.size,
            reactedTargetsTotal = reactedTotal,
            repostedActors = repostedTargetsByActor.size,
            repostedTargetsTotal = repostedTotal,
            zappedActors = zappedTargetsByActor.size,
            zappedTargetsTotal = zappedTotal,
            videoRenderModelEntries = videoRenderModelsByEventId.size,
            imetaImageDimEntries = imetaImageDimsByEventId.size,
            eventModelEntries = eventModelsByEventId.size,
            feedRowCacheEntries = feedRowCache.size,
            relayListEntries = relayListsByPubkey.size,
            relayMonitorEntries = relayMonitorsByUrl.size,
            relayIdentityEntries = relayIdentitiesByUrl.size,
            relaySetEntries = relaySetsByCoordinate.size,
            pendingRelayEntries = pendingRelays.size,
            profileAnchoredRefEntries = profileAnchoredIds.size,
        )
    }

    /** Snapshot + reset interval work; anchors come from the latest complete pass. */
    fun snapshotEvictionMetrics(): MesEvictionSnapshot {
        val anchors = lastEvictionAnchors
        val byKind = evictionByKind.entries
            .mapNotNull { (kind, count) ->
                count.getAndSet(0).takeIf { it > 0 }?.let { kind to it }
            }
            .toMap()
        val rejectedByKind = evictionAdmissionRejectedByKind.entries
            .mapNotNull { (kind, count) ->
                count.getAndSet(0).takeIf { it > 0 }?.let { kind to it }
            }
            .toMap()
        return MesEvictionSnapshot(
            passes = evictionPasses.getAndSet(0),
            evicted = evictionEvicted.getAndSet(0),
            tier1 = evictionTier1.getAndSet(0),
            requested = evictionRequested.getAndSet(0),
            tier2 = evictionTier2.getAndSet(0),
            tier3 = evictionTier3.getAndSet(0),
            admissionReplaced = evictionAdmissionReplaced.getAndSet(0),
            admissionRejected = evictionAdmissionRejected.getAndSet(0),
            evictedByKind = byKind,
            admissionRejectedByKind = rejectedByKind,
            anchoredOwn = anchors.own,
            anchoredMentioned = anchors.mentioned,
            anchoredViewed = anchors.viewed,
            anchoredProfileRefs = anchors.profileRefs,
            liveTimelineRefs = anchors.liveTimelineRefs,
        )
    }

    // ─── Snapshot persistence ───────────────────────────────────────────────

    /** Snapshot/test view of the bounded, signed owner history; no remote payloads. */
    internal fun ownDeletionHistorySnapshot(owner: String?): List<NostrEvent> = synchronized(ownDeletionHistory) {
        ownDeletionHistory.values.filter { it.pubkey == owner }
    }

    private fun snapshotEventSelection(
        own: String? = ownPubkey,
        events: List<NostrEvent> = eventsById.values + ownDeletionHistorySnapshot(own),
    ): SnapshotEventSelection {
        val followed = own?.let { followsByPubkey[it] }.orEmpty()
        return selectSnapshotEventsForPersistence(
            events = events,
            ownPubkey = own,
            followedPubkeys = followed,
            lastTouchedAt = lastTouchedAt,
        )
    }

    private fun snapshotFollowsSelection(): SnapshotFollowsSelection {
        trimFollowsAccessIndex(forceStalePrune = true)
        val own = ownPubkey
        val followed = own?.let { followsByPubkey[it] }.orEmpty()
        return selectSnapshotFollowsForPersistence(
            followsByPubkey = followsByPubkey.toMap(),
            followsCreatedAt = followsCreatedAt.toMap(),
            followsAccessedAt = followsAccessedAt.toMap(),
            ownPubkey = own,
            followedPubkeys = followed,
        )
    }

    private fun recordFollowsAccess(pubkey: String, accessedAt: Long) {
        followsAccessedAt[pubkey] = accessedAt
        if (followsAccessedAt.size > FOLLOWS_ACCESS_INDEX_CAP) {
            trimFollowsAccessIndex(forceStalePrune = false)
        }
    }

    private fun trimFollowsAccessIndex(forceStalePrune: Boolean) {
        if (!forceStalePrune && followsAccessedAt.size <= FOLLOWS_ACCESS_INDEX_CAP) return
        val accessSnapshot = followsAccessedAt.toMap()
        val toPrune = selectFollowsAccessKeysToPrune(
            accessTimes = accessSnapshot,
            livePubkeys = followsByPubkey.keys.toSet(),
            ownPubkey = ownPubkey,
        )
        for (pubkey in toPrune) {
            accessSnapshot[pubkey]?.let { captured ->
                followsAccessedAt.remove(pubkey, captured)
            }
        }
    }

    /** V2 TSV writer — TEST-ONLY. Production writes V3 binary exclusively
     *  (saveSnapshotBinary); this remains so the V2→V3 migration round-trip
     *  tests can exercise restoreSnapshotFrom. Delete together with the V2
     *  reader once migration support is dropped. */
    @androidx.annotation.VisibleForTesting
    suspend fun saveSnapshotTo(writer: BufferedWriter) {
        writer.write(SNAPSHOT_VERSION)
        writer.newLine()
        // Write follows FIRST — ~1KB, parsed in <30ms on restore.
        // FeedVM's 10s cold-start timeout needs follows before the 25s
        // event parse completes; placing follows first eliminates the race.
        writer.write("---FOLLOWS---")
        writer.newLine()
        val followsSelection = snapshotFollowsSelection()
        for (entry in followsSelection.entries) {
            writer.write(
                "follows|${entry.pubkey}|${entry.createdAt}|" +
                    entry.followedPubkeys.joinToString(","),
            )
            writer.newLine()
        }
        // Events section — explicit marker so reader can switch from follows.
        // Old snapshots (pre-marker) start events implicitly at section 0.
        writer.write("---EVENTS---")
        writer.newLine()
        val eventSelection = snapshotEventSelection()
        for (event in eventSelection.nonContentEvents) {
            writer.write(serializeEvent(event))
            writer.newLine()
        }
        for (event in eventSelection.contentEvents) {
            writer.write(serializeEvent(event))
            writer.newLine()
        }
        // Write aggregates section
        writer.write("---AGGREGATES---")
        writer.newLine()
        for ((id, count) in repostCounts) {
            writer.write("repost|$id|$count")
            writer.newLine()
        }
        // reactionCounts no longer written — reactionsByTarget is the source of truth (H10)
        // Legacy scalar zap rows are no longer written; retained receipts are
        // the only state capable of rebuilding authenticated totals.
        // Write relay health section
        writer.write("---RELAY_HEALTH---")
        writer.newLine()
        for ((url, m) in relayMonitorsByUrl) {
            writer.write("monitor|$url|${m.rttOpen ?: ""}|${m.rttRead ?: ""}|${m.rttWrite ?: ""}|${m.monitorPubkey}|${m.createdAt}|${m.network ?: ""}|${m.geohash ?: ""}|${m.iconUrl ?: ""}|${m.supportedNips.joinToString(",")}")
            writer.newLine()
        }
    }

    private fun snapshotFollowsOutcome(): SnapshotFollowsOutcome {
        val follows = ownPubkey?.let(followsByPubkey::get)
        return when {
            follows == null -> SnapshotFollowsOutcome.MISSING
            follows.isEmpty() -> SnapshotFollowsOutcome.EMPTY
            else -> SnapshotFollowsOutcome.NONEMPTY
        }
    }

    /** Unsupported or empty legacy input is a rejected outcome, not a caller exception. */
    internal suspend fun restoreSnapshotFrom(
        reader: BufferedReader,
        onFollowsRestored: (SnapshotFollowsOutcome) -> Unit = {},
    ): Boolean {
        var section = 0  // 0=events, 1=aggregates, 2=relay_health, 3=follows
        var versionChecked = false
        var followsFiredEarly = false
        var followsSectionSeen = false
        var followsReported = false
        var lineCount = 0

        reader.useLines { lines ->
            for (line in lines) {
                // Yield every 500 events so dispatcher can service other work.
                // Critical when restore runs in parallel with relay subscribe.
                if (++lineCount % 500 == 0) {
                    kotlinx.coroutines.yield()
                }
                if (!versionChecked) {
                    versionChecked = true
                    if (line != SNAPSHOT_VERSION) {
                        onFollowsRestored(SnapshotFollowsOutcome.UNAVAILABLE)
                        return false
                    }
                    continue
                }
                if (line == "---EVENTS---") {
                    if (followsSectionSeen && !followsReported) {
                        onFollowsRestored(snapshotFollowsOutcome())
                        followsReported = true
                    }
                    // Follows section complete (new-format snapshots write follows first).
                    // Fire signal immediately so FeedVM cold-start resolves before
                    // the 25s event parse. All 7 consumers are safe with early-fire.
                    if (followsByPubkey.isNotEmpty() && !followsFiredEarly) {
                        _followsSignal.value = System.nanoTime()
                        followsFiredEarly = true
                    }
                    section = 0; continue
                }
                if (line == "---AGGREGATES---") { section = 1; continue }
                if (line == "---RELAY_HEALTH---") { section = 2; continue }
                if (line == "---FOLLOWS---") { section = 3; followsSectionSeen = true; continue }
                when (section) {
                    0 -> { val event = deserializeEvent(line) ?: continue; insertFromSnapshot(event) }
                    1 -> restoreAggregate(line)
                    2 -> restoreRelayHealth(line)
                    3 -> restoreFollows(line)
                }
            }
        }

        if (!versionChecked) {
            onFollowsRestored(SnapshotFollowsOutcome.UNAVAILABLE)
            return false
        }
        // Legacy text layouts may put follows last, or contain no follows.
        if (!followsReported) onFollowsRestored(snapshotFollowsOutcome())

        // Rebuild reaction set from raw kind-7 events (same as binary path)
        reindexReactionsFromEvents()
        rebuildActionEventIndexesFromEvents()
        rebuildNotificationIndex()
        // Legacy text snapshots cannot safely authenticate scalar zap totals;
        // rebuild all visible zap state from retained receipts instead.
        repairZapDetailsFromReceipts()

        // Bump all signals once (follows signal fires again — idempotent,
        // consumers use distinctUntilChanged or one-shot .first())
        val now = System.nanoTime()
        feedPolicyChanges.incrementAndGet()
        _feedSignal.value = now
        _profileSignal.value = now
        _statsSignal.value = now
        _followsSignal.value = now
        _relayMonitorSignal.value = now
        // Own NIP-51 config (favorites kind-10012, relay sets kind-30002) is
        // materialized into favoritesByPubkey/relaySetsByCoordinate during the
        // parse loop via the snapshotDirtySink, but the sink is never flushed —
        // bump these two here so the slide-up's Eagerly flows re-read on restore.
        _relayConfigSignal.value = now
        _relaySetSignal.value = now
        _snapshotRestoredSignal.value = now
        _statsInvalidations.tryEmit(StatsInvalidation.Broadcast)

        // Evict old content events from snapshot (may contain stale data)
        evictOldContentEvents()
        rebuildContentAdmissionIndex()

        Log.d("MES", "Snapshot restore complete (EventModel parsing deferred to first read)")
        return true
    }

    // Sink for handler self-bumps during snapshot restore. The bumps are
    // discarded — restoreSnapshotFrom fires every signal once at end, so
    // per-event bumps inside the 21s parse loop only waste CPU and cause
    // mid-restore Compose recomposes.
    private val snapshotDirtySink = InsertDirty()

    // ─── Binary snapshot V3 ─────────────────────────────────────────────────
    //
    // Replaces the V2 TSV format whose 10-15s parse cost is dominated by
    // String.split + escape decoding. The binary format:
    //   - Length-prefixed UTF-8 strings (no escape decoding)
    //   - Fixed-width primitives (long, int, byte) via DataOutput*
    //   - Section-offset header for future lazy section loading
    //
    // Header layout (32 bytes, big-endian):
    //   [0..3]   magic "USNS"
    //   [4..7]   version (= 3)
    //   [8..11]  followsOffset
    //   [12..15] eventsOffset
    //   [16..19] aggregatesOffset
    //   [20..23] relayHealthOffset
    //   [24..27] eventsCount (sanity / progress)
    //   [28..31] reserved (= 0)
    //
    // V14: immediately after the 32-byte header, a length-prefixed owner pubkey
    // string (writeStr) precedes the FOLLOWS section. NOTE: the four section
    // offsets above are NOT adjusted for this owner prefix — they remain the
    // pre-V14 values and are purely informational (restore reads sequentially).
    // TODO: any future lazy-seek implementer must account for the owner prefix
    // length when seeking to followsOffset/eventsOffset/etc.
    //
    // V2 TSV files are still readable — SnapshotScheduler peeks the first
    // 4 bytes and dispatches: "USNS" → binary, anything else → V2 reader.

    internal suspend fun saveSnapshotBinary(
        stream: FileOutputStream,
        snapshotVersion: Int = SNAPSHOT_BINARY_VERSION,
    ): SnapshotSectionSizes {
        require(snapshotVersion in 16..SNAPSHOT_BINARY_VERSION) {
            "Binary writer supports V16..V$SNAPSHOT_BINARY_VERSION, got V$snapshotVersion"
        }
        // Serialize once directly to the temporary file. Only the header is
        // patched afterwards; no section-sized byte arrays or second encoding pass.
        val writer = SnapshotOutput(stream, currentCoroutineContext())
        val out = writer.data

        // Capture pending intent BEFORE event selection. commitAcceptedMutePublish
        // stores its event before clearing the journal, so a concurrent writer sees
        // either the pending intent, the accepted event, or both — never neither.
        val pendingMuteSnapshot = synchronized(muteStateLock) {
            val owner = ownPubkey
            owner?.let(pendingMutePublishesByPubkey::get)?.let(::listOf).orEmpty()
        }

        // An own deletion changes fields in three wire sections. Copy them together
        // so a restart sees the same removal in the icon, raw events and boost count.
        // Sorting, encoding and file I/O happen after releasing the history monitor.
        val owner: String?
        val events: List<NostrEvent>
        val engagedTargets: List<Set<String>>
        val reposts: Map<String, Int>
        val repostContribs: Map<String, Set<String>>
        synchronized(ownDeletionHistory) {
            owner = ownPubkey
            events = eventsById.values + ownDeletionHistorySnapshot(owner)
            engagedTargets = listOf(reactedTargetsByActor, repostedTargetsByActor, zappedTargetsByActor)
                .map { index -> owner?.let(index::get)?.toSet().orEmpty() }
            reposts = repostCounts.toMap()
            repostContribs = repostPubkeysByTarget.mapValues { it.value.toSet() }
        }

        out.write(ByteArray(SNAPSHOT_HEADER_SIZE))
        // V14 owner prefix is deliberately excluded from the historical offsets.
        out.writeStr(owner ?: "")
        val headerBytes = out.size()

        val followsSelection = snapshotFollowsSelection()
        val followsBytes = writer.section { d ->
            d.writeInt(followsSelection.entries.size)
            for (entry in followsSelection.entries) {
                d.writeStr(entry.pubkey)
                d.writeLong(entry.createdAt)
                d.writeInt(entry.followedPubkeys.size)
                for (f in entry.followedPubkeys) d.writeStr(f)
            }

            // V5: Own-user engaged sets — written here (FOLLOWS section) so they
            // restore before the 17K-event parse, giving instant icon state.
            for (snapshot in engagedTargets) {
                val capped = if (snapshot.size <= PERSISTED_ENGAGED_CAP) snapshot.size else PERSISTED_ENGAGED_CAP
                d.writeInt(capped)
                var written = 0
                for (id in snapshot) { if (++written > PERSISTED_ENGAGED_CAP) break; d.writeStr(id) }
            }

            // V17: one raw kind-3 for the signed-in account. Other users remain
            // derived-only; legacy V16 snapshots end this section above.
            if (snapshotVersion >= 17) {
                val retained = getOwnContactListEvent()
                    ?.takeIf { it.kind == 3 && it.pubkey == owner }
                d.writeBoolean(retained != null)
                if (retained != null) d.writeEventBinary(retained)
            }
        }

        // Keep all own/followed control-plane rows plus the hottest remaining
        // rows, and a separate newest-content warm cache. Relay subscriptions
        // backfill everything beyond these persistence-only bounds.
        val eventSelection = snapshotEventSelection(owner, events)
        val totalEvents =
            eventSelection.nonContentEvents.size + eventSelection.contentEvents.size
        val selectedContentEventIds = eventSelection.contentEvents
            .mapTo(HashSet(eventSelection.contentEvents.size)) { it.id }

        val eventsBytes = writer.section { d ->
            d.writeInt(totalEvents)
            for (event in eventSelection.nonContentEvents) d.writeEventBinary(event)
            for (event in eventSelection.contentEvents) d.writeEventBinary(event)
        }

        val aggregatesBytes = writer.section { d ->
            // Snapshot each ConcurrentHashMap to an immutable copy BEFORE
            // writing the pre-count and iterating. CHM's iteration is
            // weakly-consistent with respect to .size: under concurrent
            // inserts (which happen continuously while events arrive from
            // relays during a save), the iterator can produce a different
            // number of entries than the size we just recorded. The reader
            // then reads garbage when it consumes the next field — observed
            // in production as 'Invalid string length: 1631139890'.
            // Legacy reply-count field: keep the zero marker for V3-V17 wire
            // compatibility. Counts are rebuilt from unique retained reply IDs.
            d.writeInt(0)
            d.writeInt(reposts.size)
            for ((id, count) in reposts) { d.writeStr(id); d.writeInt(count) }
            // reactionCounts: write 0 entries (legacy field, reactionsByTarget is source of truth)
            d.writeInt(0)
            // Legacy scalar zap aggregates carry no receipt ids and cannot be
            // authenticated after restore. Keep the wire slot, write no entries.
            d.writeInt(0)

            // V6: Engagement contributor indexes
            d.writeInt(repostContribs.size)
            for ((id, pks) in repostContribs) {
                d.writeStr(id); d.writeInt(pks.size)
                for (pk in pks) d.writeStr(pk)
            }
            val reactionContribs = reactionsByTarget.mapValues { it.value.toSet() }
            d.writeInt(reactionContribs.size)
            for ((id, infos) in reactionContribs) {
                d.writeStr(id); d.writeInt(infos.size)
                for (info in infos) {
                    d.writeStr(info.pubkey)
                    when (val c = info.content) {
                        is ReactionContent.Standard -> {
                            d.writeByte(0)
                            d.writeStr(c.emoji)
                        }
                        is ReactionContent.Custom -> {
                            d.writeByte(1)
                            d.writeStr(c.shortcode)
                            d.writeStr(c.url)
                        }
                    }
                }
            }
            // Receipt-backed rows are derived from retained, authenticated 9735
            // events on restore. Persist only local optimistic placeholders; an
            // attribution without its receipt can never be revalidated safely.
            val zapContribs = zapDetailsByTarget.mapNotNull { (id, list) ->
                val optimistic = synchronized(list) { list.filter { it.eventId == null } }
                if (optimistic.isEmpty()) null else id to optimistic
            }.toMap()
            d.writeInt(zapContribs.size)
            for ((id, details) in zapContribs) {
                d.writeStr(id); d.writeInt(details.size)
                for (z in details) {
                    val identified = z.attribution as? ZapAttribution.Identified
                    d.writeStrOrNull(identified?.pubkey); d.writeLong(z.sats)
                    d.writeStrOrNull(identified?.comment); d.writeStrOrNull(z.eventId)
                }
            }

            // V7: Blossom server lists (kind 10063)
            val blossomServers = blossomServersByPubkey.toMap()
            d.writeInt(blossomServers.size)
            for ((pubkey, servers) in blossomServers) {
                d.writeStr(pubkey); d.writeInt(servers.size)
                for (url in servers) d.writeStr(url)
            }

            // V8: NIP-30 emoji sets (kind 30030)
            val emojiSets = emojiSetsByCoordinate.toMap()
            d.writeInt(emojiSets.size)
            for ((_, set) in emojiSets) {
                d.writeStr(set.authorPubkey)
                d.writeStr(set.setName)
                d.writeStrOrNull(set.title)
                d.writeInt(set.emojis.size)
                for (e in set.emojis) {
                    d.writeStr(e.shortcode)
                    d.writeStr(e.url)
                }
                d.writeLong(set.updatedAt)
            }

            // V8: NIP-30 user emoji lists (kind 10030)
            val emojiLists = userEmojiListByPubkey.toMap()
            d.writeInt(emojiLists.size)
            for ((_, list) in emojiLists) {
                d.writeStr(list.pubkey)
                d.writeInt(list.setRefs.size)
                for (ref in list.setRefs) {
                    d.writeStr(ref.authorPubkey)
                    d.writeStr(ref.setName)
                    d.writeStrOrNull(ref.hintRelay)
                }
                d.writeInt(list.inlineEmojis.size)
                for (e in list.inlineEmojis) {
                    d.writeStr(e.shortcode)
                    d.writeStr(e.url)
                }
                d.writeLong(list.updatedAt)
            }
        }

        val relayHealthBytes = writer.section { d ->
            // Keep the retired score count slot for existing snapshot readers.
            d.writeInt(0)
            // Snapshot before count + iterate to avoid concurrent modification.
            val monitors = relayMonitorsByUrl.toMap()
            d.writeInt(monitors.size)
            for ((url, m) in monitors) {
                d.writeStr(url)
                d.writeIntOrNull(m.rttOpen)
                d.writeIntOrNull(m.rttRead)
                d.writeIntOrNull(m.rttWrite)
                d.writeStr(m.monitorPubkey)
                d.writeLong(m.createdAt)
                d.writeStrOrNull(m.network)
                d.writeStrOrNull(m.geohash)
                d.writeStrOrNull(m.iconUrl)
                d.writeInt(m.supportedNips.size)
                for (n in m.supportedNips) d.writeInt(n)
            }
        }

        // ── Timelines (V12+) ────────────────────────────────────────────
        val timelinesBytes = writer.section { d ->
            val timelineEntries = timelineServiceProvider.get().snapshotData(selectedContentEventIds)
            d.writeInt(timelineEntries.size)
            for ((key, timeline) in timelineEntries) {
                d.writeStr(key)
                d.writeInt(timeline.urls.size)
                for (url in timeline.urls) d.writeStr(url)
                d.writeFilter(timeline.filter)
                d.writeInt(timeline.refs.size)
                for (ref in timeline.refs) {
                    d.writeStr(ref.id)
                    d.writeLong(ref.createdAt)
                }
                if (snapshotVersion >= 20) {
                    val coverageEntries = timeline.coverage.filterKeys { it in timeline.urls }
                    d.writeInt(coverageEntries.size)
                    for ((url, coverage) in coverageEntries) {
                        d.writeStr(url)
                        d.writeLong(coverage.head ?: -1L)
                        d.writeBoolean(coverage.pending)
                        d.writeLong(coverage.floor ?: -1L)
                        d.writeLong(coverage.until ?: -1L)
                        d.writeLong(coverage.targetHead ?: -1L)
                    }
                }
            }
        }

        val followsOffset = SNAPSHOT_HEADER_SIZE
        val eventsOffset = followsOffset + followsBytes
        val aggregatesOffset = eventsOffset + eventsBytes
        val relayHealthOffset = aggregatesOffset + aggregatesBytes
        val timelinesOffset = relayHealthOffset + relayHealthBytes

        // V15 (appended after timelines; not in the informational offset table) —
        // own outgoing private-zap anon pubkeys, for cross-session self-recognition.
        val anons = synchronized(ownAnonZapPubkeys) { ownAnonZapPubkeys.toList() }
        out.writeInt(anons.size)
        for (a in anons) out.writeStr(a)

        // V16: device-authoritative relay identity cache. Appended at the tail so every
        // V3/V5-V15 section remains byte-compatible and older snapshots still restore.
        val relayIdentities = relayIdentitiesByUrl.toMap()
        out.writeInt(relayIdentities.size)
        for ((url, identity) in relayIdentities) {
            out.writeStr(url)
            out.writeStrOrNull(identity.name)
            out.writeStrOrNull(identity.iconUrl)
            out.writeLong(identity.fetchedAt)
        }

        // V18: local mute intent not yet acknowledged by any relay. Values are
        // stored in the app-private, OS-encrypted snapshot so they survive a hard
        // kill without pretending an unacknowledged event is canonical.
        if (snapshotVersion >= 18) {
            out.writeInt(pendingMuteSnapshot.size)
            for (pending in pendingMuteSnapshot) out.writePendingMutePublish(pending)
        }

        // V19: long-lived NIP-05 verification cache. Each entry is framed so
        // one malformed record can be dropped without losing the full snapshot.
        if (snapshotVersion >= 19) {
            val nip05Entries = nip05VerificationSnapshot()
            out.writeInt(nip05Entries.size)
            for (entry in nip05Entries) {
                val record = encodeNip05VerificationCacheRecord(entry)
                if (record.size <= NIP05_CACHE_RECORD_MAX_BYTES) {
                    out.writeInt(record.size)
                    out.write(record)
                } else {
                    out.writeInt(0)
                }
            }
        }
        val totalBytes = out.size()
        val header = ByteBuffer.allocate(SNAPSHOT_HEADER_SIZE)
            .put(SNAPSHOT_BINARY_MAGIC)
            .putInt(snapshotVersion)
            .putInt(followsOffset)
            .putInt(eventsOffset)
            .putInt(aggregatesOffset)
            .putInt(relayHealthOffset)
            .putInt(totalEvents)
            .putInt(timelinesOffset)
        header.flip()
        writer.finish(header)
        val knownSectionBytes = headerBytes +
            followsBytes + eventsBytes + aggregatesBytes + relayHealthBytes + timelinesBytes
        return SnapshotSectionSizes(
            headerBytes = headerBytes,
            followsBytes = followsBytes,
            eventsBytes = eventsBytes,
            aggregatesBytes = aggregatesBytes,
            relayHealthBytes = relayHealthBytes,
            timelinesBytes = timelinesBytes,
            tailBytes = totalBytes - knownSectionBytes,
            totalBytes = totalBytes,
            eventCount = totalEvents,
            nonContentEventCount = eventSelection.nonContentEvents.size,
            nonContentCandidateCount = eventSelection.nonContentCandidateCount,
            anchoredNonContentCount = eventSelection.anchoredNonContentCount,
            contentEventCount = eventSelection.contentEvents.size,
            contentCandidateCount = eventSelection.contentCandidateCount,
            anchoredOwnProfileContentCount = eventSelection.anchoredOwnProfileContentCount,
            ownProfileContentCandidateCount = eventSelection.ownProfileContentCandidateCount,
            followsEntryCount = followsSelection.entries.size,
            followsCandidateCount = followsSelection.candidateCount,
            anchoredFollowsCount = followsSelection.anchoredCount,
        )
    }

    internal suspend fun restoreSnapshotBinary(
        input: DataInputStream,
        onFollowsRestored: (SnapshotFollowsOutcome) -> Unit = {},
    ) {
        val magic = ByteArray(4)
        input.readFully(magic)
        if (!magic.contentEquals(SNAPSHOT_BINARY_MAGIC)) {
            throw IOException("Invalid snapshot magic: " +
                magic.joinToString("") { "%02x".format(it) })
        }
        val version = input.readInt()
        if (version != 3 && version !in 5..SNAPSHOT_BINARY_VERSION) {
            throw IOException("Unsupported snapshot version: $version (expected 3 or 5+)")
        }
        // Section offsets — currently informational; we read sections
        // sequentially below. Future lazy-load can seek to these offsets
        // to read FOLLOWS first and defer EVENTS.
        input.readInt() // followsOffset
        input.readInt() // eventsOffset
        input.readInt() // aggregatesOffset
        input.readInt() // relayHealthOffset
        val declaredEventsCount = input.readInt()
        input.readInt() // reserved

        // V14 owner stamp — reject a snapshot belonging to a different account
        // BEFORE any MES insertion (store stays empty on mismatch). ≤V13 files
        // have no owner field and are trusted as legacy (restamped on next save).
        if (version >= 14) {
            val owner = input.readStr()
            val current = ownPubkey
            if (owner.isNotEmpty() && current != null && owner != current) {
                throw SnapshotOwnerMismatchException(owner, current)
            }
        }

        // FOLLOWS section
        ownContactListEvent = null
        val followsCount = input.readInt()
        if (followsCount < 0 || followsCount > 100_000) {
            throw IOException("Invalid follows count: $followsCount")
        }
        for (i in 0 until followsCount) {
            val pubkey = input.readStr()
            val createdAt = input.readLong()
            val followCount = input.readInt()
            if (followCount < 0 || followCount > 1_000_000) {
                throw IOException("Invalid follow count: $followCount")
            }
            val pks = HashSet<String>(followCount)
            for (j in 0 until followCount) pks.add(input.readStr())
            followsByPubkey[pubkey] = pks
            followsCreatedAt[pubkey] = createdAt
            recordFollowsAccess(pubkey, createdAt * 1_000L)
        }

        // V5+: Own-user engaged sets — in FOLLOWS section for instant icon
        // state before the 17K-event parse. (V4 had them in AGGREGATES.)
        if (version >= 5) {
            val ownPk = ownPubkey
            for ((index, label) in listOf(
                reactedTargetsByActor to "reacted",
                repostedTargetsByActor to "reposted",
                zappedTargetsByActor to "zapped",
            )) {
                val n = input.readInt()
                if (n < 0 || n > PERSISTED_ENGAGED_CAP) throw IOException("Invalid $label count: $n")
                if (ownPk != null && n > 0) {
                    val set: MutableSet<String> = ConcurrentHashMap.newKeySet()
                    for (i in 0 until n) set.add(input.readStr())
                    index[ownPk] = set
                } else {
                    for (i in 0 until n) input.readStr()
                }
            }
        }

        // V17: retained raw owner kind-3. Its p-tags/content are metadata only;
        // the materialized follows set above remains authoritative.
        if (version >= 17 && input.readBoolean()) {
            val retained = input.readEventBinary(version)
            val owner = ownPubkey
            if (retained.kind != 3 || owner == null || retained.pubkey != owner) {
                throw IOException("Invalid retained owner contact list")
            }
            ownContactListEvent = retained.copyForContactListRetention()
        }

        onFollowsRestored(snapshotFollowsOutcome())

        // Fire follows + action signals early so FeedVM cold-start resolves
        // and engagement icons light up before the events parse completes.
        if (followsByPubkey.isNotEmpty()) {
            _followsSignal.value = System.nanoTime()
        }
        _actionSignal.value = System.nanoTime()

        // EVENTS section
        val eventsCount = input.readInt()
        if (eventsCount < 0 || eventsCount > 1_000_000) {
            throw IOException("Invalid events count: $eventsCount")
        }
        var lineCount = 0
        for (i in 0 until eventsCount) {
            if (++lineCount % 500 == 0) kotlinx.coroutines.yield()
            val event = input.readEventBinary(version)
            insertFromSnapshot(event)
        }
        rebuildActionEventIndexesFromEvents()
        rebuildNotificationIndex()

        // AGGREGATES section. V3-V17 scalar reply counts were inflatable when
        // a reply payload was evicted and fetched again. Consume them only to
        // advance the stream; the live index was rebuilt from retained events.
        val replyN = input.readInt()
        if (replyN < 0 || replyN > 5_000_000) throw IOException("Invalid reply count: $replyN")
        for (i in 0 until replyN) { input.readStr(); input.readInt() }
        val repostN = input.readInt()
        if (repostN < 0 || repostN > 5_000_000) throw IOException("Invalid repost count: $repostN")
        for (i in 0 until repostN) {
            val id = input.readStr(); val c = input.readInt()
            repostCounts[id] = c
        }
        // reactionCounts: skip legacy entries to advance stream (no longer stored)
        val reactionN = input.readInt()
        if (reactionN < 0 || reactionN > 5_000_000) throw IOException("Invalid reaction count: $reactionN")
        for (i in 0 until reactionN) { input.readStr(); input.readInt() }
        val zapN = input.readInt()
        if (zapN < 0 || zapN > 5_000_000) throw IOException("Invalid zap count: $zapN")
        for (i in 0 until zapN) {
            input.readStr()
            input.readInt()
            input.readLong()
        }

        // V6: Engagement contributor indexes (absent in V5 snapshots)
        if (version >= 6) {
            val repostContribN = input.readInt()
            if (repostContribN < 0 || repostContribN > 5_000_000) throw IOException("Invalid repost contrib count: $repostContribN")
            for (i in 0 until repostContribN) {
                val id = input.readStr(); val n = input.readInt()
                val set: MutableSet<String> = ConcurrentHashMap.newKeySet()
                for (j in 0 until n) set.add(input.readStr())
                repostPubkeysByTarget[id] = set
            }
            val reactionContribN = input.readInt()
            if (reactionContribN < 0 || reactionContribN > 5_000_000) throw IOException("Invalid reaction contrib count: $reactionContribN")
            for (i in 0 until reactionContribN) {
                val id = input.readStr(); val n = input.readInt()
                val set: MutableSet<ReactionInfo> = ConcurrentHashMap.newKeySet()
                if (version >= 9) {
                    for (j in 0 until n) {
                        val pk = input.readStr()
                        val disc = input.readByte().toInt()
                        val content = if (disc == 1) {
                            ReactionContent.Custom(input.readStr(), input.readStr())
                        } else {
                            ReactionContent.Standard(input.readStr())
                        }
                        set.add(ReactionInfo(pk, content))
                    }
                } else {
                    // V8 and earlier: (pubkey, emoji) pairs → Standard
                    for (j in 0 until n) {
                        set.add(ReactionInfo(input.readStr(), ReactionContent.Standard(input.readStr())))
                    }
                }
                reactionsByTarget[id] = set
            }
            val zapContribN = input.readInt()
            if (zapContribN < 0 || zapContribN > 5_000_000) throw IOException("Invalid zap contrib count: $zapContribN")
            for (i in 0 until zapContribN) {
                val id = input.readStr(); val n = input.readInt()
                val list = java.util.Collections.synchronizedList(mutableListOf<ZapDetail>())
                for (j in 0 until n) {
                    val sender = if (version >= 10) input.readStrOrNull() else input.readStr()
                    val sats = input.readLong()
                    val comment = input.readStrOrNull()
                    val eventId = if (version >= 11) input.readStrOrNull() else null
                    if (eventId == null) {
                        list.add(
                            if (sender == null) ZapDetail.anonymous(sats)
                            else ZapDetail.identified(sender, sats, comment)
                        )
                    }
                }
                if (list.isNotEmpty()) zapDetailsByTarget[id] = list
            }
        }

        // V7: Blossom server lists (absent in V5-V6 snapshots)
        if (version >= 7) {
            val blossomN = input.readInt()
            if (blossomN < 0 || blossomN > 100_000) throw IOException("Invalid blossom server count: $blossomN")
            for (i in 0 until blossomN) {
                val pubkey = input.readStr(); val n = input.readInt()
                val servers = ArrayList<String>(n)
                for (j in 0 until n) servers.add(input.readStr())
                blossomServersByPubkey[pubkey] = servers
            }
        }

        // V8: NIP-30 emoji sets + user emoji lists (absent in V5-V7 snapshots)
        if (version >= 8) {
            val emojiSetN = input.readInt()
            if (emojiSetN < 0 || emojiSetN > 100_000) throw IOException("Invalid emoji set count: $emojiSetN")
            for (i in 0 until emojiSetN) {
                val authorPubkey = input.readStr()
                val setName = input.readStr()
                val title = input.readStrOrNull()
                val emojiN = input.readInt()
                if (emojiN < 0 || emojiN > 10_000) throw IOException("Invalid emoji count: $emojiN")
                val emojis = ArrayList<CustomEmoji>(emojiN)
                for (j in 0 until emojiN) emojis.add(CustomEmoji(input.readStr(), input.readStr()))
                val updatedAt = input.readLong()
                emojiSetsByCoordinate[authorPubkey to setName] = EmojiSetEntity(
                    authorPubkey = authorPubkey, setName = setName,
                    title = title, emojis = emojis, updatedAt = updatedAt,
                )
                emojiKindCreatedAt["$authorPubkey:30030:$setName"] = updatedAt
            }

            val emojiListN = input.readInt()
            if (emojiListN < 0 || emojiListN > 100_000) throw IOException("Invalid emoji list count: $emojiListN")
            for (i in 0 until emojiListN) {
                val pubkey = input.readStr()
                val refN = input.readInt()
                if (refN < 0 || refN > 10_000) throw IOException("Invalid emoji set ref count: $refN")
                val refs = ArrayList<EmojiSetRef>(refN)
                for (j in 0 until refN) {
                    refs.add(EmojiSetRef(input.readStr(), input.readStr(), input.readStrOrNull()))
                }
                val inlineN = input.readInt()
                if (inlineN < 0 || inlineN > 10_000) throw IOException("Invalid inline emoji count: $inlineN")
                val inline = ArrayList<CustomEmoji>(inlineN)
                for (j in 0 until inlineN) inline.add(CustomEmoji(input.readStr(), input.readStr()))
                val updatedAt = input.readLong()
                userEmojiListByPubkey[pubkey] = UserEmojiListEntity(
                    pubkey = pubkey, setRefs = refs,
                    inlineEmojis = inline, updatedAt = updatedAt,
                )
                emojiKindCreatedAt["$pubkey:10030"] = updatedAt
            }
        }

        // RELAY_HEALTH section
        val trustN = input.readInt()
        if (trustN < 0 || trustN > 100_000) throw IOException("Invalid trust count: $trustN")
        for (i in 0 until trustN) {
            // Consume old records without restoring reputation or shifting later sections.
            input.readStr() // url
            repeat(4) { input.readInt() } // score, reliability, quality, accessibility
            input.readStr() // confidence
            input.readInt() // observations
            repeat(3) { input.readStrOrNull() } // policy, country, operator verification
            input.readLong() // updatedAt
        }
        val monitorN = input.readInt()
        if (monitorN < 0 || monitorN > 100_000) throw IOException("Invalid monitor count: $monitorN")
        for (i in 0 until monitorN) {
            val url = normalizeMonitoredRelayUrl(input.readStr())
            val rttOpen = input.readIntOrNull()
            val rttRead = input.readIntOrNull()
            val rttWrite = input.readIntOrNull()
            val monitorPubkey = input.readStr()
            val createdAt = input.readLong()
            val network = input.readStrOrNull()
            val geohash = input.readStrOrNull()
            val iconUrl = input.readStrOrNull()
            val nipsN = input.readInt()
            if (nipsN < 0 || nipsN > 1_000) throw IOException("Invalid NIPs count: $nipsN")
            val nips = ArrayList<Int>(nipsN)
            for (j in 0 until nipsN) nips.add(input.readInt())
            if (url == null) continue
            relayMonitorsByUrl[url] = RelayMonitorEntity(
                relayUrl = url,
                rttOpen = rttOpen, rttRead = rttRead, rttWrite = rttWrite,
                supportedNips = nips,
                network = network,
                requirements = emptyList(), // V2 didn't persist this either; populated live
                geohash = geohash,
                iconUrl = iconUrl,
                monitorPubkey = monitorPubkey,
                createdAt = createdAt,
            )
        }

        // ── Timelines (V12+) ────────────────────────────────────────────
        if (version >= 12) {
            val n = input.readInt()
            if (n < 0 || n > 10_000) throw IOException("Invalid timeline count: $n")
            val restored = HashMap<String, TimelineService.Timeline>(n)
            for (i in 0 until n) {
                val key = input.readStr()
                val urlCount = input.readInt()
                if (urlCount < 0 || urlCount > 1_000) throw IOException("Invalid timeline url count: $urlCount")
                val urls = List(urlCount) { input.readStr() }
                val filter = input.readFilter()
                val refCount = input.readInt()
                if (refCount < 0 || refCount > 100_000) throw IOException("Invalid timeline ref count: $refCount")
                val refs = List(refCount) {
                    TimelineRef(input.readStr(), input.readLong())
                }
                val coverage = if (version >= 20) {
                    val count = input.readInt()
                    if (count < 0 || count > 1_000) throw IOException("Invalid timeline coverage count: $count")
                    val entries = HashMap<String, com.unsilence.app.data.relay.TimelineCoverage>(count)
                    var valid = count <= urlCount
                    repeat(count) {
                        val url = input.readStr()
                        if (url !in urls || entries.containsKey(url)) valid = false
                        fun boundary(): Long? {
                            val value = input.readLong()
                            if (value < -1L) valid = false
                            return value.takeIf { it >= 0L }
                        }
                        entries[url] = com.unsilence.app.data.relay.TimelineCoverage(
                            head = boundary(), pending = input.readBoolean(),
                            floor = boundary(), until = boundary(), targetHead = boundary(),
                        )
                    }
                    if (valid) entries else emptyMap()
                } else emptyMap()
                restored[key] = TimelineService.Timeline(refs = refs, filter = filter, urls = urls, coverage = coverage)
            }
            timelineServiceProvider.get().restoreFromSnapshot(restored)
        }

        // V15: own private-zap anon pubkeys (appended after timelines). Restore
        // BEFORE the repair pass so it can promote our own anon receipts → own.
        if (version >= 15) {
            val anonCount = input.readInt()
            if (anonCount < 0 || anonCount > 1_000_000) throw IOException("Invalid anon-zap count: $anonCount")
            for (i in 0 until anonCount) addOwnAnonZap(input.readStr())
        }

        // V16: persisted device NIP-11 relay identities (absent in older snapshots).
        if (version >= 16) {
            val identityCount = input.readInt()
            if (identityCount < 0 || identityCount > RELAY_IDENTITY_CAP) {
                throw IOException("Invalid relay identity count: $identityCount")
            }
            for (i in 0 until identityCount) {
                val url = normalizeRelayEndpoint(input.readStr())
                val name = input.readStrOrNull()
                val iconUrl = input.readStrOrNull()
                val fetchedAt = input.readLong()
                if (url != null) {
                    relayIdentitiesByUrl[url] = RelayIdentityEntity(
                        relayUrl = url,
                        name = name?.trim()?.takeIf(String::isNotBlank),
                        iconUrl = iconUrl?.trim()?.takeIf(String::isNotBlank),
                        fetchedAt = fetchedAt,
                    )
                }
            }
        }

        // V18: apply the durable journal after raw kind-10000 events have rebuilt
        // their authoritative state. In-process edits made during the background
        // restore are newer and win per target.
        if (version >= 18) {
            val pendingOwnerCount = input.readInt()
            if (pendingOwnerCount < 0 || pendingOwnerCount > PENDING_MUTE_OWNER_CAP) {
                throw IOException("Invalid pending mute owner count: $pendingOwnerCount")
            }
            repeat(pendingOwnerCount) {
                val restoredPending = input.readPendingMutePublish()
                val owner = ownPubkey
                if (owner != null && restoredPending.ownerPubkey == owner) {
                    synchronized(muteStateLock) {
                        val live = pendingMutePublishesByPubkey[owner]
                        val merged = if (live == null) restoredPending else {
                            mergePendingMutePublishes(restoredPending, live)
                        }
                        pendingMutePublishesByPubkey[owner] = merged
                        muteListsByPubkey[owner] =
                            merged.applyTo(muteListsByPubkey[owner] ?: emptyMuteList())
                    }
                }
            }
            _muteListSignal.value = System.nanoTime()
        }

        if (version >= 19) {
            val entryCount = input.readInt()
            if (entryCount < 0 || entryCount > NIP05_CACHE_CAP) {
                throw IOException("Invalid NIP-05 cache count: $entryCount")
            }
            val nowMs = System.currentTimeMillis()
            repeat(entryCount) {
                val recordLength = input.readInt()
                if (recordLength < 0 || recordLength > MAX_SNAPSHOT_STR_LEN) {
                    throw IOException("Invalid NIP-05 cache record length: $recordLength")
                }
                val record = ByteArray(recordLength)
                input.readFully(record)
                if (recordLength <= NIP05_CACHE_RECORD_MAX_BYTES) {
                    restoreNip05VerificationCacheRecord(record, nowMs)
                }
            }
        }

        // Reindex kind-7 reactions from raw events so the widened shortcode regex
        // reclassifies old Standard(":shortcode:") entries as Custom(shortcode, url).
        reindexReactionsFromEvents()
        // Rebuild typed zap state from retained receipts; persisted contributor
        // rows and legacy scalar totals are never attribution/payment evidence.
        repairZapDetailsFromReceipts()

        // Notification recipients were rebuilt after the event section so
        // e-tag-only poll responses resolve regardless of snapshot event order.

        // End-of-restore signal bumps (matches V2 reader)
        val now = System.nanoTime()
        feedPolicyChanges.incrementAndGet()
        _feedSignal.value = now
        _profileSignal.value = now
        _statsSignal.value = now
        _followsSignal.value = now
        _actionSignal.value = now
        _relayMonitorSignal.value = now
        _relayIdentitySignal.value = now
        _emojiSetSignal.value = now
        // Own NIP-51 config (favorites kind-10012, relay sets kind-30002) is
        // materialized via the snapshotDirtySink during the parse loop but the
        // sink is never flushed — bump these so the slide-up re-reads on restore.
        _relayConfigSignal.value = now
        _relaySetSignal.value = now
        _snapshotRestoredSignal.value = now
        _statsInvalidations.tryEmit(StatsInvalidation.Broadcast)

        evictOldContentEvents()
        rebuildContentAdmissionIndex()

        Log.d("MES", "Snapshot restore complete (binary V$version, $declaredEventsCount events declared, EventModel parsing deferred)")
    }

    private fun DataOutputStream.writeEventBinary(e: NostrEvent) {
        writeLong(e.createdAt)
        writeInt(e.kind)
        writeStr(e.id)
        writeStr(e.pubkey)
        writeStr(e.sig)
        writeStr(e.content)
        writeStr(e.relayUrl)
        writeInt(e.tags.size)
        for (tag in e.tags) {
            writeInt(tag.size)
            for (item in tag) writeStr(item)
        }
        // Keep the V13+ length-prefixed slot, but omit the redundant JSON payload.
        // The reader discards it and uses the binary tags above.
        writeStr("")
        var flags = 0
        if (e.replyToId != null) flags = flags or 0x01
        if (e.rootId != null) flags = flags or 0x02
        if (e.hasContentWarning) flags = flags or 0x04
        if (e.contentWarningReason != null) flags = flags or 0x08
        writeByte(flags)
        if (e.replyToId != null) writeStr(e.replyToId)
        if (e.rootId != null) writeStr(e.rootId)
        if (e.contentWarningReason != null) writeStr(e.contentWarningReason)
        writeLong(e.firstSeenAt)
        // relaysSeen is a Set<String> (ConcurrentHashMap-backed); snapshot
        // a list now to avoid surprises if it mutates during iteration.
        val seenSnapshot = e.relaysSeen.toList()
        writeInt(seenSnapshot.size)
        for (r in seenSnapshot) writeStr(r)
    }

    private fun DataInputStream.readEventBinary(version: Int): NostrEvent {
        val createdAt = readLong()
        val kind = readInt()
        val id = readStr()
        val pubkey = readStr()
        val sig = readStr()
        val content = readStr()
        val relayUrl = readStr()
        val tagsCount = readInt()
        if (tagsCount < 0 || tagsCount > 10_000) {
            throw IOException("Invalid tag count: $tagsCount")
        }
        val tags = ArrayList<List<String>>(tagsCount)
        for (i in 0 until tagsCount) {
            val itemCount = readInt()
            if (itemCount < 0 || itemCount > 10_000) {
                throw IOException("Invalid tag item count: $itemCount")
            }
            val tag = ArrayList<String>(itemCount)
            for (j in 0 until itemCount) tag.add(readStr())
            tags.add(tag)
        }
        // V13+ snapshots contain a redundant serialized copy. Consume it to
        // preserve the wire cursor, then discard it in favour of parsed tags.
        if (version >= 13) readStr()
        val flags = readByte().toInt() and 0xff
        val replyToId = if (flags and 0x01 != 0) readStr() else null
        val rootId = if (flags and 0x02 != 0) readStr() else null
        val hasCW = flags and 0x04 != 0
        val cwReason = if (flags and 0x08 != 0) readStr() else null
        val firstSeenAt = readLong()
        val seenCount = readInt()
        if (seenCount < 0 || seenCount > 10_000) {
            throw IOException("Invalid relaysSeen count: $seenCount")
        }
        val relaysSeen = ConcurrentHashMap.newKeySet<String>()
        for (i in 0 until seenCount) relaysSeen.add(readStr())

        return NostrEvent(
            id = id,
            pubkey = pubkey,
            kind = kind,
            content = content,
            createdAt = createdAt,
            tags = tags,
            sig = sig,
            relayUrl = relayUrl,
            replyToId = replyToId,
            rootId = rootId,
            hasContentWarning = hasCW,
            contentWarningReason = cwReason,
            firstSeenAt = firstSeenAt,
            relaysSeen = relaysSeen,
        ).withParsedRepostMetadata()
    }

    private fun DataOutputStream.writePendingMutePublish(pending: PendingMutePublish) {
        writeStr(pending.ownerPubkey)
        writeLong(pending.revision)
        writeMuteChanges(pending.userChanges)
        writeMuteChanges(pending.wordChanges)
        writeMuteChanges(pending.hashtagChanges)
    }

    internal fun encodeNip05VerificationCacheRecord(
        entry: Nip05VerificationCacheEntry,
    ): ByteArray {
        val bytes = ByteArrayOutputStream(256)
        DataOutputStream(bytes).use { record ->
            val hints = entry.relayHints
            record.writeByte(if (hints.isEmpty()) 1 else 2)
            record.writeStr(entry.key.pubkey)
            record.writeStr(entry.key.nip05)
            record.writeByte(
                when (entry.status) {
                    Nip05VerificationStatus.VERIFIED -> 1
                    Nip05VerificationStatus.UNVERIFIED -> 2
                    Nip05VerificationStatus.UNKNOWN -> 0
                },
            )
            record.writeLong(entry.checkedAtMs)
            record.writeStrOrNull(entry.resolvedPubkey)
            for (hint in hints) {
                val encoded = hint.toByteArray(Charsets.UTF_8)
                if (record.size() + 2 + encoded.size > NIP05_CACHE_RECORD_MAX_BYTES) continue
                record.writeShort(encoded.size)
                record.write(encoded)
            }
        }
        return bytes.toByteArray()
    }

    internal fun restoreNip05VerificationCacheRecord(
        recordBytes: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (recordBytes.size > NIP05_CACHE_RECORD_MAX_BYTES) return false
        val entry = runCatching {
            DataInputStream(ByteArrayInputStream(recordBytes)).use { record ->
                val version = record.readUnsignedByte()
                if (version !in 1..2) return@use null
                val key = nip05VerificationCacheKey(record.readStr(), record.readStr())
                    ?: return@use null
                val status = when (record.readUnsignedByte()) {
                    1 -> Nip05VerificationStatus.VERIFIED
                    2 -> Nip05VerificationStatus.UNVERIFIED
                    else -> return@use null
                }
                val checkedAtMs = record.readLong()
                val resolvedPubkey = record.readStrOrNull()
                if (version == 1 && record.available() != 0) return@use null
                val hints = sequence {
                    while (record.available() >= 2) {
                        val length = record.readUnsignedShort()
                        if (length > record.available()) break
                        if (length > MAX_NIP05_RELAY_URL_LENGTH) {
                            record.skipBytes(length)
                            continue
                        }
                        yield(String(ByteArray(length).also(record::readFully), Charsets.UTF_8))
                    }
                }
                Nip05VerificationCacheEntry(
                    key = key,
                    status = status,
                    checkedAtMs = checkedAtMs,
                    resolvedPubkey = resolvedPubkey,
                    relayHints = if (status == Nip05VerificationStatus.VERIFIED) boundedNip05RelayHints(hints) else emptyList(),
                )
            }
        }.getOrNull() ?: return false
        return storeNip05Verification(entry, nowMs)
    }

    private fun DataOutputStream.writeMuteChanges(changes: Map<String, Boolean>) {
        require(changes.size <= PENDING_MUTE_CHANGE_CAP)
        writeInt(changes.size)
        for ((value, muted) in changes) {
            writeStr(value)
            writeBoolean(muted)
        }
    }

    private fun DataInputStream.readPendingMutePublish(): PendingMutePublish {
        val owner = readStr()
        val revision = readLong()
        if (revision < 0L) throw IOException("Invalid pending mute revision: $revision")
        val users = readMuteChanges("user")
        val words = readMuteChanges("word")
        val hashtags = readMuteChanges("hashtag")
        val total = users.size + words.size + hashtags.size
        if (total > PENDING_MUTE_CHANGE_CAP) {
            throw IOException("Invalid pending mute change count: $total")
        }
        return PendingMutePublish(
            ownerPubkey = owner,
            revision = revision,
            userChanges = users,
            wordChanges = words,
            hashtagChanges = hashtags,
        )
    }

    private fun DataInputStream.readMuteChanges(label: String): Map<String, Boolean> {
        val count = readInt()
        if (count < 0 || count > PENDING_MUTE_CHANGE_CAP) {
            throw IOException("Invalid pending mute $label count: $count")
        }
        return LinkedHashMap<String, Boolean>(count).apply {
            repeat(count) { put(readStr(), readBoolean()) }
        }
    }

    private fun DataOutputStream.writeStr(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readStr(): String {
        val len = readInt()
        if (len < 0 || len > MAX_SNAPSHOT_STR_LEN) {
            throw IOException("Invalid string length: $len")
        }
        val bytes = ByteArray(len)
        readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun DataOutputStream.writeStrOrNull(s: String?) {
        if (s == null) {
            writeBoolean(false)
        } else {
            writeBoolean(true)
            writeStr(s)
        }
    }

    private fun DataInputStream.readStrOrNull(): String? =
        if (readBoolean()) readStr() else null

    private fun DataOutputStream.writeIntOrNull(i: Int?) {
        if (i == null) {
            writeBoolean(false)
        } else {
            writeBoolean(true)
            writeInt(i)
        }
    }

    private fun DataInputStream.readIntOrNull(): Int? =
        if (readBoolean()) readInt() else null

    private fun DataOutputStream.writeFilter(filter: NostrFilter) {
        var flags = 0
        if (filter.kinds   != null) flags = flags or 0x01
        if (filter.authors != null) flags = flags or 0x02
        if (filter.ids     != null) flags = flags or 0x04
        if (filter.since   != null) flags = flags or 0x08
        if (filter.until   != null) flags = flags or 0x10
        if (filter.limit   != null) flags = flags or 0x20
        if (filter.search  != null) flags = flags or 0x40
        if (filter.tags    != null) flags = flags or 0x80
        writeByte(flags)
        if (filter.kinds != null) {
            writeInt(filter.kinds.size)
            for (k in filter.kinds) writeInt(k)
        }
        if (filter.authors != null) {
            writeInt(filter.authors.size)
            for (a in filter.authors) writeStr(a)
        }
        if (filter.ids != null) {
            writeInt(filter.ids.size)
            for (i in filter.ids) writeStr(i)
        }
        if (filter.since != null) writeLong(filter.since)
        if (filter.until != null) writeLong(filter.until)
        if (filter.limit != null) writeInt(filter.limit)
        if (filter.search != null) writeStr(filter.search)
        if (filter.tags != null) {
            writeInt(filter.tags.size)
            for ((tagName, values) in filter.tags) {
                writeStr(tagName)
                writeInt(values.size)
                for (v in values) writeStr(v)
            }
        }
    }

    private fun DataInputStream.readFilter(): NostrFilter {
        val flags = readByte().toInt() and 0xff
        val kinds = if (flags and 0x01 != 0) {
            val n = readInt(); List(n) { readInt() }
        } else null
        val authors = if (flags and 0x02 != 0) {
            val n = readInt(); List(n) { readStr() }
        } else null
        val ids = if (flags and 0x04 != 0) {
            val n = readInt(); List(n) { readStr() }
        } else null
        val since = if (flags and 0x08 != 0) readLong() else null
        val until = if (flags and 0x10 != 0) readLong() else null
        val limit = if (flags and 0x20 != 0) readInt() else null
        val search = if (flags and 0x40 != 0) readStr() else null
        val tags = if (flags and 0x80 != 0) {
            val n = readInt()
            val map = HashMap<String, List<String>>(n)
            for (i in 0 until n) {
                val tagName = readStr()
                val vCount = readInt()
                map[tagName] = List(vCount) { readStr() }
            }
            map
        } else null
        return NostrFilter(kinds, authors, ids, since, until, limit, search, tags)
    }

    internal fun insertFromSnapshot(event: NostrEvent) {
        // Older snapshots persist null roots on poll comments. Rebuild these
        // derived fields with the same parser used for live ingest, before indexing.
        // The binary format and coordinate-based article semantics do not change.
        val restored = if (event.kind == 1111 && event.tags.any {
                it.size >= 2 && (it[0] == "K" || it[0] == "k") && it[1] == "1068"
            }) {
            val (parentId, rootId) = parseNip22Threading(event.tags)
            if (event.replyToId == parentId && event.rootId == rootId) event
            else event.copy(replyToId = parentId, rootId = rootId)
        } else event
        val contentLock = contentMutationLocks[restored.kind]
        if (contentLock != null) {
            synchronized(contentLock) { insertFromSnapshotUnlocked(restored) }
        } else if (restored.kind == 10000) {
            synchronized(muteStateLock) { insertFromSnapshotUnlocked(restored) }
        } else {
            insertFromSnapshotUnlocked(restored)
        }
    }

    private fun insertFromSnapshotUnlocked(event: NostrEvent) {
        if (event.kind == 30385) return // Retired raw reputation records from old snapshots.
        val nowSec = System.currentTimeMillis() / 1000L
        if (event.createdAt > nowSec + MAX_FUTURE_DRIFT_SECONDS) return
        if (event.kind in DERIVED_ONLY_KINDS) {
            insertDerivedOnly(event, snapshotDirtySink)
            return
        }
        if (isDeletedByTombstone(event)) return

        eventsById[event.id] = event
        contentAdmissionIndex.track(
            eventId = event.id,
            kind = event.kind,
            tier = contentAdmissionTier(event),
        )
        idsByKind.getOrPut(event.kind) { ConcurrentHashMap.newKeySet() }.add(event.id)
        idsByPubkey.getOrPut(event.pubkey) { ConcurrentHashMap.newKeySet() }.add(event.id)
        recentByCreatedAt.add(EventEntry(event.id, event.createdAt))
        // Restored ≠ recently used. Use firstSeenAt (epoch millis, same unit as
        // lastTouchedAt) so eviction's LRU correctly targets cold restored data
        // rather than live relay events the user is currently viewing.
        lastTouchedAt[event.id] = event.firstSeenAt

        forEachReplyIndexTarget(event) { targetId ->
            idsByReplyTarget.getOrPut(targetId) { ConcurrentHashMap.newKeySet() }.add(event.id)
        }

        // Addressable index parity with live insert.
        if (event.kind == 30023 || event.kind == 34235 || event.kind == 34236) {
            val d = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
            registerArticleCoord(event.id, "${event.kind}:${event.pubkey}:$d")
        }
        indexArticleComment(event, null)

        indexRelayHints(event)
        // kind-9735 is indexed only after repair authenticates the retained receipt.
        if (event.kind != 9735) {
            indexNotificationRecipients(event, backfillPollResponses = false)
        }

        // Pre-compute media metadata at snapshot-restore time (sidecar caches).
        // ContentParser.parse is LAZY — deferred to first getOrParseEventModel() read.
        if (event.kind in setOf(1, 6, 16, 20, 21, 22, 34235, 34236)) {
            val imetaMedia = com.unsilence.app.data.relay.ImetaParser.parseFromList(event.tags)
            val models = com.unsilence.app.data.model.buildVideoRenderModels(
                event.kind, event.content, event.tags, event.repostInfo,
            )
            if (models.isNotEmpty()) videoRenderModelsByEventId[event.id] = models
            val imageDims = imetaMedia
                .filter { it.mimeType?.startsWith("image/") == true && it.width != null && it.height != null && it.height != 0 }
                .associate { it.url to (it.width!!.toFloat() / it.height!!) }
            if (imageDims.isNotEmpty()) imetaImageDimsByEventId[event.id] = imageDims
        }

        // Restore kind-derived state (profiles, follows, relay lists)
        // Pass snapshotDirtySink so handlers don't bump signals per-event
        // during the 21s parse loop. End-of-restore bumps every signal once.
        val sink = snapshotDirtySink
        when (event.kind) {
            0 -> handleProfile(event)
            3 -> handleFollows(event, sink)
            10000 -> handleMuteList(event)
            10002 -> handleRelayList(event, sink)
            10006 -> handleBlocked(event, sink)
            10007 -> handleSearchRelays(event, sink)
            10012 -> handleFavorites(event, sink)
            10063 -> handleBlossomServers(event)
            30002 -> {
                handleParameterizedReplaceable(event)
                handleRelaySetMaterialized(event, sink)
            }
        }
    }

    private fun restoreAggregate(line: String) {
        val parts = line.split("|")
        if (parts.size < 3) return
        when (parts[0]) {
            "reply" -> { /* legacy scalar: consume and ignore */ }
            "repost" -> repostCounts[parts[1]] = parts[2].toIntOrNull() ?: return
            "reaction" -> { /* legacy: skip, reactionsByTarget is source of truth */ }
            "zap" -> { /* legacy unauthenticated scalar: consume and ignore */ }
        }
    }

    private fun restoreRelayHealth(line: String) {
        val parts = line.split("|")
        if (parts.size < 2) return
        when (parts[0]) {
            "trust" -> {
                // Legacy reputation row: intentionally discarded.
            }
            "monitor" -> {
                if (parts.size < 11) return
                val url = normalizeMonitoredRelayUrl(parts[1]) ?: return
                relayMonitorsByUrl[url] = RelayMonitorEntity(
                    relayUrl = url,
                    rttOpen = parts[2].toIntOrNull(),
                    rttRead = parts[3].toIntOrNull(),
                    rttWrite = parts[4].toIntOrNull(),
                    monitorPubkey = parts[5],
                    createdAt = parts[6].toLongOrNull() ?: 0L,
                    network = parts[7].ifEmpty { null },
                    geohash = parts[8].ifEmpty { null },
                    iconUrl = parts[9].ifEmpty { null },
                    supportedNips = parts[10].split(",").mapNotNull { it.toIntOrNull() },
                )
            }
        }
    }

    private fun restoreFollows(line: String) {
        val parts = line.split("|", limit = 4)
        if (parts.size < 4 || parts[0] != "follows") return
        val pubkey = parts[1]
        val createdAt = parts[2].toLongOrNull() ?: return
        val pks = parts[3].split(",").filterTo(mutableSetOf()) { it.isNotBlank() }
        followsByPubkey[pubkey] = pks
        followsCreatedAt[pubkey] = createdAt
        recordFollowsAccess(pubkey, createdAt * 1_000L)
    }

    // ─── Serialization (NDJSON) ─────────────────────────────────────────────

    private fun serializeEvent(event: NostrEvent): String {
        val sb = StringBuilder()
        sb.append(event.id).append('\t')
        sb.append(event.pubkey).append('\t')
        sb.append(event.kind).append('\t')
        sb.append(event.content.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")).append('\t')
        sb.append(event.createdAt).append('\t')
        sb.append(serializeTags(event.tags)).append('\t')
        sb.append(event.sig).append('\t')
        sb.append(event.relayUrl).append('\t')
        sb.append(event.replyToId ?: "").append('\t')
        sb.append(event.rootId ?: "").append('\t')
        sb.append(event.hasContentWarning).append('\t')
        sb.append(event.contentWarningReason ?: "").append('\t')
        sb.append(event.firstSeenAt).append('\t')
        sb.append(event.relaysSeen.joinToString(","))
        return sb.toString()
    }

    private fun deserializeEvent(line: String): NostrEvent? {
        val parts = line.split('\t')
        if (parts.size < 14) return null
        val tags = deserializeTags(parts[5])
        val evKind = parts[2].toIntOrNull() ?: return null
        val evContent = unescapeContent(parts[3])
        return NostrEvent(
            id = parts[0],
            pubkey = parts[1],
            kind = evKind,
            content = evContent,
            createdAt = parts[4].toLongOrNull() ?: return null,
            tags = tags,
            sig = parts[6],
            relayUrl = parts[7],
            replyToId = parts[8].ifEmpty { null },
            rootId = parts[9].ifEmpty { null },
            hasContentWarning = parts[10].toBooleanStrictOrNull() ?: false,
            contentWarningReason = parts[11].ifEmpty { null },
            firstSeenAt = parts[12].toLongOrNull() ?: 0L,
            relaysSeen = ConcurrentHashMap.newKeySet<String>().apply {
                addAll(parts[13].split(",").filter { it.isNotEmpty() })
            },
        ).withParsedRepostMetadata()
    }

    private fun serializeTags(tags: List<List<String>>): String {
        return tags.joinToString(";") { tag ->
            tag.joinToString(",") {
                it.replace("\\", "\\\\").replace(",", "\\,").replace(";", "\\;")
            }
        }
    }

    private fun deserializeTags(s: String): List<List<String>> {
        if (s.isEmpty()) return emptyList()
        return escapedSplit(s, ';').map { tagStr ->
            escapedSplit(tagStr, ',').map(::unescapeTagValue)
        }
    }

    /** Split [s] on [delimiter] but skip occurrences preceded by a backslash. */
    private fun escapedSplit(s: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        val buf = StringBuilder()
        var i = 0
        while (i < s.length) {
            when {
                s[i] == '\\' && i + 1 < s.length -> { buf.append(s[i]); buf.append(s[i + 1]); i += 2 }
                s[i] == delimiter -> { result.add(buf.toString()); buf.clear(); i++ }
                else -> { buf.append(s[i]); i++ }
            }
        }
        result.add(buf.toString())
        return result
    }

    /** Unescape \\, \, and \; back to their literal characters. */
    private fun unescapeTagValue(s: String): String {
        val buf = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) { buf.append(s[i + 1]); i += 2 }
            else { buf.append(s[i]); i++ }
        }
        return buf.toString()
    }

    /** Unescape content field: single-pass handling of \\, \n, \t sequences. */
    private fun unescapeContent(s: String): String {
        val buf = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> buf.append('\n')
                    't' -> buf.append('\t')
                    '\\' -> buf.append('\\')
                    else -> { buf.append(s[i]); buf.append(s[i + 1]) }
                }
                i += 2
            } else {
                buf.append(s[i])
                i++
            }
        }
        return buf.toString()
    }

    // ─── Maintenance ────────────────────────────────────────────────────────

    fun trimToLast(events: Int = 5000) {
        require(events >= 0)
        evictOldContentEvents(CONTENT_EVENT_KIND_CAPS + (1 to events))
    }

    /**
     * Clear user-specific state (follows, relay configs, actions) but preserve
     * the event/profile/stats cache. Used during logout so the next user
     * benefits from already-cached public Nostr data (events, profiles, stats).
     */
    fun clearUserState() {
        displayWindows.clear()
        val requestedIds = requestedEvents.snapshot()
        requestedEvents.clear()
        requestedIds.forEach(::reclassifyRequestedEvent)
        followsByPubkey.clear()
        followsCreatedAt.clear()
        ownContactListEvent = null
        followsAccessedAt.clear()
        followerCountCache.clear()
        clearNip05VerificationCache()
        relayListsByPubkey.clear()
        muteListsByPubkey.clear()
        _muteListSignal.value = System.nanoTime()
        latestMuteEventIdByPubkey.clear()
        pendingMutePublishesByPubkey.clear()
        blockedRelaysByPubkey.clear()
        searchRelaysByPubkey.clear()
        favoritesByPubkey.clear()
        readWriteRelayConfigsByPubkey.clear()
        relayKindCreatedAt.clear()
        synchronized(profileRelayStateLock) { profileRelayEventIds.clear() }
        relaySetsByCoordinate.clear()
        deletedRelaySetTombstones.clear()
        blossomServersByPubkey.clear()
        synchronized(wotProviderLock) {
            clearWotAssertionsLocked()
            ownWotProviderRegistry = null
            ownWotProviderEncryptedContent = null
            ownWotProviderEncryptedUpdatedAt = 0L
        }
        relayMonitorsByUrl.clear()
        reactedTargetsByActor.clear()
        repostedTargetsByActor.clear()
        zappedTargetsByActor.clear()
        reactionEventIdsByActorTarget.clear()
        repostEventIdsByActorTarget.clear()
        deletedEventTombstones.clear()
        deletedAddressableTombstones.clear()
        feedPolicyChanges.incrementAndGet()
        synchronized(ownDeletionHistory) { ownDeletionHistory.clear() }
        actorAccessedAt.clear()
        _feedSignal.value = System.nanoTime()
        _followsSignal.value++
        _actionSignal.value++
        _relayConfigSignal.value++
        _relaySetSignal.value++
        _wotSignal.value++
        _relayMonitorSignal.value++
        _statsInvalidations.tryEmit(StatsInvalidation.Broadcast)
    }

    fun clear() {
        displayWindows.clear()
        requestedEvents.clear()
        // Metrics are account-scoped evidence. Carrying interval work or the
        // last pass's anchors across logout would corrupt the next session's
        // release probe even though the underlying store has been cleared.
        resetEvictionMetrics()
        insertsSinceLastEviction.set(0)
        eventsById.clear()
        pendingRelays.clear()
        idsByKind.clear()
        idsByPubkey.clear()
        idsByReplyTarget.clear()
        articleIdByCoord.clear()
        articleCoordById.clear()
        commentIdsByCoord.clear()
        recentByCreatedAt.clear()
        lastTouchedAt.clear()
        contentAdmissionIndex.clear()
        repostCounts.clear()
        statsUpdatedAt.clear()
        authenticatedZapReceiptsById.clear()
        ownZapServiceAuthority = OwnZapServiceAuthority.Unavailable
        zapAuthRecordedIds.clear()
        zapAuthFinalized.set(0)
        zapAuthGate2Rejected.set(0)
        repostPubkeysByTarget.clear()
        reactionsByTarget.clear()
        zapDetailsByTarget.clear()
        ownAnonZapPubkeys.clear()
        profilesByPubkey.clear()
        profileUpdatedAt.clear()
        profileFieldsCache.clear()
        profileAccessedAt.clear()
        clearNip05VerificationCache()
        profileDerivedLookupRelaysByPubkey.clear()
        feedRowCache.clear()
        feedRowAccessedAt.clear()
        followsByPubkey.clear()
        followsCreatedAt.clear()
        ownContactListEvent = null
        followsAccessedAt.clear()
        followerCountCache.clear()
        relayListsByPubkey.clear()
        muteListsByPubkey.clear()
        _muteListSignal.value = System.nanoTime()
        latestMuteEventIdByPubkey.clear()
        pendingMutePublishesByPubkey.clear()
        blockedRelaysByPubkey.clear()
        searchRelaysByPubkey.clear()
        favoritesByPubkey.clear()
        readWriteRelayConfigsByPubkey.clear()
        relayKindCreatedAt.clear()
        synchronized(profileRelayStateLock) { profileRelayEventIds.clear() }
        replaceableByCoordinate.clear()
        reactedTargetsByActor.clear()
        repostedTargetsByActor.clear()
        zappedTargetsByActor.clear()
        reactionEventIdsByActorTarget.clear()
        repostEventIdsByActorTarget.clear()
        deletedEventTombstones.clear()
        deletedAddressableTombstones.clear()
        feedPolicyChanges.incrementAndGet()
        synchronized(ownDeletionHistory) { ownDeletionHistory.clear() }
        actorAccessedAt.clear()
        profileAnchoredIds.clear()
        verifiedPrivateZapsById.clear()
        privateZapPendingSignal.value = 0L
        notifIdsByRecipient.clear()
        notificationSignalByRecipient.clear()
        _feedSignal.value = 0L
        _profileSignal.value = 0L
        _statsSignal.value = 0L
        _followsSignal.value = 0L
        _actionSignal.value = 0L
        _snapshotRestoredSignal.value = 0L
        _relayConfigSignal.value = 0L
        relaySetsByCoordinate.clear()
        deletedRelaySetTombstones.clear()
        videoRenderModelsByEventId.clear()
        imetaImageDimsByEventId.clear()
        eventModelsByEventId.clear()
        relayHintsForEvent.clear()
        blossomServersByPubkey.clear()
        emojiSetsByCoordinate.clear()
        userEmojiListByPubkey.clear()
        emojiKindCreatedAt.clear()
        synchronized(wotProviderLock) {
            clearWotAssertionsLocked()
            ownWotProviderRegistry = null
            ownWotProviderEncryptedContent = null
            ownWotProviderEncryptedUpdatedAt = 0L
        }
        relayMonitorsByUrl.clear()
        relayIdentitiesByUrl.clear()
        _relaySetSignal.value = 0L
        _emojiSetSignal.value = 0L
        _wotSignal.value = 0L
        _relayMonitorSignal.value = 0L
        _relayIdentitySignal.value = 0L
        _statsInvalidations.tryEmit(StatsInvalidation.Broadcast)
        timelineServiceProvider.get().clear()
    }
}

// ─── Utilities ──────────────────────────────────────────────────────────────

/** Serialize tags to JSON format matching snapshot storage: [["tag","val"],["tag","val"]] */
internal fun tagsToJson(tags: List<List<String>>): String =
    JsonArray(tags.map { tag -> JsonArray(tag.map(::JsonPrimitive)) }).toString()

internal fun NostrEvent.toEventEntity(): EventEntity = EventEntity(
    id = id,
    pubkey = pubkey,
    kind = kind,
    content = content,
    createdAt = createdAt,
    tags = tagsToJson(tags),
    sig = sig,
    relayUrl = relayUrl,
    replyToId = replyToId,
    rootId = rootId,
    hasContentWarning = hasContentWarning,
    contentWarningReason = contentWarningReason,
    firstSeenAt = firstSeenAt,
)

/** Parse profile JSON once and return all string fields. Handles escaped chars, nulls, etc. */
internal fun parseProfileJson(content: String): Map<String, String?> {
    return try {
        val obj = NostrJson.parseToJsonElement(content).jsonObject
        buildMap {
            for (key in PROFILE_JSON_KEYS) {
                put(key, profileJsonString(obj, PROFILE_JSON_FIELD_ALIASES[key] ?: listOf(key)))
            }
        }
    } catch (_: Exception) { emptyMap() }
}

private fun profileJsonString(
    obj: kotlinx.serialization.json.JsonObject,
    keys: List<String>,
): String? {
    var blank: String? = null
    for (key in keys) {
        val element = obj[key]
        val value = if (element != null && element !is JsonNull && element is JsonPrimitive) {
            element.content
        } else {
            null
        } ?: continue
        if (value.isNotBlank()) return value
        if (blank == null) blank = value
    }
    return blank
}

private fun Map<String, String?>.withIdentityFallback(fallbackFields: Map<String, String?>?): Map<String, String?> {
    if (fallbackFields == null) return this
    var merged: MutableMap<String, String?>? = null
    for (key in PROFILE_IDENTITY_FALLBACK_KEYS) {
        if (nonBlankProfileField(key) != null) continue
        if (key == "display_name" && nonBlankProfileField("name") != null) continue
        val fallback = fallbackFields.nonBlankProfileField(key) ?: continue
        val target = merged ?: toMutableMap().also { merged = it }
        target[key] = fallback
    }
    return merged ?: this
}

private fun Map<String, String?>.nonBlankProfileField(key: String): String? =
    this[key]?.takeIf { it.isNotBlank() }

private val PROFILE_JSON_KEYS = listOf(
    "name",
    "display_name",
    "about",
    "picture",
    "nip05",
    "lud16",
    "banner",
    "website",
)
private val PROFILE_JSON_FIELD_ALIASES = mapOf(
    "display_name" to listOf("display_name", "displayName"),
    "picture" to listOf("picture", "avatar", "image"),
)
private val PROFILE_IDENTITY_FALLBACK_KEYS = listOf("name", "display_name", "picture", "nip05", "banner")

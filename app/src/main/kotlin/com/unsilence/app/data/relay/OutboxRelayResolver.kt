package com.unsilence.app.data.relay

import android.util.Log
import com.unsilence.app.data.memory.RelayMonitorEntity
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OutboxResolver"
private const val MAX_WRITE_RELAYS_PER_AUTHOR = 4
private const val MAX_OUTBOX_RELAYS = 10
/** Max author write relays returned by [OutboxRelayResolver.resolveEngagementRelays].
 *  Picked to match MAX_WRITE_RELAYS_PER_AUTHOR — same routing density
 *  as the feed's outbox set-cover. */
private const val MAX_AUTHOR_WRITE_RELAYS_FOR_ENGAGEMENT = 4
/** Max own-read relays mixed into engagement targets. Small —
 *  catches reactions from the user's network without ballooning
 *  the connection pool per post. */
private const val MAX_OWN_READ_RELAYS_FOR_ENGAGEMENT = 2
/** Top-N write relays (by quality, post-set-cover) that should be opened
 *  immediately on feed subscribe. The remaining write relays are tagged
 *  [SubTier.SLOW] and only connected after the fast tier EOSEs / times out
 *  (see TimelineService.subscribeTimeline). User read/fallback relays are
 *  always FAST regardless of count. */
private const val FAST_WRITE_RELAYS = 3
/** Treat unknown RTTs as median. Picked so that monitored low-RTT relays
 *  beat unknown ones, and unknown relays beat monitored high-RTT ones. */
private const val DEFAULT_RTT_MS = 250
internal const val MAX_THREAD_REPLY_RELAYS = 4 + MAX_SEEN_RELAY_HINTS + 6

/**
 * Read-only relay metadata source. Implemented by [com.unsilence.app.data.memory.MemoryEventStore]
 * in production; faked in tests. Decouples the resolver from the full MES
 * surface and enables trivial unit tests.
 */
interface RelayMetadataSource {
    fun writeRelaysFor(pubkey: String): List<String>
    /** Signed kind-10002 inboxes already held locally; no discovery side effect. */
    fun readRelaysFor(pubkey: String): List<String> = emptyList()
    /** NIP-66 RTT data per relay (kind-30166 monitor events). Empty until
     *  [com.unsilence.app.data.relay.RelayPool.fetchRelayMonitors] populates MES. */
    fun getRelayMonitors(): Map<String, RelayMonitorEntity> = emptyMap()
}

/**
 * Builds [SubRequest] lists for outbox-routed feeds.
 *
 * Mirrors Jumble's generateSubRequestsForPubkeys (client.service.ts:1542):
 * produces N SubRequests, ONE PER RELAY, each with `urls: [oneRelay]` ×
 * `authors: [authorsAtThisRelay]`. Fallback relays (user's read relays)
 * carry uncovered authors plus their own declared writers; write relays carry
 * only the authors who publish there.
 *
 * Per-relay routing means each relay gets a targeted author list instead of
 * the full 250+ author set, and each relay's EOSE is independent.
 */
@Singleton
class OutboxRelayResolver @Inject constructor(
    private val metadata: RelayMetadataSource,
) {
    data class Config(
        val kinds: List<Int>,
        val limit: Int,
        val since: Long? = null,
        val tags: Map<String, List<String>>? = null,
    )

    /**
     * @param authors The follows set (or any author group to subscribe to).
     * @param fallbackRelays Default relays for authors with no known write relays
     *                       (typically GLOBAL_RELAY_URLS).
     * @param blockedRelays Normalized URLs to exclude.
     * @param healthyRelayUrls Snapshot of connected relays eligible for general REQs.
     * Unknown/connecting relays conservatively leave their authors on fallback.
     */
    fun resolveFollowing(
        authors: Set<String>,
        fallbackRelays: List<String>,
        blockedRelays: Set<String>,
        config: Config,
        healthyRelayUrls: Set<String> = emptySet(),
        onFallbackDependencies: (Set<String>) -> Unit = {},
    ): List<SubRequest> {
        if (authors.isEmpty()) return emptyList()

        val sortedAuthors = authors.sorted()
        val relayQuality = relayLatencyOrder()

        // Build relay → covered-authors map (per-relay SubRequest routing).
        // Per-author candidates are sorted by [relayQuality] before the
        // MAX_WRITE_RELAYS_PER_AUTHOR cap, so each author contributes its
        // best-known relays first.
        val relayCoverage = HashMap<String, MutableSet<String>>()
        for (author in sortedAuthors) {
            val authorRelays = metadata.writeRelaysFor(author)
                .mapNotNull { normalizeRelayEndpoint(it) }
                .filter { it !in blockedRelays }
                .distinct()
                .sortedWith(relayQuality)
                .take(MAX_WRITE_RELAYS_PER_AUTHOR)
            for (relay in authorRelays) {
                relayCoverage.getOrPut(relay) { mutableSetOf() }.add(author)
            }
        }

        // Fallback URLs can also be declared writes; keep one request per URL.
        val baseUrlSet = fallbackRelays
            .mapNotNull { normalizeRelayEndpoint(it) }
            .filter { it !in blockedRelays }
            .distinct()
            .toSet()

        // Fallback URLs retain their declared writers in the merged request below.
        val writeRelayUrls = relayCoverage.keys.filter { it !in baseUrlSet }

        // Coverage pruning: greedy set cover if >MAX_OUTBOX_RELAYS write relays.
        // Pick by max remaining coverage; tiebreak by relay quality so that on
        // equal coverage, the faster-RTT relay wins.
        //
        // Comparator returns >0 when `a` is the better candidate (max-by-this
        // semantics). Coverage is the primary signal; quality breaks ties.
        val pickBest = Comparator<Pair<String, Int>> { a, b ->
            val cov = a.second.compareTo(b.second)
            if (cov != 0) cov
            else relayQuality.compare(b.first, a.first)  // higher-quality URL wins
        }
        val selectedWriteRelays: List<String> = if (writeRelayUrls.size > MAX_OUTBOX_RELAYS) {
            val uncovered = sortedAuthors.toMutableSet()
            val selected = mutableListOf<String>()
            val remaining = writeRelayUrls.toMutableList()
            while (selected.size < MAX_OUTBOX_RELAYS && uncovered.isNotEmpty() && remaining.isNotEmpty()) {
                val best = remaining
                    .map { url -> url to (relayCoverage[url]?.count { it in uncovered } ?: 0) }
                    .filter { it.second > 0 }
                    .maxWithOrNull(pickBest)
                    ?.first ?: break
                selected.add(best)
                uncovered.removeAll(relayCoverage[best] ?: emptySet())
                remaining.remove(best)
            }
            selected
        } else {
            // Within-cap: emit relays in quality order so the resulting
            // SubRequest lists are deterministic and best-relay-first.
            writeRelayUrls.sortedWith(relayQuality)
        }

        val subRequests = mutableListOf<SubRequest>()

        val healthy = healthyRelayUrls.mapNotNull(::normalizeRelayEndpoint).toSet()
        val covered = (selectedWriteRelays + baseUrlSet)
            .asSequence()
            .filter { it in healthy }
            .flatMap { relayCoverage[it].orEmpty().asSequence() }
            .toSet()
        val uncovered = sortedAuthors.filterNot { it in covered }
        onFallbackDependencies((selectedWriteRelays + baseUrlSet)
            .filterTo(HashSet()) { it in healthy && !relayCoverage[it].isNullOrEmpty() })

        // Only proven usable selected writes remove fallback coverage. A fallback
        // that is itself a declared write still carries those authors, exactly once.
        for (url in baseUrlSet.sorted()) {
            val fallbackAuthors = (uncovered + relayCoverage[url].orEmpty()).distinct().sorted()
            if (fallbackAuthors.isEmpty()) continue
            subRequests.add(SubRequest(
                urls = listOf(url),
                filter = NostrFilter(
                    kinds = config.kinds,
                    authors = fallbackAuthors,
                    limit = config.limit,
                    since = config.since,
                    tags = config.tags,
                ),
                tier = SubTier.FAST,
            ))
        }

        // Tier write relays by quality before the alphabetical sort destroys
        // the order. Top-FAST_WRITE_RELAYS by quality stay FAST; the rest
        // are SLOW so TimelineService can defer their WebSocket handshake.
        val fastWriteRelays = selectedWriteRelays.sortedWith(relayQuality)
            .take(FAST_WRITE_RELAYS).toSet()

        // Write relays: each gets only its covered authors (sorted for stable cache keys).
        for (url in selectedWriteRelays.sorted()) {
            val relayAuthors = relayCoverage[url]?.sorted() ?: continue
            subRequests.add(SubRequest(
                urls = listOf(url),
                filter = NostrFilter(
                    kinds = config.kinds,
                    authors = relayAuthors,
                    limit = config.limit,
                    since = config.since,
                    tags = config.tags,
                ),
                tier = if (url in fastWriteRelays) SubTier.FAST else SubTier.SLOW,
            ))
        }

        if (subRequests.isEmpty()) return emptyList()

        Log.d(TAG, "resolveFollowing: ${authors.size} authors -> ${subRequests.size} SubRequests " +
            "(${baseUrlSet.size} fallback + ${selectedWriteRelays.size} write)")

        return subRequests
    }

    /** Finite history candidates outside the live declared-write routes. */
    internal fun resolveFollowingHistory(
        authors: Set<String>,
        liveRequests: List<SubRequest>,
        blockedRelays: Set<String>,
    ): FollowingHistoryRouting {
        val writes = authors.sorted().associateWith { author ->
            metadata.writeRelaysFor(author).mapNotNull(::normalizeRelayEndpoint).distinct().sorted()
        }
        val liveUrls = liveRequests.flatMap { it.urls }.mapNotNull(::normalizeRelayEndpoint).toSet()
        val blocked = blockedRelays.mapNotNull(::normalizeRelayEndpoint).toSet()
        val quality = relayLatencyOrder()
        val candidates = writes.mapNotNull { (author, urls) ->
            if (urls.any { it in liveUrls }) null else {
                val eligible = urls.filterNot { it in blocked }.sortedWith(quality)
                    .take(FOLLOWING_HISTORY_CANDIDATES)
                if (eligible.isEmpty()) null else author to eligible
            }
        }.toMap()
        return FollowingHistoryRouting(writes, candidates)
    }

    /**
     * Builds a single SubRequest for the Global feed — one filter against
     * the user's read relays (or fallback if none configured).
     */
    fun resolveGlobal(
        readRelays: List<String>,
        fallbackRelays: List<String>,
        blockedRelays: Set<String>,
        config: Config,
    ): List<SubRequest> {
        val urls = (readRelays.takeIf { it.isNotEmpty() } ?: fallbackRelays)
            .mapNotNull { normalizeRelayEndpoint(it) }
            .filter { it !in blockedRelays }
        if (urls.isEmpty()) return emptyList()
        return listOf(
            SubRequest(
                urls = urls,
                filter = NostrFilter(
                    kinds = config.kinds,
                    limit = config.limit,
                    since = config.since,
                    tags = config.tags,
                ),
            )
        )
    }

    /**
     * Builds a single SubRequest for a single-relay feed (e.g. relay browse).
     */
    fun resolveSingleRelay(
        url: String,
        config: Config,
    ): List<SubRequest> {
        val normalized = normalizeRelayEndpoint(url) ?: return emptyList()
        return listOf(
            SubRequest(
                urls = listOf(normalized),
                filter = NostrFilter(
                    kinds = config.kinds,
                    limit = config.limit,
                    since = config.since,
                    tags = config.tags,
                ),
            )
        )
    }

    /**
     * Resolve bounded read coverage for engagement on [authorPubkey]'s post.
     * Author inboxes carry replies/reactions; author writes and own reads retain
     * compatibility coverage. This lookup does not change publication or zap tags.
     * GLOBAL fallback handles the case where neither kind-10002 is known.
     *
     * @param authorPubkey  hex pubkey of the post author whose engagement
     *                      we're querying. Required.
     * @param ownReadRelays user's NIP-65 read relays (caller resolves from
     *                      MES). Empty is fine — handled via fallback.
     * @param blockedRelays normalized URLs to exclude (user's kind-10006).
     *                      Empty is fine.
     * @return ordered, deduped list of normalized relay URLs. Falls back to
     *         unblocked GLOBAL_RELAY_URLS; empty if the user blocked every candidate.
     */
    fun resolveEngagementRelays(
        authorPubkey: String,
        ownReadRelays: List<String>,
        blockedRelays: Set<String> = emptySet(),
        includeAuthorInbox: Boolean = true,
    ): List<String> {
        val authorWrite = metadata.writeRelaysFor(authorPubkey)
            .mapNotNull { normalizeRelayEndpoint(it) }
            .filter { it !in blockedRelays }

        val byQuality = relayLatencyOrder()

        val rankedAuthorWrite = authorWrite
            .distinct()
            .sortedWith(byQuality)
            .take(MAX_AUTHOR_WRITE_RELAYS_FOR_ENGAGEMENT)

        val rankedOwnRead = ownReadRelays
            .mapNotNull { normalizeRelayEndpoint(it) }
            .filter { it !in blockedRelays }
            .distinct()
            .sortedWith(byQuality)
            .take(MAX_OWN_READ_RELAYS_FOR_ENGAGEMENT)

        val authorInbox = if (includeAuthorInbox) {
            metadata.readRelaysFor(authorPubkey)
                .mapNotNull(::normalizeRelayEndpoint)
                .filter { it !in blockedRelays }
                .distinct()
                .sortedWith(byQuality)
                .take(MAX_AUTHOR_WRITE_RELAYS_FOR_ENGAGEMENT)
        } else emptyList()
        val combined = (authorInbox + rankedAuthorWrite + rankedOwnRead).distinct()
        return combined.ifEmpty { GLOBAL_RELAY_URLS.filter { it !in blockedRelays } }
    }

    /**
     * Explicit thread replies: four signed inbox targets shared across the root,
     * tapped and parent authors, three locality hints, then the existing bounded
     * write/read compatibility route. These targets may disclose reading interest
     * to additional relays; callers must use the shared one-shot transport.
     */
    fun resolveThreadReplyRelays(
        rootAuthor: String?,
        relatedAuthors: List<String>,
        ownReadRelays: List<String>,
        hints: List<String>,
        blockedRelays: Set<String> = emptySet(),
    ): List<String> {
        val blocked = blockedRelays.mapNotNull(::normalizeRelayEndpoint).toSet()
        fun eligible(urls: List<String>, allowOnion: Boolean = true) = urls.mapNotNull { normalizeRelayUrl(it, allowOnion) }
            .filter { it !in blocked }.distinct()
        val quality = relayLatencyOrder()
        val authors = (listOfNotNull(rootAuthor) + relatedAuthors).distinct().take(3)
        val inboxes = authors.map { eligible(metadata.readRelaysFor(it)).sortedWith(quality).take(4) }
        val selected = LinkedHashSet<String>()
        for (index in 0 until 4) {
            for (inbox in inboxes) {
                inbox.getOrNull(index)?.let(selected::add)
                if (selected.size == 4) break
            }
            if (selected.size == 4) break
        }
        val compatibility = if (rootAuthor != null) {
            resolveEngagementRelays(rootAuthor, ownReadRelays, blocked, includeAuthorInbox = false)
        } else {
            eligible(ownReadRelays).sortedWith(quality).take(MAX_OWN_READ_RELAYS_FOR_ENGAGEMENT)
                .ifEmpty { eligible(GLOBAL_RELAY_URLS) }
        }
        return (selected + eligible(hints, allowOnion = false).take(MAX_SEEN_RELAY_HINTS) + compatibility.take(6)).distinct()
    }

    /**
     * Select the top-N relay URLs by follow coverage using greedy set-cover.
     * Used to build the global "allowed outbox relay" set — ephemeral
     * connections to relays outside this set are skipped to shrink the DNS
     * failure surface.
     *
     * @param follows  the full follows set
     * @param blockedRelays  normalized URLs to exclude
     * @param maxRelays  hard cap on the output set
     * @param coverageTarget  stop early if this fraction of follows is covered
     * @return coverage-ranked list of normalized relay URLs, capped at [maxRelays]
     */
    fun selectOutboxRelays(
        follows: Set<String>,
        blockedRelays: Set<String>,
        maxRelays: Int = MAX_GLOBAL_OUTBOX_RELAYS,
        coverageTarget: Double = OUTBOX_COVERAGE_TARGET,
    ): Set<String> {
        if (follows.isEmpty()) return emptySet()

        val relayQuality = relayLatencyOrder()

        // Build relay → covered-authors map
        val relayCoverage = HashMap<String, MutableSet<String>>()
        for (author in follows) {
            val authorRelays = metadata.writeRelaysFor(author)
                .mapNotNull { normalizeRelayEndpoint(it) }
                .filter { it !in blockedRelays }
                .distinct()
                .take(MAX_WRITE_RELAYS_PER_AUTHOR)
            for (relay in authorRelays) {
                relayCoverage.getOrPut(relay) { mutableSetOf() }.add(author)
            }
        }

        // Greedy set-cover: pick by max remaining coverage, quality tiebreak.
        val uncovered = follows.toMutableSet()
        val selected = mutableListOf<String>()
        val remaining = relayCoverage.keys.toMutableList()
        val targetCount = (follows.size * coverageTarget).toInt()

        while (selected.size < maxRelays && uncovered.isNotEmpty() && remaining.isNotEmpty()) {
            val best = remaining
                .map { url -> url to (relayCoverage[url]?.count { it in uncovered } ?: 0) }
                .filter { it.second > 0 }
                .maxWithOrNull(Comparator<Pair<String, Int>> { a, b ->
                    val cov = a.second.compareTo(b.second)
                    if (cov != 0) cov
                    else relayQuality.compare(b.first, a.first)
                })
                ?.first ?: break
            selected.add(best)
            uncovered.removeAll(relayCoverage[best] ?: emptySet())
            remaining.remove(best)
            // Early exit if coverage target met
            if (follows.size - uncovered.size >= targetCount) break
        }

        Log.d(TAG, "selectOutboxRelays: ${follows.size} follows → ${selected.size} relays " +
            "(${follows.size - uncovered.size}/${follows.size} covered, " +
            "${relayCoverage.size} candidates)")
        return selected.toSet()
    }

    /** Optional latency breaks coverage ties; absent metadata never excludes a relay.
     * Snapshot before sorting so concurrent monitor updates cannot change the comparator. */
    private fun relayLatencyOrder(): Comparator<String> {
        val monitors = metadata.getRelayMonitors().toMap()
        return compareBy<String> {
            monitors[it]?.rttRead?.takeIf { ms -> ms >= 0 } ?: DEFAULT_RTT_MS
        }.thenBy { it }
    }

    companion object {
        /** Cap for the global outbox relay set (ephemeral + persistent). */
        const val MAX_GLOBAL_OUTBOX_RELAYS = 40
        const val OUTBOX_COVERAGE_TARGET = 0.95
    }
}
